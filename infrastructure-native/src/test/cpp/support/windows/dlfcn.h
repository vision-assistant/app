#pragma once
#define WIN32_LEAN_AND_MEAN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <cstring>
#include <cstdlib>
constexpr int RTLD_NOW = 2, RTLD_LOCAL = 0, RTLD_GLOBAL = 256;
inline void* dlopen(const char* path, int) {
    if (std::strcmp(path, "libonnxruntime.so") == 0) {
        path = std::getenv("VA_HOST_ORT");
        if (!path || !*path) return nullptr;
    }
    return LoadLibraryExA(path, nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
}
inline void* dlsym(void* library, const char* name) {
    return reinterpret_cast<void*>(GetProcAddress(static_cast<HMODULE>(library), name));
}
inline int dlclose(void* library) { return FreeLibrary(static_cast<HMODULE>(library)) ? 0 : -1; }
inline const char* dlerror() { return "Host library or symbol unavailable"; }
