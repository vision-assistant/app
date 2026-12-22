#pragma once

#include <cstddef>
#include <optional>
#include <string_view>

namespace va_native {

// The released KV decoder exposes six K tensors followed by six V tensors. The shared
// "key_values" prefix contains both words and must never determine the slot.
inline std::optional<size_t> moonshineSlot(std::string_view name, bool past, size_t layers) {
    const std::string_view prefix = past ? "past_key_values_" : "present_key_values_";
    if (layers == 0 || name.substr(0, prefix.size()) != prefix) return std::nullopt;
    name.remove_prefix(prefix.size());
    const auto split = name.find('_');
    if (split == std::string_view::npos || split == 0 || split > 4 || (split > 1 && name[0] == '0')) {
        return std::nullopt;
    }
    size_t layer = 0;
    for (size_t i = 0; i < split; ++i) {
        if (name[i] < '0' || name[i] > '9') return std::nullopt;
        layer = 10 * layer + static_cast<size_t>(name[i] - '0');
    }
    if (layer >= layers) return std::nullopt;
    const auto role = name.substr(split + 1);
    if (role == "key") return layer;
    if (role == "value") return layer + layers;
    return std::nullopt;
}

}  // namespace va_native
