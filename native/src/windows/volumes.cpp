#include "jcommander_native.h"

#include <windows.h>

#include <bit>
#include <cstddef>

static_assert(sizeof(wchar_t) == sizeof(uint16_t));
static_assert(sizeof(jcn_volume) == 560);
static_assert(offsetof(jcn_volume, root) == 24);
static_assert(offsetof(jcn_volume, label) == 32);

namespace {
class SuppressDrivePrompts {
public:
    SuppressDrivePrompts() noexcept
        : restore_(SetThreadErrorMode(GetThreadErrorMode() | SEM_FAILCRITICALERRORS, &previous_) != FALSE) {}

    ~SuppressDrivePrompts() {
        if (restore_) SetThreadErrorMode(previous_, nullptr);
    }

    SuppressDrivePrompts(const SuppressDrivePrompts&) = delete;
    SuppressDrivePrompts& operator=(const SuppressDrivePrompts&) = delete;

private:
    DWORD previous_ = 0;
    bool restore_;
};
}

uint32_t jcn_abi_version() {
    return JCN_ABI_VERSION;
}

uint32_t jcn_list_volumes(jcn_volume* volumes, uint32_t capacity, uint32_t* written) {
    if (!volumes || !written) return ERROR_INVALID_PARAMETER;
    *written = 0;

    const DWORD drives = GetLogicalDrives();
    if (drives == 0) return GetLastError();
    const DWORD mask = drives & ((1u << JCN_MAX_DRIVES) - 1);
    if (capacity < static_cast<uint32_t>(std::popcount(mask))) return ERROR_INSUFFICIENT_BUFFER;

    const SuppressDrivePrompts quiet;
    for (uint32_t index = 0; index < JCN_MAX_DRIVES; ++index) {
        if ((mask & (1u << index)) == 0) continue;

        auto& volume = volumes[(*written)++];
        volume = {};
        const wchar_t root[] = {static_cast<wchar_t>(L'A' + index), L':', L'\\', L'\0'};
        for (size_t i = 0; i < 4; ++i) volume.root[i] = static_cast<uint16_t>(root[i]);
        volume.drive_type = GetDriveTypeW(root);

        wchar_t label[JCN_VOLUME_LABEL_CAPACITY]{};
        if (GetVolumeInformationW(root, label, JCN_VOLUME_LABEL_CAPACITY, nullptr, nullptr, nullptr, nullptr, 0)) {
            for (size_t i = 0; i + 1 < JCN_VOLUME_LABEL_CAPACITY && label[i] != L'\0'; ++i) {
                volume.label[i] = static_cast<uint16_t>(label[i]);
            }
        }

        ULARGE_INTEGER available{}, total{};
        if (GetDiskFreeSpaceExW(root, &available, &total, nullptr)) {
            volume.has_space = 1;
            volume.available_bytes = available.QuadPart;
            volume.total_bytes = total.QuadPart;
        }
    }
    return ERROR_SUCCESS;
}
