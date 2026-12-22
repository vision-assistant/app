#pragma once

#include <cstdint>
#include <map>
#include <string>
#include <vector>

namespace va_native::piper {

// Owned by one PiperTts, under its inference lock. The map belongs to one installed bundle.
class PhonemeInventory {
public:
    bool load(const std::string& directory);
    std::vector<int64_t> encode(const std::string& ipa) const;

private:
    std::map<std::string, std::vector<int64_t>> symbols_;
    std::string directory_;
};

}  // namespace va_native::piper
