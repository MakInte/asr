# The Pocket app on this Mac: its own C, the SDK's real screen code
# (muse_apps_ui.c) and the LVGL release the gadget uses. ../test.sh runs it.
cmake_minimum_required(VERSION 3.24)
project(pocket_test LANGUAGES C)
set(SDK "${CMAKE_CURRENT_SOURCE_DIR}/../sdk/esp32")
find_package(SDL2 CONFIG QUIET)   # a target the simulator finds must exist here too
add_subdirectory("${SDK}/simulator" sim EXCLUDE_FROM_ALL)
get_directory_property(LVGL_TARGET DIRECTORY "${SDK}/simulator" DEFINITION MUSE_SIM_LVGL_TARGET)
get_directory_property(SDL_TARGET DIRECTORY "${SDK}/simulator" DEFINITION MUSE_SIM_SDL_TARGET)
# The gadget's big clock digits, which the simulator leaves out.
target_compile_definitions(lvgl PUBLIC LV_FONT_MONTSERRAT_48=1)
find_package(Threads REQUIRED)
set(CMAKE_C_STANDARD 11)
set(APPS "${SDK}/components/muse_apps")
set(SAN -fsanitize=address,undefined -fno-omit-frame-pointer)

add_library(pocket OBJECT ../apps/pocket/pocket.c)
target_include_directories(pocket PRIVATE "${APPS}/sdk")
target_compile_options(pocket PRIVATE -Wall -Wextra -Werror ${SAN})

add_executable(pocket_test pocket_test.c $<TARGET_OBJECTS:pocket> "${APPS}/muse_apps_text.c")
target_include_directories(pocket_test BEFORE PRIVATE
    "${SDK}/simulator/tests/apps_ui_fakes" "${SDK}/simulator/tests/apps_lvgl_fakes")
target_include_directories(pocket_test PRIVATE "${SDK}/simulator/compat" "${SDK}/components/muse" "${APPS}"
    "${SDK}/components/capabilities_registry/include")
target_compile_definitions(pocket_test PRIVATE MUSE_TYPE_ALL=1)
target_compile_options(pocket_test PRIVATE -Wall -Wno-unused-function -Wno-deprecated-declarations ${SAN})
target_link_options(pocket_test PRIVATE ${SAN})
target_link_libraries(pocket_test PRIVATE ${LVGL_TARGET} ${SDL_TARGET} Threads::Threads m)
if(APPLE)
    target_link_libraries(pocket_test PRIVATE "-framework IOKit")
endif()
