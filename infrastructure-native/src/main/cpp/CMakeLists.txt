cmake_minimum_required(VERSION 3.22.1)
project(va_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

add_library(
    va_native
    SHARED
    jni/jni_bridge.cpp
    jni/jni_vision.cpp
    jni/jni_vlm.cpp
    jni/jni_speech.cpp
    runtime/memory_probe.cpp
    runtime/utf8_sanitizer.cpp
    runtime/native_registry.cpp
    execution/qnn_graph_executor.cpp
    execution/ort_graph_executor.cpp
    image/vision_yuv_neon.cpp
    image/vision_iqa.cpp
    image/vision_prep.cpp
    image/ram_photo.cpp
    image/note_tensor.cpp
    vision/yolo_detector.cpp
    vision/vnd_banknote_fusion.cpp
    vlm/vlm_image.cpp
    vlm/genie_vlm_executor.cpp
    vlm/llama_mtmd_vlm_executor.cpp
    speech/stt/moonshine_tokenizer.cpp
    speech/stt/moonshine_chunker.cpp
    speech/stt/moonshine_encoder.cpp
    speech/stt/moonshine_decoder.cpp
    speech/stt/moonshine_kv_step.cpp
    speech/stt/moonshine_stt.cpp
    speech/tts/espeak_phonemizer.cpp
    speech/tts/piper_dsp.cpp
    speech/tts/piper_text_vi.cpp
    speech/tts/piper_phonemes.cpp
    speech/tts/piper_split.cpp
    speech/tts/piper_tts.cpp
)

target_include_directories(
    va_native
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_include_directories(
    va_native
    SYSTEM
    PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/geniex
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/llama_mtmd
)

target_compile_options(
    va_native
    PRIVATE
    -O3
    -Wall
    -Wextra
    -Werror
    -fvisibility=hidden
)

# Android 15+ Mandatory 16 KB ELF Page Size Alignment
target_link_options(
    va_native
    PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

find_library(LOG_LIB log REQUIRED)
find_library(ANDROID_LIB android REQUIRED)

target_link_libraries(
    va_native
    PRIVATE
    ${LOG_LIB}
    ${ANDROID_LIB}
    dl
    m
)
