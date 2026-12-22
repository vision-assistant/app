#include "speech/stt/moonshine_kv.h"

#include <array>
#include <cassert>
#include <iostream>
#include <set>
#include <string>

int main() {
    std::string mode, name;
    size_t expected = 0;
    std::set<size_t> inputSlots;
    std::set<size_t> outputSlots;
    size_t ambiguous = 0;
    while (std::cin >> mode >> name >> expected) {
        const bool past = mode == "inputs";
        assert(past || mode == "outputs");
        const auto slot = va_native::moonshineSlot(name, past, 6);
        assert(slot && *slot == expected);
        auto& slots = past ? inputSlots : outputSlots;
        assert(slots.insert(*slot).second);
        if (name.find("value") != std::string::npos && expected < 6) ++ambiguous;
    }
    assert(inputSlots == outputSlots && inputSlots.size() == 12);
    assert(ambiguous == 12);
    for (const auto& malformed : {"past_key_values_6_value", "past_key_values_1", "past_key_values_0_bad",
                                  "past_key_values_-1_key", "past_key_values_00_key", "present_key_values_1_value"}) {
        assert(!va_native::moonshineSlot(malformed, true, 6));
    }
    assert(va_native::moonshineSlot("past_key_values_10_value", true, 12) == 22);
    std::cout << "inputs=12 outputs=12 legacy_misrouted=12 invalid_rejected=6 multilayer=ok\n";
}
