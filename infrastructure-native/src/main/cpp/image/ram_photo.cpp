#include "image/vision_prep.h"

#include <cstring>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <linux/memfd.h>

namespace va_native {

// Uncompressed 24-bit bottom-up BMP. The row width is already 4-byte aligned at 512 px.
bool ScopedEphemeralBmp::encode(const uint8_t* rgb, size_t inputBytes, uint8_t* output, size_t capacity) {
    static_assert(kSide * 3 % 4 == 0);
    if (!rgb || !output || inputBytes != kBytes - kHeader || capacity < kBytes) return false;
    std::memset(output, 0, kHeader);
    const auto word = [output](size_t at, uint32_t value) {
        for (size_t i = 0; i < 4; ++i) output[at + i] = static_cast<uint8_t>(value >> (8 * i));
    };
    output[0] = 'B';
    output[1] = 'M';
    word(2, kBytes);
    word(10, kHeader);
    word(14, 40);  // BITMAPINFOHEADER
    word(18, kSide);
    word(22, kSide);
    output[26] = 1;
    output[28] = 24;
    word(34, kBytes - kHeader);
    for (int y = 0; y < kSide; ++y) {
        const uint8_t* src = rgb + (kSide - 1 - y) * kSide * 3;
        uint8_t* dst = output + kHeader + y * kSide * 3;
        for (int x = 0; x < kSide * 3; x += 3) {
            dst[x] = src[x + 2];
            dst[x + 1] = src[x + 1];
            dst[x + 2] = src[x];
        }
    }
    return true;
}

bool ScopedEphemeralBmp::write(const uint8_t* rgb, size_t inputBytes) {
    wipeNow();
    if (!rgb || inputBytes != kBytes - kHeader) return false;
    const int fd = static_cast<int>(::syscall(SYS_memfd_create, "va-photo", MFD_CLOEXEC));
    if (fd < 0) return false;
    memfd_ = fd;
    if (::ftruncate(fd, kBytes) != 0) {
        wipeNow();
        return false;
    }
    void* mapped = ::mmap(nullptr, kBytes, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0);
    if (mapped == MAP_FAILED) {
        wipeNow();
        return false;
    }
    const bool ok = encode(rgb, inputBytes, static_cast<uint8_t*>(mapped), kBytes);
    ::munmap(mapped, kBytes);
    if (!ok) {
        wipeNow();
        return false;
    }
    path_ = "/proc/self/fd/" + std::to_string(fd);
#if defined(__ANDROID__)
    // Probe whether SELinux allows open() on /proc/self/fd/<memfd> (denied on Android 16 untrusted_app).
    const int probe = ::open(path_.c_str(), O_RDONLY | O_CLOEXEC);
    if (probe >= 0) {
        ::close(probe);
    }
#endif
    return true;
}

bool ScopedEphemeralBmp::addName(const std::string& linkPath) {
    if (memfd_ < 0 || named_ || linkPath.empty()) return false;
#if defined(__ANDROID__)
    // Android 16 SELinux denies untrusted_app open() on /proc/self/fd/<memfd> (appdomain_tmpfs).
    // Materialize an O_EXCL 0600 ephemeral BMP inside app private cache and zero-fill + unlink in wipeNow().
    struct stat st{};
    if (::lstat(linkPath.c_str(), &st) == 0 && (S_ISLNK(st.st_mode) || S_ISREG(st.st_mode))) {
        ::unlink(linkPath.c_str());
    }
    void* mapped = ::mmap(nullptr, kBytes, PROT_READ, MAP_SHARED, memfd_, 0);
    if (mapped == MAP_FAILED) return false;
    const int outFd = ::open(linkPath.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
    if (outFd < 0) {
        ::munmap(mapped, kBytes);
        return false;
    }
    size_t written = 0;
    const auto* ptr = static_cast<const uint8_t*>(mapped);
    while (written < kBytes) {
        const ssize_t n = ::write(outFd, ptr + written, kBytes - written);
        if (n <= 0) break;
        written += static_cast<size_t>(n);
    }
    ::close(outFd);
    ::munmap(mapped, kBytes);
    if (written != kBytes) {
        ::unlink(linkPath.c_str());
        return false;
    }
    named_ = true;
    path_ = linkPath;
    return true;
#else
    // A plugin may require an extension. Never replace an existing path or write bytes to it.
    if (::symlink(path_.c_str(), linkPath.c_str()) != 0) return false;
    named_ = true;
    path_ = linkPath;
    return true;
#endif
}

void ScopedEphemeralBmp::wipeNow() {
    if (named_) {
#if defined(__ANDROID__)
        const int fd = ::open(path_.c_str(), O_WRONLY | O_CLOEXEC);
        if (fd >= 0) {
            uint8_t zeros[4096]{};
            for (size_t rem = kBytes; rem > 0;) {
                const size_t chunk = rem < sizeof(zeros) ? rem : sizeof(zeros);
                if (::write(fd, zeros, chunk) <= 0) break;
                rem -= chunk;
            }
            ::ftruncate(fd, 0);
            ::close(fd);
        }
#endif
        ::unlink(path_.c_str());
    }
    if (memfd_ >= 0) {
        // Drop the RAM pages before closing. Process death also closes this private descriptor.
        ::ftruncate(memfd_, 0);
        ::close(memfd_);
    }
    named_ = false;
    memfd_ = -1;
    path_.clear();
}

ScopedEphemeralBmp::~ScopedEphemeralBmp() {
    wipeNow();
}

}  // namespace va_native
