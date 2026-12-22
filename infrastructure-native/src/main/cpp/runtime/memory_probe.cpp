#include "runtime/memory_probe.h"

#include <algorithm>
#include <fstream>
#include <string>
#include <unistd.h>

namespace va_native {

int MemoryProbe::readMemAvailableMb() {
    std::ifstream f("/proc/meminfo");
    std::string key;
    long kb = 0;
    std::string unit;
    while (f >> key >> kb >> unit) {
        if (key == "MemAvailable:") {
            return static_cast<int>(kb / 1024L);
        }
    }
    return 0;
}

int MemoryProbe::readProcessRssMb() {
    std::ifstream f("/proc/self/statm");
    long sizePages = 0;
    long residentPages = 0;
    if (f >> sizePages >> residentPages) {
        const long rawPageBytes = sysconf(_SC_PAGESIZE);
        const long pageKb = std::max(4L, rawPageBytes > 0 ? (rawPageBytes / 1024L) : 4L);
        return static_cast<int>((residentPages * pageKb) / 1024L);
    }
    return 0;
}

}  // namespace va_native
