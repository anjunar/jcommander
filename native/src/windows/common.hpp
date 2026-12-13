#pragma once

// Internal helpers shared by the shell, COM and terminal parts of the library. Nothing here
// crosses the C ABI.

#include "jcommander_native.h"

#include <windows.h>

#include <condition_variable>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <vector>

namespace jcn {

static_assert(sizeof(wchar_t) == sizeof(uint16_t));

// Status codes are Win32 codes. An HRESULT without a Win32 equivalent is passed on unchanged;
// its high bit tells it apart from a Win32 code.
uint32_t status_of(HRESULT result) noexcept;

inline const wchar_t* wide(const uint16_t* text) noexcept {
    return reinterpret_cast<const wchar_t*>(text);
}

inline bool valid(const uint16_t* text) noexcept {
    return text && *text != 0;
}

// No C++ exception crosses the C ABI (§5.4).
template <class Body>
uint32_t guarded(Body&& body) noexcept {
    try {
        return body();
    } catch (const std::bad_alloc&) {
        return ERROR_NOT_ENOUGH_MEMORY;
    } catch (...) {
        return ERROR_GEN_FAILURE;
    }
}

// Splits a list of NUL-separated strings that ends with an empty string.
std::vector<std::wstring> split_list(const uint16_t* items);

// Keeps the DLL mapped for the rest of the process once a library-owned thread runs its code.
void pin_module() noexcept;
HINSTANCE module_instance() noexcept;

// Library-owned single-threaded apartment with a message loop and a hidden top-level owner
// window (§5.4). Jobs run one after another; a job posted while another job runs a modal loop
// (context menu, dialog) waits until that job returns, so jobs never nest.
class StaThread {
public:
    using Job = std::function<uint32_t(HWND owner)>;

    explicit StaThread(const wchar_t* name);
    ~StaThread();
    StaThread(const StaThread&) = delete;
    StaThread& operator=(const StaThread&) = delete;

    // Runs the job on the apartment thread and waits for its status. Never call it from the
    // apartment thread itself.
    uint32_t run(Job job);

    // The menu messages of the active context menu go to this handler first (IContextMenu2/3).
    using MenuHandler = std::function<bool(UINT, WPARAM, LPARAM, LRESULT*)>;
    void set_menu_handler(MenuHandler handler);

private:
    struct Pending;

    void loop(std::wstring name);
    void drain();
    static bool register_class() noexcept;
    static LRESULT CALLBACK window_proc(HWND window, UINT message, WPARAM wparam, LPARAM lparam);

    std::mutex lock_;
    std::condition_variable ready_;
    std::deque<std::shared_ptr<Pending>> queue_;
    HWND window_ = nullptr;
    uint32_t start_status_ = ERROR_SUCCESS;
    bool started_ = false;
    bool running_job_ = false;
    MenuHandler menu_handler_;
    std::thread thread_;
};

// Shared apartments: one for modal shell UI (open, properties, "open with", context menu), one
// for short queries (icons, links, clipboard, taskbar) so a menu or dialog never blocks them.
StaThread& interactive_thread();
StaThread& query_thread();

}
