cmake_minimum_required(VERSION 3.22.1)
project(mtkcap C)

add_executable(mtkcap mtkcap.c)
set_target_properties(mtkcap PROPERTIES
    OUTPUT_NAME "mtkcap"
    PREFIX "lib"
    SUFFIX ".so"
)
