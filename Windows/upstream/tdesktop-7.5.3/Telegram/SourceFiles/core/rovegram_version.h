#pragma once

#ifndef ROVEGRAM_BUILD_NUMBER
#define ROVEGRAM_BUILD_NUMBER 20018
#endif

#define ROVEGRAM_PRODUCT_VERSION "1.1.0"
#define ROVEGRAM_STRINGIZE_INNER(x) #x
#define ROVEGRAM_STRINGIZE(x) ROVEGRAM_STRINGIZE_INNER(x)

#ifndef RC_INVOKED
namespace Rovegram {

inline constexpr auto BuildNumber = ROVEGRAM_BUILD_NUMBER;
inline constexpr auto ProductVersion = ROVEGRAM_PRODUCT_VERSION;
inline constexpr auto UpdateChannel = "local";
inline constexpr auto MinimumWindowsBuild = 19045;

} // namespace Rovegram
#endif
