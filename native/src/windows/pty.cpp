#include "common.hpp"

#include <array>
#include <atomic>
#include <chrono>
#include <cstddef>
#include <cstring>

namespace {
using namespace jcn;

// Resolved at run time so the DLL still loads on systems without ConPTY (before Windows 10 1809).
struct ConPty {
    decltype(&CreatePseudoConsole) create = nullptr;
    decltype(&ResizePseudoConsole) resize = nullptr;
    decltype(&ClosePseudoConsole) close = nullptr;
};

const ConPty* conpty() noexcept {
    static const ConPty api = [] {
        ConPty functions;
        if (const auto kernel = GetModuleHandleW(L"kernel32.dll")) {
            functions.create = reinterpret_cast<decltype(&CreatePseudoConsole)>(GetProcAddress(kernel, "CreatePseudoConsole"));
            functions.resize = reinterpret_cast<decltype(&ResizePseudoConsole)>(GetProcAddress(kernel, "ResizePseudoConsole"));
            functions.close = reinterpret_cast<decltype(&ClosePseudoConsole)>(GetProcAddress(kernel, "ClosePseudoConsole"));
        }
        return functions;
    }();
    return api.create && api.resize && api.close ? &api : nullptr;
}

constexpr size_t buffer_limit = 4u << 20; // the reader stops pulling output beyond this backlog

COORD dimensions(uint32_t columns, uint32_t rows) noexcept {
    const auto clamp = [](uint32_t value) { return static_cast<SHORT>(value < 1 ? 1 : (value > 32767 ? 32767 : value)); };
    return COORD{clamp(columns), clamp(rows)};
}

void close_handle(HANDLE& handle) noexcept {
    if (handle && handle != INVALID_HANDLE_VALUE) CloseHandle(handle);
    handle = nullptr;
}
}

struct jcn_pty {
    const ConPty* api = nullptr;
    HPCON console = nullptr; // guarded by console_lock
    HANDLE input = nullptr;  // our write end
    HANDLE output = nullptr; // our read end
    HANDLE process = nullptr;
    HANDLE job = nullptr;

    std::mutex console_lock;
    std::mutex lock;
    std::condition_variable changed;
    std::vector<char> pending;
    size_t offset = 0;
    bool eof = false;
    bool killed = false;
    bool reader_done = false;
    uint32_t read_error = ERROR_SUCCESS;

    std::thread reader;
    std::thread waiter;

    // Closing the pseudo console ends conhost, which flushes and closes the output pipe.
    void close_console() noexcept {
        HPCON current;
        {
            const std::lock_guard guard(console_lock);
            current = std::exchange(console, nullptr);
        }
        if (current) api->close(current);
    }

    void read_loop() noexcept {
        std::array<char, 16384> chunk;
        for (;;) {
            DWORD count = 0;
            const BOOL ok = ReadFile(output, chunk.data(), static_cast<DWORD>(chunk.size()), &count, nullptr);
            const DWORD error = ok ? ERROR_SUCCESS : GetLastError();
            std::unique_lock guard(lock);
            if (!ok) {
                // A broken pipe is the regular end; an aborted read comes from close.
                if (!killed && error != ERROR_BROKEN_PIPE && error != ERROR_OPERATION_ABORTED) read_error = error;
                eof = true;
                reader_done = true;
                guard.unlock();
                changed.notify_all();
                return;
            }
            if (count == 0) continue;
            changed.wait(guard, [&] { return killed || pending.size() - offset < buffer_limit; });
            if (killed) continue; // keep draining so conhost can shut down
            if (offset > 0 && offset == pending.size()) {
                pending.clear();
                offset = 0;
            } else if (offset > (1u << 16) && offset * 2 > pending.size()) {
                pending.erase(pending.begin(), pending.begin() + static_cast<std::ptrdiff_t>(offset));
                offset = 0;
            }
            pending.insert(pending.end(), chunk.data(), chunk.data() + count);
            guard.unlock();
            changed.notify_all();
        }
    }

    void wait_loop() noexcept {
        WaitForSingleObject(process, INFINITE);
        close_console();
    }

    void kill() noexcept {
        {
            const std::lock_guard guard(lock);
            killed = true;
        }
        changed.notify_all();
        if (!job || !TerminateJobObject(job, 1)) TerminateProcess(process, 1);
        close_console();
    }
};

uint32_t jcn_pty_open(const uint16_t* command_line, const uint16_t* directory, uint32_t columns, uint32_t rows, jcn_pty** out) {
    if (!out) return ERROR_INVALID_PARAMETER;
    *out = nullptr;
    if (!valid(command_line)) return ERROR_INVALID_PARAMETER;
    const ConPty* api = conpty();
    if (!api) return ERROR_NOT_SUPPORTED;
    pin_module(); // reader and waiter threads run library code until close

    return guarded([&]() -> uint32_t {
        auto pty = std::make_unique<jcn_pty>();
        pty->api = api;

        HANDLE console_input = nullptr, console_output = nullptr;
        if (!CreatePipe(&console_input, &pty->input, nullptr, 0)) return GetLastError();
        if (!CreatePipe(&pty->output, &console_output, nullptr, 0)) {
            const DWORD error = GetLastError();
            close_handle(console_input);
            close_handle(pty->input);
            return error;
        }
        const HRESULT created = api->create(dimensions(columns, rows), console_input, console_output, 0, &pty->console);
        // conhost holds its own duplicates; ours must go or the output never ends.
        close_handle(console_input);
        close_handle(console_output);
        if (FAILED(created)) {
            pty->console = nullptr;
            close_handle(pty->input);
            close_handle(pty->output);
            return status_of(created);
        }

        const auto fail = [&](DWORD error) -> uint32_t {
            pty->close_console();
            close_handle(pty->input);
            close_handle(pty->output);
            close_handle(pty->job);
            return error != ERROR_SUCCESS ? error : ERROR_GEN_FAILURE;
        };

        SIZE_T size = 0;
        InitializeProcThreadAttributeList(nullptr, 1, 0, &size);
        std::vector<std::byte> storage(size);
        const auto attributes = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(storage.data());
        if (!InitializeProcThreadAttributeList(attributes, 1, 0, &size)) return fail(GetLastError());
        if (!UpdateProcThreadAttribute(attributes, 0, PROC_THREAD_ATTRIBUTE_PSEUDOCONSOLE, pty->console,
                sizeof(HPCON), nullptr, nullptr)) {
            const DWORD error = GetLastError();
            DeleteProcThreadAttributeList(attributes);
            return fail(error);
        }

        STARTUPINFOEXW startup{};
        startup.StartupInfo.cb = sizeof(startup);
        // Invalid standard handles: otherwise a host with redirected stdio (build tools, services)
        // passes its pipes to the shell instead of the pseudo console.
        startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
        startup.StartupInfo.hStdInput = INVALID_HANDLE_VALUE;
        startup.StartupInfo.hStdOutput = INVALID_HANDLE_VALUE;
        startup.StartupInfo.hStdError = INVALID_HANDLE_VALUE;
        startup.lpAttributeList = attributes;

        std::wstring command(wide(command_line));
        const wchar_t* working = valid(directory) ? wide(directory) : nullptr;
        PROCESS_INFORMATION started{};
        const BOOL launched = CreateProcessW(nullptr, command.data(), nullptr, nullptr, FALSE,
            EXTENDED_STARTUPINFO_PRESENT | CREATE_SUSPENDED, nullptr, working, &startup.StartupInfo, &started);
        const DWORD launch_error = launched ? ERROR_SUCCESS : GetLastError();
        DeleteProcThreadAttributeList(attributes);
        if (!launched) return fail(launch_error);

        // The job ends the whole tree on close (and when this process dies).
        pty->job = CreateJobObjectW(nullptr, nullptr);
        if (pty->job) {
            JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
            limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
            if (!SetInformationJobObject(pty->job, JobObjectExtendedLimitInformation, &limits, sizeof(limits)) ||
                !AssignProcessToJobObject(pty->job, started.hProcess)) {
                close_handle(pty->job);
            }
        }
        ResumeThread(started.hThread);
        CloseHandle(started.hThread);
        pty->process = started.hProcess;

        auto* state = pty.get();
        try {
            state->reader = std::thread([state] { state->read_loop(); });
            state->waiter = std::thread([state] { state->wait_loop(); });
        } catch (...) {
            state->kill();
            if (state->reader.joinable()) state->reader.join();
            throw;
        }
        *out = pty.release();
        return ERROR_SUCCESS;
    });
}

uint32_t jcn_pty_read(jcn_pty* pty, void* buffer, uint32_t capacity, uint32_t timeout_ms, uint32_t* read) {
    if (!read) return ERROR_INVALID_PARAMETER;
    *read = 0;
    if (!pty || !buffer || capacity == 0 || timeout_ms == INFINITE) return ERROR_INVALID_PARAMETER;
    std::unique_lock guard(pty->lock);
    pty->changed.wait_for(guard, std::chrono::milliseconds(timeout_ms),
        [&] { return pty->pending.size() > pty->offset || pty->eof || pty->killed; });
    const size_t available = pty->pending.size() - pty->offset;
    if (available > 0 && !pty->killed) {
        const size_t count = available < capacity ? available : capacity;
        memcpy(buffer, pty->pending.data() + pty->offset, count);
        pty->offset += count;
        *read = static_cast<uint32_t>(count);
        guard.unlock();
        pty->changed.notify_all();
        return ERROR_SUCCESS;
    }
    if (pty->eof || pty->killed) return pty->read_error != ERROR_SUCCESS ? pty->read_error : ERROR_HANDLE_EOF;
    return ERROR_SUCCESS;
}

uint32_t jcn_pty_write(jcn_pty* pty, const void* data, uint32_t length) {
    if (!pty || (!data && length != 0)) return ERROR_INVALID_PARAMETER;
    {
        const std::lock_guard guard(pty->lock);
        if (pty->killed) return ERROR_BROKEN_PIPE;
    }
    auto cursor = static_cast<const char*>(data);
    while (length > 0) {
        DWORD written = 0;
        if (!WriteFile(pty->input, cursor, length, &written, nullptr)) return GetLastError();
        cursor += written;
        length -= written;
    }
    return ERROR_SUCCESS;
}

uint32_t jcn_pty_resize(jcn_pty* pty, uint32_t columns, uint32_t rows) {
    if (!pty) return ERROR_INVALID_PARAMETER;
    const std::lock_guard guard(pty->console_lock);
    if (!pty->console) return ERROR_SUCCESS; // the shell has ended
    return status_of(pty->api->resize(pty->console, dimensions(columns, rows)));
}

uint32_t jcn_pty_status(jcn_pty* pty, uint32_t* alive, uint32_t* exit_code) {
    if (!pty || !alive || !exit_code) return ERROR_INVALID_PARAMETER;
    *alive = 0;
    *exit_code = 0;
    const DWORD wait = WaitForSingleObject(pty->process, 0);
    if (wait == WAIT_TIMEOUT) {
        *alive = 1;
        return ERROR_SUCCESS;
    }
    if (wait != WAIT_OBJECT_0) return GetLastError();
    DWORD code = 0;
    if (!GetExitCodeProcess(pty->process, &code)) return GetLastError();
    *exit_code = code;
    return ERROR_SUCCESS;
}

void jcn_pty_kill(jcn_pty* pty) {
    if (pty) pty->kill();
}

void jcn_pty_close(jcn_pty* pty) {
    if (!pty) return;
    pty->kill();
    if (pty->waiter.joinable()) pty->waiter.join();
    if (pty->reader.joinable()) {
        // conhost closes the pipe when the console closes; cancelling the read is the fallback.
        for (int attempt = 0; attempt < 100; ++attempt) {
            {
                std::unique_lock guard(pty->lock);
                if (pty->changed.wait_for(guard, std::chrono::milliseconds(50), [&] { return pty->reader_done; })) break;
            }
            CancelSynchronousIo(pty->reader.native_handle());
        }
        pty->reader.join();
    }
    close_handle(pty->input);
    close_handle(pty->output);
    close_handle(pty->process);
    close_handle(pty->job);
    delete pty;
}
