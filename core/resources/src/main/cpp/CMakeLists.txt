cmake_minimum_required(VERSION 3.22.1)
project(pb_probe C)
add_library(pb_probe SHARED opencl_probe.c)
target_link_libraries(pb_probe dl log)
