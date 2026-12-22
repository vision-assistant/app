cmake_minimum_required(VERSION 3.22)
project(va_host_contracts LANGUAGES CXX)
enable_testing()
find_package(Threads REQUIRED)
find_package(Python3 3.9 REQUIRED COMPONENTS Interpreter)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
if(MSVC)
    message(FATAL_ERROR "Use the MinGW-w64 UCRT toolchain or GCC/Clang on Linux")
endif()
add_compile_options(-UNDEBUG -include "${CMAKE_CURRENT_SOURCE_DIR}/support/assertions.h")
set(native "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp")
include_directories(support "${native}" "${native}/third_party/geniex")
function(host_target name)
    add_executable(${name} ${name}.cpp ${ARGN})
    target_link_libraries(${name} PRIVATE Threads::Threads)
    file(MAKE_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/cases/${name}")
endfunction()
function(check_program name)
    add_test(NAME ${name} COMMAND ${ARGN}
        WORKING_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/cases/${name}")
    set_tests_properties(${name} PROPERTIES TIMEOUT 300
        ENVIRONMENT "TMP=${CMAKE_CURRENT_BINARY_DIR}/cases/${name};TEMP=${CMAKE_CURRENT_BINARY_DIR}/cases/${name};TMPDIR=${CMAKE_CURRENT_BINARY_DIR}/cases/${name}")
endfunction()

add_library(image STATIC
    ${native}/image/vision_iqa.cpp ${native}/image/vision_yuv_neon.cpp ${native}/image/vision_prep.cpp ${native}/image/note_tensor.cpp)
add_library(text STATIC ${native}/runtime/utf8_sanitizer.cpp)
add_library(piper_signal STATIC
    ${native}/speech/tts/piper_dsp.cpp
    ${native}/speech/tts/piper_text_vi.cpp
    ${native}/speech/tts/piper_phonemes.cpp)
add_library(vision STATIC ${native}/vision/yolo_detector.cpp ${native}/vision/vnd_banknote_fusion.cpp)
target_link_libraries(vision PUBLIC image)
add_library(ort STATIC ${native}/execution/ort_graph_executor.cpp)
if(WIN32)
    target_include_directories(ort PRIVATE support/windows)
else()
    target_link_libraries(ort PRIVATE ${CMAKE_DL_LIBS})
endif()

host_target(kv_contract)
host_target(espeak_contract ${native}/speech/tts/espeak_phonemizer.cpp)
target_compile_definitions(espeak_contract PRIVATE VA_TEST_ESPEAK)
target_link_libraries(espeak_contract PRIVATE text)
host_target(qnn_contract
    ${native}/execution/qnn_graph_executor.cpp
    ${native}/speech/stt/moonshine_decoder.cpp
    ${native}/speech/stt/moonshine_kv_step.cpp
    ${native}/speech/stt/moonshine_tokenizer.cpp)
target_link_libraries(qnn_contract PRIVATE text)
host_target(vlm_image_contract ${native}/vlm/vlm_image.cpp)
target_compile_options(vlm_image_contract PRIVATE -O2)
check_program(vlm_image_contract $<TARGET_FILE:vlm_image_contract>)
host_target(genie_contract ${native}/vlm/genie_vlm_executor.cpp)
target_include_directories(genie_contract PRIVATE support/ram)
target_link_libraries(genie_contract PRIVATE image text)
foreach(name IN ITEMS espeak_contract qnn_contract genie_contract)
    target_include_directories(${name} PRIVATE support/contract)
endforeach()
host_target(yolo_365_contract ${native}/vision/yolo_detector.cpp)
target_link_libraries(yolo_365_contract PRIVATE image)
# The note oracle uses private preprocessing helpers.
host_target(note_contract)
target_link_libraries(note_contract PRIVATE image)
# This oracle also times repeated full-size resampling. Keep assertions active at -O2.
target_compile_options(note_contract PRIVATE -O2)
target_compile_options(image PRIVATE -O2)
host_target(piper_contract ${native}/speech/tts/piper_tts.cpp ${native}/speech/tts/piper_split.cpp)
target_link_libraries(piper_contract PRIVATE piper_signal text)
foreach(name IN ITEMS espeak_contract note_contract piper_contract qnn_contract yolo_365_contract)
    check_program(${name} $<TARGET_FILE:${name}>)
endforeach()
host_target(fusion_host)
target_link_libraries(fusion_host PRIVATE vision ort)
host_target(release_host
    ${native}/speech/tts/espeak_phonemizer.cpp ${native}/speech/stt/moonshine_chunker.cpp ${native}/speech/stt/moonshine_stt.cpp
    ${native}/speech/stt/moonshine_tokenizer.cpp
    ${native}/speech/stt/moonshine_encoder.cpp
    ${native}/speech/stt/moonshine_decoder.cpp
    ${native}/speech/stt/moonshine_kv_step.cpp
    ${native}/speech/tts/piper_tts.cpp
    ${native}/speech/tts/piper_split.cpp)
target_link_libraries(release_host PRIVATE vision ort piper_signal text)
if(WIN32)
    target_include_directories(release_host PRIVATE support/windows)
endif()
foreach(name IN ITEMS kv_contract genie_contract fusion_host release_host)
    check_program(${name} "${Python3_EXECUTABLE}" -B "${CMAKE_CURRENT_SOURCE_DIR}/fixtures/run.py"
        $<TARGET_FILE:${name}>)
endforeach()
