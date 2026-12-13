#include "common.hpp"

#include <commctrl.h>
#include <commoncontrols.h>
#include <shellapi.h>
#include <shlobj.h>
#include <wrl/client.h>

#include <algorithm>
#include <cmath>

using Microsoft::WRL::ComPtr;

namespace {
using namespace jcn;

struct Bitmaps {
    ICONINFO info{};
    ~Bitmaps() {
        if (info.hbmColor) DeleteObject(info.hbmColor);
        if (info.hbmMask) DeleteObject(info.hbmMask);
    }
};

bool read_bits(HBITMAP bitmap, int width, int height, std::vector<uint32_t>& pixels) {
    BITMAPINFO header{};
    header.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    header.bmiHeader.biWidth = width;
    header.bmiHeader.biHeight = -height; // top-down rows
    header.bmiHeader.biPlanes = 1;
    header.bmiHeader.biBitCount = 32;
    header.bmiHeader.biCompression = BI_RGB;
    pixels.assign(static_cast<size_t>(width) * static_cast<size_t>(height), 0);
    const HDC screen = GetDC(nullptr);
    if (!screen) return false;
    const int rows = GetDIBits(screen, bitmap, 0, static_cast<UINT>(height), pixels.data(), &header, DIB_RGB_COLORS);
    ReleaseDC(nullptr, screen);
    return rows == height;
}

// Straight-alpha ARGB of an icon; icons without an alpha channel take it from their mask.
bool icon_pixels(HICON icon, std::vector<uint32_t>& pixels, int& width, int& height) {
    Bitmaps bitmaps;
    if (!GetIconInfo(icon, &bitmaps.info)) return false;
    BITMAP shape{};
    const HBITMAP reference = bitmaps.info.hbmColor ? bitmaps.info.hbmColor : bitmaps.info.hbmMask;
    if (!reference || !GetObjectW(reference, sizeof(shape), &shape)) return false;
    width = shape.bmWidth;
    height = bitmaps.info.hbmColor ? shape.bmHeight : shape.bmHeight / 2;
    if (width <= 0 || height <= 0) return false;

    const size_t count = static_cast<size_t>(width) * static_cast<size_t>(height);
    if (bitmaps.info.hbmColor) {
        if (!read_bits(bitmaps.info.hbmColor, width, height, pixels)) return false;
        if (std::any_of(pixels.begin(), pixels.end(), [](uint32_t pixel) { return (pixel >> 24) != 0; })) return true;
        std::vector<uint32_t> mask;
        if (!bitmaps.info.hbmMask || !read_bits(bitmaps.info.hbmMask, width, height, mask)) {
            for (auto& pixel : pixels) pixel |= 0xFF000000u;
            return true;
        }
        for (size_t index = 0; index < count; ++index) {
            pixels[index] = (pixels[index] & 0x00FFFFFFu) | ((mask[index] & 0x00FFFFFFu) ? 0u : 0xFF000000u);
        }
        return true;
    }

    // Monochrome icon: AND mask on top, XOR image below.
    std::vector<uint32_t> mask;
    if (!read_bits(bitmaps.info.hbmMask, width, height * 2, mask)) return false;
    pixels.assign(count, 0);
    for (size_t index = 0; index < count; ++index) {
        const bool transparent = (mask[index] & 0x00FFFFFFu) != 0;
        const uint32_t color = mask[count + index] & 0x00FFFFFFu;
        pixels[index] = transparent && color == 0 ? 0u : (0xFF000000u | color);
    }
    return true;
}

// Area-weighted resampling with premultiplied accumulation.
void resample(const std::vector<uint32_t>& source, int width, int height, uint32_t size, uint32_t* target) {
    if (width == static_cast<int>(size) && height == static_cast<int>(size)) {
        std::copy(source.begin(), source.end(), target);
        return;
    }
    const double step_x = static_cast<double>(width) / size;
    const double step_y = static_cast<double>(height) / size;
    for (uint32_t row = 0; row < size; ++row) {
        const double top = row * step_y, bottom = top + step_y;
        for (uint32_t column = 0; column < size; ++column) {
            const double left = column * step_x, right = left + step_x;
            double alpha = 0, red = 0, green = 0, blue = 0, weight = 0;
            for (int y = static_cast<int>(top); y < static_cast<int>(std::ceil(bottom)) && y < height; ++y) {
                const double cover_y = std::min(bottom, y + 1.0) - std::max(top, static_cast<double>(y));
                for (int x = static_cast<int>(left); x < static_cast<int>(std::ceil(right)) && x < width; ++x) {
                    const double cover = cover_y * (std::min(right, x + 1.0) - std::max(left, static_cast<double>(x)));
                    if (cover <= 0) continue;
                    const uint32_t pixel = source[static_cast<size_t>(y) * width + x];
                    const double a = (pixel >> 24) * cover;
                    alpha += a;
                    red += ((pixel >> 16) & 0xFF) * a;
                    green += ((pixel >> 8) & 0xFF) * a;
                    blue += (pixel & 0xFF) * a;
                    weight += cover;
                }
            }
            uint32_t result = 0;
            if (alpha > 0 && weight > 0) {
                const auto channel = [](double value) {
                    return static_cast<uint32_t>(std::clamp(std::lround(value), 0L, 255L));
                };
                result = (channel(alpha / weight) << 24) | (channel(red / alpha) << 16) |
                    (channel(green / alpha) << 8) | channel(blue / alpha);
            }
            target[static_cast<size_t>(row) * size + column] = result;
        }
    }
}

// The smallest system image list that is at least as large as requested, else the largest.
ComPtr<IImageList> image_list(uint32_t size) {
    ComPtr<IImageList> best;
    for (const int kind : {SHIL_SMALL, SHIL_LARGE, SHIL_EXTRALARGE, SHIL_JUMBO}) {
        ComPtr<IImageList> list;
        if (FAILED(SHGetImageList(kind, IID_PPV_ARGS(&list)))) continue;
        int width = 0, height = 0;
        if (FAILED(list->GetIconSize(&width, &height))) continue;
        best = list;
        if (width >= static_cast<int>(size)) break;
    }
    return best;
}
}

uint32_t jcn_icon(const uint16_t* path, uint32_t flags, uint32_t size, uint32_t* argb, uint32_t capacity) {
    if (!valid(path) || !argb || size == 0 || size > 256 || capacity < size * size) return ERROR_INVALID_PARAMETER;
    return guarded([&]() -> uint32_t {
        const std::wstring name(wide(path));
        return query_thread().run([&](HWND) -> uint32_t {
            SHFILEINFOW info{};
            UINT request = SHGFI_SYSICONINDEX;
            DWORD attributes = 0;
            if (!(flags & JCN_ICON_REAL_FILE)) {
                request |= SHGFI_USEFILEATTRIBUTES;
                attributes = (flags & JCN_ICON_DIRECTORY) ? FILE_ATTRIBUTE_DIRECTORY : FILE_ATTRIBUTE_NORMAL;
            }
            if (!SHGetFileInfoW(name.c_str(), attributes, &info, sizeof(info), request)) return ERROR_NOT_FOUND;

            const auto list = image_list(size);
            if (!list) return ERROR_NOT_SUPPORTED;
            HICON icon = nullptr;
            if (auto status = status_of(list->GetIcon(info.iIcon, ILD_TRANSPARENT, &icon)); status != ERROR_SUCCESS) {
                return status;
            }
            std::vector<uint32_t> pixels;
            int width = 0, height = 0;
            const bool read = icon_pixels(icon, pixels, width, height);
            DestroyIcon(icon);
            if (!read) return ERROR_INVALID_DATA;
            resample(pixels, width, height, size, argb);
            return ERROR_SUCCESS;
        });
    });
}
