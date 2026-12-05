cmake_minimum_required(VERSION 3.13.2)

# ArmPlay's own small native library: the bridge to the Discord Social SDK (Rich Presence: "Playing ... on ArmPlay").
# The SDK itself (libdiscord_partner_sdk.so) comes inside app/libs/discord_partner_sdk.aar, which packs it into the app;
# the copy in discord/lib/<abi> is only for linking against here.
project(armplaydiscord)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED True)

add_library(discord_partner_sdk SHARED IMPORTED)
set_target_properties(discord_partner_sdk PROPERTIES IMPORTED_LOCATION
        "${CMAKE_CURRENT_SOURCE_DIR}/discord/lib/${ANDROID_ABI}/libdiscord_partner_sdk.so")

add_library(armplaydiscord SHARED discordglue.cpp)
target_include_directories(armplaydiscord PRIVATE discord/include)
target_link_libraries(armplaydiscord discord_partner_sdk log)
target_link_options(armplaydiscord PRIVATE "-Wl,-z,max-page-size=16384")
