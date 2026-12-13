#include "common.hpp"

#include <oleidl.h>
#include <shellapi.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <wrl/client.h>

#include <algorithm>
#include <cstddef>
#include <cstring>

using Microsoft::WRL::ComPtr;

namespace {
using namespace jcn;

// Another process may hold the clipboard for a moment.
uint32_t open_clipboard(HWND owner) noexcept {
    for (int attempt = 0; attempt < 40; ++attempt) {
        if (OpenClipboard(owner)) return ERROR_SUCCESS;
        Sleep(10);
    }
    const DWORD error = GetLastError();
    return error != ERROR_SUCCESS ? error : ERROR_ACCESS_DENIED;
}

UINT drop_effect_format() noexcept {
    static const UINT format = RegisterClipboardFormatW(CFSTR_PREFERREDDROPEFFECT);
    return format;
}

HGLOBAL global_copy(const void* data, size_t bytes) noexcept {
    const HGLOBAL memory = GlobalAlloc(GMEM_MOVEABLE | GMEM_ZEROINIT, bytes);
    if (!memory) return nullptr;
    if (void* target = GlobalLock(memory)) {
        memcpy(target, data, bytes);
        GlobalUnlock(memory);
        return memory;
    }
    GlobalFree(memory);
    return nullptr;
}

// The top-level window of this process with exactly this title. FindWindowEx compares the stored
// title and sends no message, so a blocked UI thread cannot deadlock the lookup.
HWND own_window(const std::wstring& title) noexcept {
    const DWORD self = GetCurrentProcessId();
    for (HWND window = FindWindowExW(nullptr, nullptr, nullptr, title.c_str()); window;
         window = FindWindowExW(nullptr, window, nullptr, title.c_str())) {
        DWORD process = 0;
        GetWindowThreadProcessId(window, &process);
        if (process == self) return window;
    }
    return nullptr;
}
}

uint32_t jcn_clipboard_write(const uint16_t* items, uint32_t move) {
    if (!valid(items)) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const auto paths = split_list(items);
        std::vector<std::byte> drop(sizeof(DROPFILES));
        for (const auto& path : paths) {
            const auto* bytes = reinterpret_cast<const std::byte*>(path.c_str());
            drop.insert(drop.end(), bytes, bytes + (path.size() + 1) * sizeof(wchar_t));
        }
        drop.insert(drop.end(), sizeof(wchar_t), std::byte{0});
        auto& header = *reinterpret_cast<DROPFILES*>(drop.data());
        header = {};
        header.pFiles = sizeof(DROPFILES);
        header.fWide = TRUE;
        // Explorer writes COPY | LINK for "copy" and MOVE for "cut".
        const DWORD effect = move ? DROPEFFECT_MOVE : (DROPEFFECT_COPY | DROPEFFECT_LINK);

        return query_thread().run([&](HWND owner) -> uint32_t {
            const HGLOBAL files = global_copy(drop.data(), drop.size());
            const HGLOBAL preferred = global_copy(&effect, sizeof(effect));
            if (!files || !preferred) {
                if (files) GlobalFree(files);
                if (preferred) GlobalFree(preferred);
                return ERROR_NOT_ENOUGH_MEMORY;
            }
            if (const auto status = open_clipboard(owner); status != ERROR_SUCCESS) {
                GlobalFree(files);
                GlobalFree(preferred);
                return status;
            }
            uint32_t status = ERROR_SUCCESS;
            if (!EmptyClipboard()) {
                status = GetLastError();
                GlobalFree(files);
                GlobalFree(preferred);
            } else {
                if (!SetClipboardData(CF_HDROP, files)) {
                    status = GetLastError();
                    GlobalFree(files);
                }
                if (!SetClipboardData(drop_effect_format(), preferred)) {
                    if (status == ERROR_SUCCESS) status = GetLastError();
                    GlobalFree(preferred);
                }
            }
            CloseClipboard();
            return status;
        });
    });
}

uint32_t jcn_clipboard_read(uint16_t* items, uint32_t capacity, uint32_t* length, uint32_t* move) {
    if (!length || !move || (!items && capacity != 0)) return ERROR_INVALID_PARAMETER;
    *length = 0;
    *move = 0;
    return guarded([&]() -> uint32_t {
        std::wstring list;
        bool moved = false;
        const auto status = query_thread().run([&](HWND owner) -> uint32_t {
            if (const auto opened = open_clipboard(owner); opened != ERROR_SUCCESS) return opened;
            if (const auto drop = static_cast<HDROP>(GetClipboardData(CF_HDROP))) {
                const UINT count = DragQueryFileW(drop, 0xFFFFFFFF, nullptr, 0);
                for (UINT index = 0; index < count; ++index) {
                    const UINT size = DragQueryFileW(drop, index, nullptr, 0);
                    if (size == 0) continue;
                    std::wstring path(size + 1, L'\0');
                    DragQueryFileW(drop, index, path.data(), size + 1);
                    list.append(path.c_str(), wcslen(path.c_str()));
                    list.push_back(L'\0');
                }
                if (const HANDLE effect = GetClipboardData(drop_effect_format())) {
                    if (const auto* value = static_cast<const DWORD*>(GlobalLock(effect))) {
                        if (GlobalSize(effect) >= sizeof(DWORD)) moved = (*value & DROPEFFECT_MOVE) != 0;
                        GlobalUnlock(effect);
                    }
                }
            }
            CloseClipboard();
            return ERROR_SUCCESS;
        });
        if (status != ERROR_SUCCESS) return status;
        if (list.empty()) return ERROR_SUCCESS;
        list.push_back(L'\0');
        *length = static_cast<uint32_t>(list.size());
        *move = moved ? 1u : 0u;
        if (capacity < list.size()) return ERROR_MORE_DATA;
        for (size_t index = 0; index < list.size(); ++index) items[index] = static_cast<uint16_t>(list[index]);
        return ERROR_SUCCESS;
    });
}

uint32_t jcn_taskbar_progress(const uint16_t* title, uint32_t state, uint32_t completed, uint32_t total) {
    if (!valid(title) || state > JCN_TASKBAR_ERROR) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring caption(wide(title));
        return query_thread().run([&](HWND) -> uint32_t {
            const HWND window = own_window(caption);
            if (!window) return ERROR_NOT_FOUND;
            ComPtr<ITaskbarList3> taskbar;
            if (auto status = status_of(CoCreateInstance(CLSID_TaskbarList, nullptr, CLSCTX_INPROC_SERVER,
                    IID_PPV_ARGS(&taskbar))); status != ERROR_SUCCESS) {
                return status;
            }
            if (auto status = status_of(taskbar->HrInit()); status != ERROR_SUCCESS) return status;
            static constexpr TBPFLAG flags[] = {TBPF_NOPROGRESS, TBPF_INDETERMINATE, TBPF_NORMAL, TBPF_PAUSED, TBPF_ERROR};
            const bool value = state == JCN_TASKBAR_NORMAL || state == JCN_TASKBAR_PAUSED || state == JCN_TASKBAR_ERROR;
            // A value switches the button to "normal", so the state follows it.
            if (value && total > 0) {
                if (auto status = status_of(taskbar->SetProgressValue(window, std::min(completed, total), total));
                    status != ERROR_SUCCESS) {
                    return status;
                }
            }
            return status_of(taskbar->SetProgressState(window, flags[state]));
        });
    });
}
