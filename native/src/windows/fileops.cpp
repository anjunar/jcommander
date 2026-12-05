#include "jcommander_native.h"

#include <windows.h>

#include <chrono>
#include <condition_variable>
#include <cstddef>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <thread>

static_assert(sizeof(wchar_t) == sizeof(uint16_t));
static_assert(sizeof(jcn_copy_progress) == 16);
static_assert(offsetof(jcn_copy_progress, done) == 8);

struct jcn_copy {
    std::mutex lock;
    std::condition_variable changed;
    jcn_copy_progress progress{};
    bool paused = true;
    bool cancelled = false;
    std::thread worker;
};

namespace {
uint32_t win32_status(HRESULT result) noexcept {
    if (SUCCEEDED(result)) return ERROR_SUCCESS;
    if (HRESULT_FACILITY(result) == FACILITY_WIN32) return HRESULT_CODE(result);
    if (result == E_OUTOFMEMORY) return ERROR_NOT_ENOUGH_MEMORY;
    return ERROR_GEN_FAILURE;
}

COPYFILE2_MESSAGE_ACTION CALLBACK copy_progress(
    const COPYFILE2_MESSAGE* message, PVOID context
) noexcept {
    auto& copy = *static_cast<jcn_copy*>(context);
    std::unique_lock guard(copy.lock);
    if (message->Type == COPYFILE2_CALLBACK_CHUNK_FINISHED) {
        copy.progress.bytes = message->Info.ChunkFinished.uliTotalBytesTransferred.QuadPart;
    } else if (message->Type == COPYFILE2_CALLBACK_STREAM_FINISHED) {
        copy.progress.bytes = message->Info.StreamFinished.uliTotalBytesTransferred.QuadPart;
    }

    copy.changed.wait(guard, [&] { return !copy.paused || copy.cancelled; });
    return copy.cancelled ? COPYFILE2_PROGRESS_CANCEL : COPYFILE2_PROGRESS_CONTINUE;
}

void copy_file(jcn_copy& copy, const std::wstring& source, const std::wstring& staged) noexcept {
    {
        std::unique_lock guard(copy.lock);
        copy.changed.wait(guard, [&] { return !copy.paused || copy.cancelled; });
        if (copy.cancelled) {
            copy.progress.done = 1;
            copy.progress.status = ERROR_REQUEST_ABORTED;
            copy.changed.notify_all();
            return;
        }
    }

    const DWORD attributes = GetFileAttributesW(source.c_str());
    uint32_t status;
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        status = GetLastError();
    } else if (attributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT)) {
        status = ERROR_NOT_SUPPORTED;
    } else {
        COPYFILE2_EXTENDED_PARAMETERS options{};
        options.dwSize = sizeof(options);
        options.dwCopyFlags = COPY_FILE_FAIL_IF_EXISTS | COPY_FILE_COPY_SYMLINK;
        options.pProgressRoutine = copy_progress;
        options.pvCallbackContext = &copy;
        status = win32_status(CopyFile2(source.c_str(), staged.c_str(), &options));
    }
    {
        const std::lock_guard guard(copy.lock);
        copy.progress.done = 1;
        copy.progress.status = status;
    }
    copy.changed.notify_all();
}

bool valid(const uint16_t* path) noexcept {
    return path && *path != 0;
}
}

uint32_t jcn_copy_open(const uint16_t* source, const uint16_t* staged, jcn_copy** out) {
    if (!out) return ERROR_INVALID_PARAMETER;
    *out = nullptr;
    if (!valid(source) || !valid(staged)) return ERROR_INVALID_PARAMETER;
    try {
        auto copy = std::make_unique<jcn_copy>();
        auto from = std::wstring(reinterpret_cast<LPCWSTR>(source));
        auto to = std::wstring(reinterpret_cast<LPCWSTR>(staged));
        copy->worker = std::thread([state = copy.get(), from = std::move(from), to = std::move(to)] {
            copy_file(*state, from, to);
        });
        *out = copy.release();
        return ERROR_SUCCESS;
    } catch (const std::bad_alloc&) {
        return ERROR_NOT_ENOUGH_MEMORY;
    } catch (...) {
        return ERROR_GEN_FAILURE;
    }
}

uint32_t jcn_copy_poll(jcn_copy* copy, uint32_t timeout_ms, uint32_t action, jcn_copy_progress* out) {
    if (!copy || !out || timeout_ms == INFINITE || action > JCN_COPY_CANCEL) return ERROR_INVALID_PARAMETER;
    std::unique_lock guard(copy->lock);
    copy->paused = action == JCN_COPY_PAUSE;
    copy->cancelled = copy->cancelled || action == JCN_COPY_CANCEL;
    copy->changed.notify_all();
    copy->changed.wait_for(guard, std::chrono::milliseconds(timeout_ms), [&] { return copy->progress.done != 0; });
    *out = copy->progress;
    return ERROR_SUCCESS;
}

void jcn_copy_close(jcn_copy* copy) {
    if (!copy) return;
    {
        const std::lock_guard guard(copy->lock);
        copy->cancelled = true;
    }
    copy->changed.notify_all();
    copy->worker.join();
    delete copy;
}

uint32_t jcn_move_new(const uint16_t* source, const uint16_t* target) {
    if (!valid(source) || !valid(target)) return ERROR_INVALID_PARAMETER;
    if (MoveFileWithProgressW(reinterpret_cast<LPCWSTR>(source), reinterpret_cast<LPCWSTR>(target), nullptr, nullptr, 0)) {
        return ERROR_SUCCESS;
    }
    return GetLastError();
}

uint32_t jcn_discard_copy(const uint16_t* staged) {
    if (!valid(staged)) return ERROR_INVALID_PARAMETER;
    const auto path = reinterpret_cast<LPCWSTR>(staged);
    if (DeleteFileW(path)) return ERROR_SUCCESS;
    const DWORD error = GetLastError();
    if (error == ERROR_FILE_NOT_FOUND || error == ERROR_PATH_NOT_FOUND) return ERROR_SUCCESS;
    if (error != ERROR_ACCESS_DENIED) return error;

    const DWORD attributes = GetFileAttributesW(path);
    if (attributes == INVALID_FILE_ATTRIBUTES) {
        const auto status = GetLastError();
        return status == ERROR_FILE_NOT_FOUND ? ERROR_SUCCESS : status;
    }
    if (!(attributes & FILE_ATTRIBUTE_READONLY) || (attributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT))) {
        return error;
    }
    if (!SetFileAttributesW(path, FILE_ATTRIBUTE_NORMAL)) return GetLastError();
    if (!DeleteFileW(path)) return GetLastError();
    return ERROR_SUCCESS;
}
