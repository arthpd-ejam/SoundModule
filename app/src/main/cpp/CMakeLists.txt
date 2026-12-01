cmake_minimum_required(VERSION 3.22.1)
project(soundmodule CXX)

find_package(oboe REQUIRED CONFIG)

add_library(soundmodule SHARED engine.cpp)

# Always optimize: the synth renders audio in real time, even in debug builds.
target_compile_options(soundmodule PRIVATE -O2 -Wall)

target_link_libraries(soundmodule oboe::oboe android log)
