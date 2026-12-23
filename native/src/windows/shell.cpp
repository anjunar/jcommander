#include "common.hpp"

#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <shellscalingapi.h>
#include <wrl/client.h>

#include <atomic>
#include <chrono>

using Microsoft::WRL::ComPtr;

struct jcn_shell_op {
    std::mutex lock;
    std::condition_variable changed;
    std::atomic<bool> cancelled{false};
    // Total in the high half, completed in the low one, so a reader never mixes two reports.
    std::atomic<uint64_t> progress{0};
    bool done = false;
    uint32_t status = ERROR_SUCCESS;
    std::thread worker;
};

namespace {
using namespace jcn;

// Lives on the stack of the operation; IFileOperation releases it before PerformOperations returns
// and Unadvise is called, so the reference count never frees it.
class ProgressSink final : public IFileOperationProgressSink {
public:
    explicit ProgressSink(jcn_shell_op& state) noexcept : cancelled_(state.cancelled), progress_(state.progress) {}

    HRESULT failure() const noexcept { return failure_; }

    IFACEMETHODIMP QueryInterface(REFIID id, void** out) override {
        if (!out) return E_POINTER;
        if (id == IID_IUnknown || id == __uuidof(IFileOperationProgressSink)) {
            *out = static_cast<IFileOperationProgressSink*>(this);
            AddRef();
            return S_OK;
        }
        *out = nullptr;
        return E_NOINTERFACE;
    }
    IFACEMETHODIMP_(ULONG) AddRef() override { return ++references_; }
    IFACEMETHODIMP_(ULONG) Release() override { return --references_; }

    IFACEMETHODIMP StartOperations() override { return S_OK; }
    IFACEMETHODIMP FinishOperations(HRESULT) override { return S_OK; }
    IFACEMETHODIMP PreRenameItem(DWORD, IShellItem*, LPCWSTR) override { return proceed(); }
    IFACEMETHODIMP PostRenameItem(DWORD, IShellItem*, LPCWSTR, HRESULT result, IShellItem*) override {
        return record(result);
    }
    IFACEMETHODIMP PreMoveItem(DWORD, IShellItem*, IShellItem*, LPCWSTR) override { return proceed(); }
    IFACEMETHODIMP PostMoveItem(DWORD, IShellItem*, IShellItem*, LPCWSTR, HRESULT result, IShellItem*) override {
        return record(result);
    }
    IFACEMETHODIMP PreCopyItem(DWORD, IShellItem*, IShellItem*, LPCWSTR) override { return proceed(); }
    IFACEMETHODIMP PostCopyItem(DWORD, IShellItem*, IShellItem*, LPCWSTR, HRESULT result, IShellItem*) override {
        return record(result);
    }
    IFACEMETHODIMP PreDeleteItem(DWORD, IShellItem*) override { return proceed(); }
    IFACEMETHODIMP PostDeleteItem(DWORD, IShellItem*, HRESULT result, IShellItem*) override { return record(result); }
    IFACEMETHODIMP PreNewItem(DWORD, IShellItem*, LPCWSTR) override { return proceed(); }
    IFACEMETHODIMP PostNewItem(DWORD, IShellItem*, LPCWSTR, LPCWSTR, DWORD, HRESULT result, IShellItem*) override {
        return record(result);
    }
    IFACEMETHODIMP UpdateProgress(UINT total, UINT completed) override {
        progress_ = (static_cast<uint64_t>(total) << 32) | completed;
        return proceed();
    }
    IFACEMETHODIMP ResetTimer() override { return S_OK; }
    IFACEMETHODIMP PauseTimer() override { return S_OK; }
    IFACEMETHODIMP ResumeTimer() override { return S_OK; }

private:
    HRESULT proceed() const noexcept {
        return cancelled_.load() ? HRESULT_FROM_WIN32(ERROR_CANCELLED) : S_OK;
    }
    HRESULT record(HRESULT result) noexcept {
        if (FAILED(result) && SUCCEEDED(failure_)) failure_ = result;
        return proceed();
    }

    const std::atomic<bool>& cancelled_;
    std::atomic<uint64_t>& progress_;
    std::atomic<ULONG> references_{1};
    HRESULT failure_ = S_OK;
};

// Recycling only where Windows keeps a recycle bin; removable and network drives delete for good.
uint32_t check_recycle_bin(const std::wstring& path) {
    std::wstring root(MAX_PATH + 1, L'\0');
    if (!GetVolumePathNameW(path.c_str(), root.data(), static_cast<DWORD>(root.size()))) return GetLastError();
    root.resize(wcslen(root.c_str()));
    if (GetDriveTypeW(root.c_str()) != DRIVE_FIXED) return ERROR_NOT_SUPPORTED;
    SHQUERYRBINFO info{};
    info.cbSize = sizeof(info);
    if (FAILED(SHQueryRecycleBinW(root.c_str(), &info))) return ERROR_NOT_SUPPORTED;
    return ERROR_SUCCESS;
}

uint32_t shell_item(const std::wstring& path, ComPtr<IShellItem>& item) {
    return status_of(SHCreateItemFromParsingName(path.c_str(), nullptr, IID_PPV_ARGS(&item)));
}

uint32_t perform(jcn_shell_op& state, uint32_t kind, const std::vector<std::wstring>& items,
    const std::wstring& target, HWND owner) {
    if (kind == JCN_SHELL_TRASH) {
        for (const auto& path : items) {
            if (const auto status = check_recycle_bin(path); status != ERROR_SUCCESS) return status;
        }
    }

    ComPtr<IFileOperation> operation;
    if (const auto status = status_of(CoCreateInstance(__uuidof(FileOperation), nullptr, CLSCTX_ALL,
            IID_PPV_ARGS(&operation))); status != ERROR_SUCCESS) {
        return status;
    }

    DWORD flags = FOF_NOCONFIRMATION | FOF_NOCONFIRMMKDIR | FOF_SILENT | FOF_NOERRORUI;
    if (kind == JCN_SHELL_TRASH) {
        // Silent recycling with an undo entry; FOF_WANTNUKEWARNING lets the shell ask before it
        // would destroy an item it cannot recycle.
        flags |= FOF_ALLOWUNDO | FOFX_RECYCLEONDELETE | FOF_WANTNUKEWARNING;
    } else {
        flags |= FOFX_SHOWELEVATIONPROMPT | FOFX_EARLYFAILURE;
    }
    if (auto status = status_of(operation->SetOperationFlags(flags)); status != ERROR_SUCCESS) return status;
    if (auto status = status_of(operation->SetOwnerWindow(owner)); status != ERROR_SUCCESS) return status;

    ProgressSink sink(state);
    DWORD cookie = 0;
    if (auto status = status_of(operation->Advise(&sink, &cookie)); status != ERROR_SUCCESS) return status;

    uint32_t status = ERROR_SUCCESS;
    switch (kind) {
    case JCN_SHELL_TRASH:
    case JCN_SHELL_DELETE:
        for (const auto& path : items) {
            ComPtr<IShellItem> item;
            if ((status = shell_item(path, item)) != ERROR_SUCCESS) break;
            if ((status = status_of(operation->DeleteItem(item.Get(), nullptr))) != ERROR_SUCCESS) break;
        }
        break;
    case JCN_SHELL_COPY:
    case JCN_SHELL_MOVE: {
        ComPtr<IShellItem> directory;
        if (target.empty()) {
            status = ERROR_INVALID_PARAMETER;
            break;
        }
        if ((status = shell_item(target, directory)) != ERROR_SUCCESS) break;
        for (const auto& path : items) {
            ComPtr<IShellItem> item;
            if ((status = shell_item(path, item)) != ERROR_SUCCESS) break;
            const HRESULT queued = kind == JCN_SHELL_COPY
                ? operation->CopyItem(item.Get(), directory.Get(), nullptr, nullptr)
                : operation->MoveItem(item.Get(), directory.Get(), nullptr, nullptr);
            if ((status = status_of(queued)) != ERROR_SUCCESS) break;
        }
        break;
    }
    case JCN_SHELL_MKDIR: {
        auto path = items.front();
        while (path.size() > 3 && (path.back() == L'\\' || path.back() == L'/')) path.pop_back();
        const auto split = path.find_last_of(L"\\/");
        if (items.size() != 1 || split == std::wstring::npos || split + 1 >= path.size()) {
            status = ERROR_INVALID_PARAMETER;
            break;
        }
        auto parent = path.substr(0, split);
        if (parent.size() == 2 && parent[1] == L':') parent += L'\\';
        ComPtr<IShellItem> folder;
        if ((status = shell_item(parent, folder)) != ERROR_SUCCESS) break;
        status = status_of(operation->NewItem(folder.Get(), FILE_ATTRIBUTE_DIRECTORY, path.c_str() + split + 1,
            nullptr, nullptr));
        break;
    }
    case JCN_SHELL_RENAME: {
        ComPtr<IShellItem> item;
        if (items.size() != 1 || target.empty()) {
            status = ERROR_INVALID_PARAMETER;
            break;
        }
        if ((status = shell_item(items.front(), item)) != ERROR_SUCCESS) break;
        status = status_of(operation->RenameItem(item.Get(), target.c_str(), nullptr));
        break;
    }
    default:
        status = ERROR_INVALID_PARAMETER;
    }

    if (status == ERROR_SUCCESS) {
        const HRESULT performed = operation->PerformOperations();
        BOOL aborted = FALSE;
        operation->GetAnyOperationsAborted(&aborted);
        if (FAILED(performed)) status = status_of(performed);
        else if (FAILED(sink.failure())) status = status_of(sink.failure());
        else if (aborted) status = ERROR_CANCELLED;
        // A cancellation that came too late changes nothing: the operation is complete.
        if (status != ERROR_SUCCESS && state.cancelled.load()) status = ERROR_CANCELLED;
    }
    operation->Unadvise(cookie);
    return status;
}

// JavaFX logical pixels to physical pixels: the primary monitor scales from the origin; other
// monitors keep their physical origin divided by the primary scale (exact for monitors right of or
// below the primary one, an approximation elsewhere).
POINT to_physical(int32_t x, int32_t y) noexcept {
    using DpiForMonitor = HRESULT(WINAPI*)(HMONITOR, MONITOR_DPI_TYPE, UINT*, UINT*);
    static const auto dpi_for_monitor = [] {
        const auto library = LoadLibraryExW(L"shcore.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        return library ? reinterpret_cast<DpiForMonitor>(GetProcAddress(library, "GetDpiForMonitor")) : nullptr;
    }();
    const auto scale_of = [](HMONITOR monitor) noexcept {
        UINT dpi_x = 96, dpi_y = 96;
        if (!dpi_for_monitor || FAILED(dpi_for_monitor(monitor, MDT_EFFECTIVE_DPI, &dpi_x, &dpi_y))) dpi_x = 96;
        return dpi_x / 96.0;
    };

    struct Search {
        double x, y, primary;
        decltype(scale_of)* scale;
        POINT point;
        bool found;
    } search{static_cast<double>(x), static_cast<double>(y),
        scale_of(MonitorFromPoint(POINT{0, 0}, MONITOR_DEFAULTTOPRIMARY)), &scale_of, {}, false};

    EnumDisplayMonitors(nullptr, nullptr, [](HMONITOR monitor, HDC, LPRECT bounds, LPARAM data) -> BOOL {
        auto& found = *reinterpret_cast<Search*>(data);
        const double scale = (*found.scale)(monitor);
        const double left = bounds->left / found.primary;
        const double top = bounds->top / found.primary;
        const double width = (bounds->right - bounds->left) / scale;
        const double height = (bounds->bottom - bounds->top) / scale;
        if (found.x >= left && found.x < left + width && found.y >= top && found.y < top + height) {
            found.point.x = bounds->left + static_cast<LONG>((found.x - left) * scale);
            found.point.y = bounds->top + static_cast<LONG>((found.y - top) * scale);
            found.found = true;
            return FALSE;
        }
        return TRUE;
    }, reinterpret_cast<LPARAM>(&search));

    if (search.found) return search.point;
    return POINT{static_cast<LONG>(x * search.primary), static_cast<LONG>(y * search.primary)};
}

struct IdList {
    PIDLIST_ABSOLUTE value = nullptr;
    IdList() = default;
    IdList(const IdList&) = delete;
    IdList& operator=(const IdList&) = delete;
    IdList(IdList&& other) noexcept : value(std::exchange(other.value, nullptr)) {}
    ~IdList() { if (value) CoTaskMemFree(value); }
};

uint32_t context_menu(StaThread& sta, const std::vector<std::wstring>& paths, int32_t x, int32_t y, HWND owner,
    uint32_t& invoked) {
    std::vector<IdList> absolute;
    absolute.reserve(paths.size());
    for (const auto& path : paths) {
        IdList list;
        if (auto status = status_of(SHParseDisplayName(path.c_str(), nullptr, &list.value, 0, nullptr));
            status != ERROR_SUCCESS) {
            return status;
        }
        absolute.push_back(std::move(list));
    }

    ComPtr<IShellFolder> folder;
    PCUITEMID_CHILD first_child = nullptr;
    if (auto status = status_of(SHBindToParent(absolute.front().value, IID_PPV_ARGS(&folder), &first_child));
        status != ERROR_SUCCESS) {
        return status;
    }
    std::vector<PCUITEMID_CHILD> children;
    children.reserve(absolute.size());
    IdList first_parent;
    first_parent.value = ILClone(absolute.front().value);
    if (!first_parent.value) return ERROR_NOT_ENOUGH_MEMORY;
    ILRemoveLastID(first_parent.value);
    for (const auto& item : absolute) {
        IdList parent;
        parent.value = ILClone(item.value);
        if (!parent.value) return ERROR_NOT_ENOUGH_MEMORY;
        ILRemoveLastID(parent.value);
        if (!ILIsEqual(parent.value, first_parent.value)) return ERROR_NOT_SUPPORTED; // one folder only
        children.push_back(ILFindLastID(item.value));
    }

    ComPtr<IContextMenu> menu;
    if (auto status = status_of(folder->GetUIObjectOf(owner, static_cast<UINT>(children.size()), children.data(),
            __uuidof(IContextMenu), nullptr, reinterpret_cast<void**>(menu.GetAddressOf())));
        status != ERROR_SUCCESS) {
        return status;
    }

    const HMENU popup = CreatePopupMenu();
    if (!popup) return GetLastError();
    constexpr UINT first_command = 1;
    const bool shift = GetKeyState(VK_SHIFT) < 0;
    const bool control = GetKeyState(VK_CONTROL) < 0;
    UINT flags = CMF_NORMAL;
    if (shift) flags |= CMF_EXTENDEDVERBS;
    const HRESULT queried = menu->QueryContextMenu(popup, 0, first_command, 0x7FFF, flags);
    if (FAILED(queried)) {
        DestroyMenu(popup);
        return status_of(queried);
    }

    ComPtr<IContextMenu2> menu2;
    ComPtr<IContextMenu3> menu3;
    menu.As(&menu3);
    if (!menu3) menu.As(&menu2);
    sta.set_menu_handler([&](UINT message, WPARAM wparam, LPARAM lparam, LRESULT* result) -> bool {
        switch (message) {
        case WM_INITMENUPOPUP:
        case WM_DRAWITEM:
        case WM_MEASUREITEM:
        case WM_MENUCHAR:
            if (menu3) return SUCCEEDED(menu3->HandleMenuMsg2(message, wparam, lparam, result));
            if (menu2 && message != WM_MENUCHAR && SUCCEEDED(menu2->HandleMenuMsg(message, wparam, lparam))) {
                *result = message == WM_INITMENUPOPUP ? 0 : TRUE;
                return true;
            }
            return false;
        default:
            return false;
        }
    });

    const POINT point = to_physical(x, y);
    SetForegroundWindow(owner); // otherwise the menu does not close when the user clicks elsewhere
    const UINT command = static_cast<UINT>(TrackPopupMenuEx(popup, TPM_RETURNCMD | TPM_RIGHTBUTTON,
        point.x, point.y, owner, nullptr));
    PostMessageW(owner, WM_NULL, 0, 0);

    uint32_t status = ERROR_SUCCESS;
    if (command >= first_command) {
        CMINVOKECOMMANDINFOEX info{};
        info.cbSize = sizeof(info);
        info.fMask = CMIC_MASK_UNICODE | CMIC_MASK_PTINVOKE |
            (shift ? CMIC_MASK_SHIFT_DOWN : 0) | (control ? CMIC_MASK_CONTROL_DOWN : 0);
        info.hwnd = owner;
        info.lpVerb = MAKEINTRESOURCEA(command - first_command);
        info.lpVerbW = MAKEINTRESOURCEW(command - first_command);
        info.nShow = SW_SHOWNORMAL;
        info.ptInvoke = point;
        const HRESULT result = menu->InvokeCommand(reinterpret_cast<LPCMINVOKECOMMANDINFO>(&info));
        if (SUCCEEDED(result)) invoked = 1;
        else if (status_of(result) != ERROR_CANCELLED) status = status_of(result);
    }
    sta.set_menu_handler(nullptr);
    DestroyMenu(popup);
    return status;
}
}

uint32_t jcn_shell_op_open(uint32_t kind, const uint16_t* items, const uint16_t* target, jcn_shell_op** out) {
    if (!out) return ERROR_INVALID_PARAMETER;
    *out = nullptr;
    if (kind > JCN_SHELL_RENAME || !valid(items)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        auto paths = split_list(items);
        std::wstring destination = target ? std::wstring(wide(target)) : std::wstring();
        auto op = std::make_unique<jcn_shell_op>();
        op->worker = std::thread([state = op.get(), kind, paths = std::move(paths), destination = std::move(destination)] {
            const uint32_t status = guarded([&]() -> uint32_t {
                StaThread apartment(L"jcommander-shell-operation");
                return apartment.run([&](HWND owner) {
                    return perform(*state, kind, paths, destination, owner);
                });
            });
            {
                const std::lock_guard guard(state->lock);
                state->done = true;
                state->status = status;
            }
            state->changed.notify_all();
        });
        *out = op.release();
        return ERROR_SUCCESS;
    });
}

uint32_t jcn_shell_op_poll(jcn_shell_op* op, uint32_t timeout_ms, uint32_t cancel, uint32_t* done, uint32_t* status) {
    if (!op || !done || !status || timeout_ms == INFINITE) return ERROR_INVALID_PARAMETER;
    if (cancel) op->cancelled = true;
    std::unique_lock guard(op->lock);
    op->changed.wait_for(guard, std::chrono::milliseconds(timeout_ms), [&] { return op->done; });
    *done = op->done ? 1u : 0u;
    *status = op->status;
    return ERROR_SUCCESS;
}

uint32_t jcn_shell_op_progress(jcn_shell_op* op, uint32_t* completed, uint32_t* total) {
    if (!op || !completed || !total) return ERROR_INVALID_PARAMETER;
    const uint64_t progress = op->progress.load();
    *completed = static_cast<uint32_t>(progress);
    *total = static_cast<uint32_t>(progress >> 32);
    return ERROR_SUCCESS;
}

void jcn_shell_op_close(jcn_shell_op* op) {
    if (!op) return;
    op->cancelled = true;
    if (op->worker.joinable()) op->worker.join();
    delete op;
}

uint32_t jcn_shell_open(const uint16_t* path) {
    if (!valid(path)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring file(wide(path));
        return interactive_thread().run([&](HWND owner) -> uint32_t {
            SHELLEXECUTEINFOW info{};
            info.cbSize = sizeof(info);
            info.fMask = SEE_MASK_NOASYNC;
            info.hwnd = owner;
            info.lpFile = file.c_str();
            info.nShow = SW_SHOWNORMAL;
            return ShellExecuteExW(&info) ? ERROR_SUCCESS : GetLastError();
        });
    });
}

uint32_t jcn_shell_properties(const uint16_t* path) {
    if (!valid(path)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring file(wide(path));
        return interactive_thread().run([&](HWND owner) -> uint32_t {
            // The shell shows the sheet on a thread of its own and returns at once.
            if (SHObjectProperties(owner, SHOP_FILEPATH, file.c_str(), nullptr)) return ERROR_SUCCESS;
            const DWORD error = GetLastError();
            return error != ERROR_SUCCESS ? error : ERROR_NOT_SUPPORTED;
        });
    });
}

uint32_t jcn_shell_open_with(const uint16_t* path) {
    if (!valid(path)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring file(wide(path));
        return interactive_thread().run([&](HWND owner) -> uint32_t {
            OPENASINFO info{};
            info.pcszFile = file.c_str();
            info.oaifInFlags = OAIF_ALLOW_REGISTRATION | OAIF_REGISTER_EXT | OAIF_EXEC;
            const auto status = status_of(SHOpenWithDialog(owner, &info));
            return status == ERROR_CANCELLED ? ERROR_SUCCESS : status; // shown, the user chose nothing
        });
    });
}

uint32_t jcn_shell_context_menu(const uint16_t* items, int32_t x, int32_t y, uint32_t* invoked) {
    if (!invoked) return ERROR_INVALID_PARAMETER;
    *invoked = 0;
    if (!valid(items)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const auto paths = split_list(items);
        auto& sta = interactive_thread();
        uint32_t chosen = 0;
        const auto status = sta.run([&](HWND owner) { return context_menu(sta, paths, x, y, owner, chosen); });
        *invoked = chosen;
        return status;
    });
}

uint32_t jcn_shell_resolve_link(const uint16_t* path, uint16_t* target, uint32_t capacity, uint32_t* length) {
    if (!length) return ERROR_INVALID_PARAMETER;
    *length = 0;
    if (!valid(path) || (!target && capacity != 0)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring file(wide(path));
        std::wstring resolved;
        const auto status = query_thread().run([&](HWND) -> uint32_t {
            ComPtr<IShellLinkW> link;
            if (auto s = status_of(CoCreateInstance(CLSID_ShellLink, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&link)));
                s != ERROR_SUCCESS) {
                return s;
            }
            ComPtr<IPersistFile> persisted;
            if (auto s = status_of(link.As(&persisted)); s != ERROR_SUCCESS) return s;
            if (auto s = status_of(persisted->Load(file.c_str(), STGM_READ)); s != ERROR_SUCCESS) return s;

            std::wstring buffer(32768, L'\0');
            WIN32_FIND_DATAW data{};
            // No IShellLink::Resolve: it may search the disk or show UI.
            if (link->GetPath(buffer.data(), static_cast<int>(buffer.size()), &data, 0) != S_OK || buffer[0] == L'\0') {
                buffer[0] = L'\0';
                PIDLIST_ABSOLUTE list = nullptr;
                if (SUCCEEDED(link->GetIDList(&list)) && list) {
                    if (!SHGetPathFromIDListEx(list, buffer.data(), static_cast<DWORD>(buffer.size()), GPFIDL_DEFAULT)) {
                        buffer[0] = L'\0';
                    }
                    CoTaskMemFree(list);
                }
            }
            resolved.assign(buffer.c_str());
            return resolved.empty() ? ERROR_NOT_FOUND : ERROR_SUCCESS;
        });
        if (status != ERROR_SUCCESS) return status;
        *length = static_cast<uint32_t>(resolved.size());
        if (capacity < resolved.size() + 1) return ERROR_MORE_DATA;
        for (size_t index = 0; index < resolved.size(); ++index) target[index] = static_cast<uint16_t>(resolved[index]);
        target[resolved.size()] = 0;
        return ERROR_SUCCESS;
    });
}
