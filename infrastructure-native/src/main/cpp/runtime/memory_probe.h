#pragma once

namespace va_native {

/**
 * Reads /proc/meminfo MemAvailable and /proc/self/statm RSS accurately across
 * both 4 KB and Android 15+ 16 KB page kernels via sysconf(_SC_PAGESIZE).
 */
struct MemoryProbe {
    static int readMemAvailableMb();
    static int readProcessRssMb();
};

}  // namespace va_native
