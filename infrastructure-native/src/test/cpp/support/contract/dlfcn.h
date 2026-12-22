#pragma once
// Only executables providing their own ABI test doubles use this include path.
constexpr int RTLD_NOW = 2, RTLD_LOCAL = 0, RTLD_GLOBAL = 256;
#ifdef VA_TEST_ESPEAK
void* shim_open(const char*, int);
void* shim_sym(void*, const char*);
int shim_close(void*);
inline void* dlopen(const char* path, int mode) { return shim_open(path, mode); }
inline int dlclose(void* handle) { return shim_close(handle); }
inline void* dlsym(void* handle, const char* sym) { return shim_sym(handle, sym); }
#else
void* dlsym(void*, const char*);
inline void* dlopen(const char*, int) { static int handle; return &handle; }
inline int dlclose(void*) { return 0; }
#endif
inline const char* dlerror() { return nullptr; }
