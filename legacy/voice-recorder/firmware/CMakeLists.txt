cmake_minimum_required(VERSION 3.16)

# Build settings: sdkconfig.defaults, then your private secrets.defaults (not committed; its
# device secrets are not built in, see README), then any files in VREC_EXTRA_DEFAULTS, e.g.
# -D VREC_EXTRA_DEFAULTS=sdkconfig.release for a release build.
# After editing them, delete the generated "sdkconfig" file so the new values are picked up.
set(SDKCONFIG_DEFAULTS "sdkconfig.defaults")
if(EXISTS ${CMAKE_CURRENT_LIST_DIR}/secrets.defaults)
    list(APPEND SDKCONFIG_DEFAULTS "secrets.defaults")
endif()
if(VREC_EXTRA_DEFAULTS)
    list(APPEND SDKCONFIG_DEFAULTS ${VREC_EXTRA_DEFAULTS})
endif()

include($ENV{IDF_PATH}/tools/cmake/project.cmake)
project(voice_recorder)
