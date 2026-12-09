cmake_minimum_required(VERSION 3.16)

# Wi-Fi name, password and token live in secrets.defaults (not committed).
# After editing it, delete the generated "sdkconfig" file so the new values are picked up.
if(EXISTS ${CMAKE_CURRENT_LIST_DIR}/secrets.defaults)
    set(SDKCONFIG_DEFAULTS "sdkconfig.defaults;secrets.defaults")
endif()

include($ENV{IDF_PATH}/tools/cmake/project.cmake)
project(voice_recorder)
