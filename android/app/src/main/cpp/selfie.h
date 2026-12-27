// Which devices have a front camera that sees as much as a wide lens, so that their maker begins to count its zoom at 0.6: Android
// calls the same picture 1. By the name they are sold under, as each of them has another model number in every country.
#pragma once

#include <cctype>
#include <cstdlib>
#include <string>
#include <string_view>

namespace selfie {

/** "OPPO Reno16 5G" is a Reno of 16. 0: it is none of that [family]. */
inline int number(std::string_view name, std::string_view family) {
    std::string all, of;
    // "Reno 15" as "Reno15", but the 14 of "Reno14 5G" ends there.
    for (char c : name) if (!std::isspace(static_cast<unsigned char>(c)) || (!all.empty() && std::isdigit(static_cast<unsigned char>(all.back())))) all += char(std::tolower(static_cast<unsigned char>(c)));
    for (char c : family) of += char(std::tolower(static_cast<unsigned char>(c)));
    const size_t at = all.find(of);
    return at == std::string::npos ? 0 : std::atoi(all.c_str() + at + of.size());
}

/** What the front camera's widest picture is called. [mm]: its lens as on 35 mm film, 0 if that is not known. */
inline float least(std::string_view name, float mm) {
    const bool wide = number(name, "Reno") >= 15 || number(name, "FindX") >= 9;
    return wide && mm < 24 ? 0.6f : 1;      // where an app only gets the middle of the picture it would not be true
}

}  // namespace selfie
