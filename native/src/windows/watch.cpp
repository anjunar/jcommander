#include "jcommander_native.h"

#include <windows.h>

#include <array>
#include <cstddef>
#include <memory>
#include <new>
#include <string_view>

struct jcn_watch {
    HANDLE directory = INVALID_HANDLE_VALUE;
    HANDLE ready = nullptr;
    OVERLAPPED operation{};
    alignas(DWORD) std::array<std::byte, 32 * 1024> buffer{};
    bool pending = false;

    ~jcn_watch() {
        if (pending) {
            CancelIoEx(directory, &operation);
            DWORD ignored = 0;
            GetOverlappedResult(directory, &operation, &ignored, TRUE);
        }
        if (directory != INVALID_HANDLE_VALUE) CloseHandle(directory);
        if (ready != nullptr) CloseHandle(ready);
    }
};

namespace {
constexpr DWORD changes = FILE_NOTIFY_CHANGE_FILE_NAME | FILE_NOTIFY_CHANGE_DIR_NAME |
    FILE_NOTIFY_CHANGE_ATTRIBUTES | FILE_NOTIFY_CHANGE_SIZE | FILE_NOTIFY_CHANGE_LAST_WRITE;

DWORD arm(jcn_watch& watch) noexcept {
    if (!ResetEvent(watch.ready)) return GetLastError();
    watch.operation = {};
    watch.operation.hEvent = watch.ready;
    if (!ReadDirectoryChangesW(watch.directory, watch.buffer.data(),
            static_cast<DWORD>(watch.buffer.size()), FALSE, changes, nullptr, &watch.operation, nullptr)) {
        return GetLastError();
    }
    watch.pending = true;
    return ERROR_SUCCESS;
}

bool has_visible_change(const jcn_watch& watch, size_t length) noexcept {
    if (length == 0 || length > watch.buffer.size()) return true; // overflow requires a rescan

    constexpr size_t header_size = offsetof(FILE_NOTIFY_INFORMATION, FileName);
    for (size_t offset = 0; length - offset >= header_size;) {
        const auto* change = reinterpret_cast<const FILE_NOTIFY_INFORMATION*>(watch.buffer.data() + offset);
        const auto remaining = length - offset;
        if (change->FileNameLength > remaining - header_size || change->FileNameLength % sizeof(wchar_t) != 0) {
            return true;
        }
        const std::wstring_view name(change->FileName, change->FileNameLength / sizeof(wchar_t));
        if (!name.starts_with(L".jcommander-") || !name.ends_with(L".part")) return true;
        const auto next = change->NextEntryOffset;
        if (next == 0) return false;
        if (next < header_size + change->FileNameLength || next > remaining || next % alignof(DWORD) != 0) {
            return true;
        }
        offset += next;
    }
    return true;
}
}

uint32_t jcn_watch_open(const uint16_t* path, jcn_watch** out) {
    if (!out) return ERROR_INVALID_PARAMETER;
    *out = nullptr;
    if (!path || *path == 0) return ERROR_INVALID_PARAMETER;

    std::unique_ptr<jcn_watch> watch(new (std::nothrow) jcn_watch);
    if (!watch) return ERROR_NOT_ENOUGH_MEMORY;
    watch->directory = CreateFileW(reinterpret_cast<LPCWSTR>(path), FILE_LIST_DIRECTORY,
        FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING,
        FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OVERLAPPED, nullptr);
    if (watch->directory == INVALID_HANDLE_VALUE) return GetLastError();

    watch->ready = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (!watch->ready) return GetLastError();
    const auto status = arm(*watch);
    if (status != ERROR_SUCCESS) return status;

    *out = watch.release();
    return ERROR_SUCCESS;
}

uint32_t jcn_watch_poll(jcn_watch* watch, uint32_t timeout_ms, uint32_t* changed) {
    if (!watch || !changed || !watch->pending || timeout_ms == INFINITE) return ERROR_INVALID_PARAMETER;
    *changed = 0;
    const DWORD ready = WaitForSingleObject(watch->ready, timeout_ms);
    if (ready == WAIT_TIMEOUT) return ERROR_SUCCESS;
    if (ready != WAIT_OBJECT_0) return GetLastError();

    DWORD bytes = 0;
    const BOOL success = GetOverlappedResult(watch->directory, &watch->operation, &bytes, FALSE);
    const DWORD status = success ? ERROR_SUCCESS : GetLastError();
    if (status == ERROR_IO_INCOMPLETE) return status;

    watch->pending = false;
    if (status != ERROR_SUCCESS && status != ERROR_NOTIFY_ENUM_DIR) return status;
    *changed = (status == ERROR_NOTIFY_ENUM_DIR || has_visible_change(*watch, bytes)) ? 1u : 0u;
    return arm(*watch);
}

void jcn_watch_close(jcn_watch* watch) {
    delete watch;
}
