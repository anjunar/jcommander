#include "common.hpp"

#include <ole2.h>
#include <sherrors.h>

#include <atomic>
#include <new>
#include <utility>

namespace jcn {

namespace {
constexpr UINT run_message = WM_APP + 1;
constexpr wchar_t window_class[] = L"JCommanderNativeOwner";

void describe_thread(const wchar_t* name) noexcept {
    using Describe = HRESULT(WINAPI*)(HANDLE, PCWSTR);
    const auto kernel = GetModuleHandleW(L"kernel32.dll");
    if (!kernel) return;
    if (const auto describe = reinterpret_cast<Describe>(GetProcAddress(kernel, "SetThreadDescription"))) {
        describe(GetCurrentThread(), name);
    }
}

// Physical pixels for menus and dialogs, independent of the host's default awareness.
void per_monitor_dpi() noexcept {
    using Aware = DPI_AWARENESS_CONTEXT(WINAPI*)(DPI_AWARENESS_CONTEXT);
    const auto user = GetModuleHandleW(L"user32.dll");
    if (!user) return;
    if (const auto aware = reinterpret_cast<Aware>(GetProcAddress(user, "SetThreadDpiAwarenessContext"))) {
        aware(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }
}

std::mutex shared_lock;
StaThread* interactive = nullptr;
StaThread* query = nullptr;
}

struct StaThread::Pending {
    Job job;
    uint32_t status = ERROR_SUCCESS;
    bool done = false;
};

uint32_t status_of(HRESULT result) noexcept {
    if (SUCCEEDED(result)) return ERROR_SUCCESS;
    if (HRESULT_FACILITY(result) == FACILITY_WIN32) return HRESULT_CODE(result);
    if (result == E_OUTOFMEMORY) return ERROR_NOT_ENOUGH_MEMORY;
    if (result == E_INVALIDARG || result == E_POINTER) return ERROR_INVALID_PARAMETER;
    if (result == E_ABORT || result == COPYENGINE_E_USER_CANCELLED || result == COPYENGINE_E_CANCELLED) {
        return ERROR_CANCELLED;
    }
    if (result == COPYENGINE_E_ACCESS_DENIED_SRC || result == COPYENGINE_E_ACCESS_DENIED_DEST) return ERROR_ACCESS_DENIED;
    if (result == COPYENGINE_E_REQUIRES_ELEVATION) return ERROR_ELEVATION_REQUIRED;
    if (result == COPYENGINE_E_PATH_NOT_FOUND_SRC || result == COPYENGINE_E_PATH_NOT_FOUND_DEST) return ERROR_PATH_NOT_FOUND;
    if (result == COPYENGINE_E_SHARING_VIOLATION_SRC || result == COPYENGINE_E_SHARING_VIOLATION_DEST) {
        return ERROR_SHARING_VIOLATION;
    }
    if (result == COPYENGINE_E_DISK_FULL || result == COPYENGINE_E_DISK_FULL_CLEAN || result == COPYENGINE_E_REMOVABLE_FULL) {
        return ERROR_DISK_FULL;
    }
    if (result == COPYENGINE_E_ALREADY_EXISTS_NORMAL || result == COPYENGINE_E_ALREADY_EXISTS_READONLY ||
        result == COPYENGINE_E_ALREADY_EXISTS_SYSTEM || result == COPYENGINE_E_ALREADY_EXISTS_FOLDER) {
        return ERROR_ALREADY_EXISTS;
    }
    if (result == COPYENGINE_E_RECYCLE_BIN_NOT_FOUND || result == COPYENGINE_E_RECYCLE_FORCE_NUKE ||
        result == COPYENGINE_E_RECYCLE_SIZE_TOO_BIG || result == COPYENGINE_E_RECYCLE_PATH_TOO_LONG) {
        return ERROR_NOT_SUPPORTED;
    }
    return static_cast<uint32_t>(result);
}

std::vector<std::wstring> split_list(const uint16_t* items) {
    std::vector<std::wstring> result;
    if (!items) return result;
    for (auto cursor = wide(items); *cursor != L'\0';) {
        std::wstring item(cursor);
        cursor += item.size() + 1;
        result.push_back(std::move(item));
    }
    return result;
}

void pin_module() noexcept {
    static std::atomic<bool> pinned{false};
    if (pinned.exchange(true)) return;
    HMODULE module = nullptr;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
        reinterpret_cast<LPCWSTR>(&pin_module), &module);
}

HINSTANCE module_instance() noexcept {
    HMODULE module = nullptr;
    GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
        reinterpret_cast<LPCWSTR>(&module_instance), &module);
    return module;
}

bool StaThread::register_class() noexcept {
    static std::once_flag once;
    static bool registered = false;
    try {
        std::call_once(once, [] {
            WNDCLASSEXW type{};
            type.cbSize = sizeof(type);
            type.lpfnWndProc = &StaThread::window_proc;
            type.hInstance = module_instance();
            type.lpszClassName = window_class;
            registered = RegisterClassExW(&type) != 0 || GetLastError() == ERROR_CLASS_ALREADY_EXISTS;
        });
    } catch (...) {
        return false;
    }
    return registered;
}

StaThread::StaThread(const wchar_t* name) {
    pin_module();
    thread_ = std::thread([this, title = std::wstring(name)] { loop(title); });
    std::unique_lock guard(lock_);
    ready_.wait(guard, [&] { return started_; });
}

StaThread::~StaThread() {
    HWND window;
    {
        const std::lock_guard guard(lock_);
        window = window_;
    }
    if (window) PostMessageW(window, WM_CLOSE, 0, 0);
    if (thread_.joinable()) thread_.join();
}

void StaThread::set_menu_handler(MenuHandler handler) {
    menu_handler_ = std::move(handler);
}

uint32_t StaThread::run(Job job) {
    auto pending = std::make_shared<Pending>();
    pending->job = std::move(job);
    std::unique_lock guard(lock_);
    if (!window_) return start_status_ != ERROR_SUCCESS ? start_status_ : ERROR_INVALID_HANDLE;
    queue_.push_back(pending);
    const HWND window = window_;
    guard.unlock();

    if (!PostMessageW(window, run_message, 0, 0)) {
        const DWORD error = GetLastError();
        guard.lock();
        for (auto it = queue_.begin(); it != queue_.end(); ++it) {
            if (*it == pending) {
                queue_.erase(it);
                return error != ERROR_SUCCESS ? error : ERROR_NOT_ENOUGH_QUOTA;
            }
        }
        guard.unlock();
    }
    guard.lock();
    ready_.wait(guard, [&] { return pending->done; });
    return pending->status;
}

void StaThread::drain() {
    for (;;) {
        std::shared_ptr<Pending> next;
        {
            const std::lock_guard guard(lock_);
            if (running_job_ || queue_.empty()) return;
            next = queue_.front();
            queue_.pop_front();
            running_job_ = true;
        }
        uint32_t status;
        try {
            status = next->job(window_);
        } catch (const std::bad_alloc&) {
            status = ERROR_NOT_ENOUGH_MEMORY;
        } catch (...) {
            status = ERROR_GEN_FAILURE;
        }
        next->job = nullptr; // release captured COM objects on their apartment thread
        {
            const std::lock_guard guard(lock_);
            running_job_ = false;
            next->status = status;
            next->done = true;
        }
        ready_.notify_all();
    }
}

LRESULT CALLBACK StaThread::window_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam) {
    if (message == WM_NCCREATE) {
        const auto create = reinterpret_cast<const CREATESTRUCTW*>(lparam);
        SetWindowLongPtrW(window, GWLP_USERDATA, reinterpret_cast<LONG_PTR>(create->lpCreateParams));
    }
    const auto self = reinterpret_cast<StaThread*>(GetWindowLongPtrW(window, GWLP_USERDATA));
    if (self) {
        if (message == run_message) {
            self->drain();
            return 0;
        }
        if (self->menu_handler_) {
            LRESULT result = 0;
            if (self->menu_handler_(message, wparam, lparam, &result)) return result;
        }
        if (message == WM_CLOSE) {
            DestroyWindow(window);
            return 0;
        }
        if (message == WM_DESTROY) {
            PostQuitMessage(0);
            return 0;
        }
    }
    return DefWindowProcW(window, message, wparam, lparam);
}

void StaThread::loop(std::wstring name) {
    describe_thread(name.c_str());
    per_monitor_dpi();
    const HRESULT ole = OleInitialize(nullptr);

    HWND window = nullptr;
    DWORD status = ERROR_SUCCESS;
    if (FAILED(ole)) {
        status = status_of(ole);
    } else if (!register_class()) {
        status = GetLastError() != ERROR_SUCCESS ? GetLastError() : ERROR_CLASS_DOES_NOT_EXIST;
    } else {
        // Hidden top-level window: owner of shell dialogs and of the context menu.
        window = CreateWindowExW(WS_EX_TOOLWINDOW, window_class, name.c_str(), WS_POPUP,
            0, 0, 0, 0, nullptr, nullptr, module_instance(), this);
        if (!window) status = GetLastError();
    }
    {
        const std::lock_guard guard(lock_);
        window_ = window;
        start_status_ = window ? ERROR_SUCCESS : (status != ERROR_SUCCESS ? status : ERROR_GEN_FAILURE);
        started_ = true;
    }
    ready_.notify_all();

    if (window) {
        MSG message;
        while (GetMessageW(&message, nullptr, 0, 0) > 0) {
            TranslateMessage(&message);
            DispatchMessageW(&message);
        }
    }

    std::deque<std::shared_ptr<Pending>> abandoned;
    {
        const std::lock_guard guard(lock_);
        window_ = nullptr;
        if (start_status_ == ERROR_SUCCESS) start_status_ = ERROR_INVALID_HANDLE;
        abandoned.swap(queue_);
        for (auto& pending : abandoned) {
            pending->status = ERROR_OPERATION_ABORTED;
            pending->done = true;
        }
    }
    ready_.notify_all();
    for (auto& pending : abandoned) pending->job = nullptr;
    if (SUCCEEDED(ole)) OleUninitialize();
}

StaThread& interactive_thread() {
    const std::lock_guard guard(shared_lock);
    if (!interactive) interactive = new StaThread(L"jcommander-shell-ui");
    return *interactive;
}

StaThread& query_thread() {
    const std::lock_guard guard(shared_lock);
    if (!query) query = new StaThread(L"jcommander-shell-query");
    return *query;
}

}

void jcn_shutdown() {
    jcn::StaThread* first;
    jcn::StaThread* second;
    {
        const std::lock_guard guard(jcn::shared_lock);
        first = std::exchange(jcn::interactive, nullptr);
        second = std::exchange(jcn::query, nullptr);
    }
    delete first;
    delete second;
}
