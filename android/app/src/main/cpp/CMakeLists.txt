cmake_minimum_required(VERSION 3.22)
project(engine_sound CXX)

set(CMAKE_CXX_STANDARD 17)
# A debug build of the simulator is several times slower and can't keep up with real time
add_compile_options(-O3 -DNDEBUG -w)

set(SIM ${CMAKE_SOURCE_DIR}/engine-sim)
set(DEPS ${SIM}/dependencies/submodules)
file(GLOB SIM_SOURCES
    ${SIM}/src/*.cpp ${SIM}/scripting/src/*.cpp ${SIM}/*.auto.cpp
    ${DEPS}/piranha/src/*.cpp ${DEPS}/simple-2d-constraint-solver/src/*.cpp ${DEPS}/csv-io/src/*.cpp)
list(FILTER SIM_SOURCES EXCLUDE REGEX "/main\\.cpp$")

add_library(engine-sim-core STATIC ${SIM_SOURCES} engine_player.cpp)
target_compile_definitions(engine-sim-core PUBLIC USE_CXX17_FILESYSTEM=1 ATG_ENGINE_SIM_PIRANHA_ENABLED)
target_include_directories(engine-sim-core PUBLIC
    ${SIM} ${DEPS} ${DEPS}/piranha/include ${DEPS}/flex/include)
set_source_files_properties(${SIM}/src/convolution_filter.cpp PROPERTIES COMPILE_OPTIONS -ffast-math)
set_target_properties(engine-sim-core PROPERTIES POSITION_INDEPENDENT_CODE ON)

if(ANDROID)
    add_library(engine_sound SHARED engine_sound.cpp)
    target_link_libraries(engine_sound engine-sim-core aaudio android log)
else()
    add_executable(engine_player_test engine_player_test.cpp)
    target_link_libraries(engine_player_test engine-sim-core)
endif()
