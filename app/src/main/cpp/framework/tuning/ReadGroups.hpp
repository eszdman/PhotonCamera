#pragma once

#include "Preferences.hpp"
#include <algorithm>
#include <initializer_list>
#include <locale>
#include <sstream>
#include <stdexcept>
#include <string_view>
#include <tuple>
#include <type_traits>

namespace photon::tuning {
// Only the generated field groups are staged. Shot buffers stay in place on reload.
template<class Group>
Group readGroup(const Preferences& preferences) {
    Group group;
    readFields(group, [&](const char* key, auto& field, std::initializer_list<std::string_view> choices = {}) {
        const auto found = preferences.find(key);
        if (found == preferences.end()) return;
        const auto& text = found->second;
        using T = std::decay_t<decltype(field)>;
        if constexpr (std::is_same_v<T, std::string>) {
            if (text.find_first_not_of(" \t\r\n") != std::string::npos)
                field = text;
        } else if constexpr (std::is_enum_v<T>) {
            if (text.find_first_not_of(" \t\r\n") == std::string::npos) return;
            const auto selected = std::find(choices.begin(), choices.end(), text);
            field = static_cast<T>(selected == choices.end() ? 0 : selected - choices.begin());
        } else if constexpr (std::is_same_v<T, bool>) {
            if (text == "1" || text == "true") field = true;
            else if (text == "0" || text == "false") field = false;
            else throw std::invalid_argument(key);
        } else {
            std::istringstream stream(text);
            stream.imbue(std::locale::classic());
            if (!(stream >> field) || !(stream >> std::ws).eof())
                throw std::invalid_argument(key);
        }
    });
    return group;
}
template<class... Groups>
void readGroups(std::tuple<Groups&...> groups, const Preferences& preferences) {
    groups = std::make_tuple(readGroup<Groups>(preferences)...);
}
} // namespace photon::tuning
