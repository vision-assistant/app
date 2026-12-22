#pragma once

#include <cstddef>
#include <cstdint>
#include <filesystem>

extern "C" {

struct OrtEnv;
struct OrtStatus;
struct OrtMemoryInfo;
struct OrtIoBinding;
struct OrtSession;
struct OrtValue;
struct OrtRunOptions;
struct OrtTypeInfo;
struct OrtTensorTypeAndShapeInfo;
struct OrtSessionOptions;
struct OrtCustomOpDomain;
struct OrtAllocator;
struct OrtKernelInfo;
struct OrtKernelContext;
struct OrtCustomOp;

enum ONNXTensorElementDataType : int {
    ONNX_TENSOR_ELEMENT_DATA_TYPE_UNDEFINED = 0,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT = 1,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT8 = 2,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_INT8 = 3,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT16 = 4,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_INT16 = 5,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_INT32 = 6,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_INT64 = 7,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_STRING = 8,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_BOOL = 9,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT16 = 10,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_DOUBLE = 11,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT32 = 12,
    ONNX_TENSOR_ELEMENT_DATA_TYPE_UINT64 = 13,
};

enum ONNXType : int { ONNX_TYPE_UNKNOWN = 0, ONNX_TYPE_TENSOR = 1 };
enum OrtLoggingLevel : int { ORT_LOGGING_LEVEL_WARNING = 2, ORT_LOGGING_LEVEL_ERROR = 3 };
enum GraphOptimizationLevel : int { ORT_ENABLE_ALL = 99 };
enum ExecutionMode : int { ORT_SEQUENTIAL = 0 };
enum OrtAllocatorType : int { OrtDeviceAllocator = 0, OrtArenaAllocator = 1 };
enum OrtMemType : int { OrtMemTypeDefault = 0 };

using OrtLoggingFunction = void (*)(void*, int, const char*, const char*, const char*, const char*);

struct OrtApiBase {
    const OrtApi* (*GetApi)(uint32_t version) noexcept;
    const char* (*GetVersionString)(void) noexcept;
};
using OrtGetApiBaseFn = const OrtApiBase* (*)() noexcept;

struct OrtApi {
    OrtStatus* (*CreateStatus)(int, const char*) noexcept;                                             // 0
    int (*GetErrorCode)(const OrtStatus*) noexcept;                                                      // 1
    const char* (*GetErrorMessage)(const OrtStatus*) noexcept;                                           // 2
    OrtStatus* (*CreateEnv)(OrtLoggingLevel, const char*, OrtEnv**) noexcept;                            // 3
    OrtStatus* (*CreateEnvWithCustomLogger)(OrtLoggingFunction, void*, OrtLoggingLevel, const char*, OrtEnv**) noexcept; // 4
    OrtStatus* (*EnableTelemetryEvents)(const OrtEnv*) noexcept;                                         // 5
    OrtStatus* (*DisableTelemetryEvents)(const OrtEnv*) noexcept;                                        // 6
    OrtStatus* (*CreateSession)(const OrtEnv*, const std::filesystem::path::value_type*, const OrtSessionOptions*, OrtSession**) noexcept; // 7
    OrtStatus* (*CreateSessionFromArray)(const OrtEnv*, const void*, size_t, const OrtSessionOptions*, OrtSession**) noexcept; // 8
    OrtStatus* (*Run)(OrtSession*, const OrtRunOptions*, const char* const*, const OrtValue* const*, size_t,
                      const char* const*, size_t, OrtValue**) noexcept;                                  // 9
    OrtStatus* (*CreateSessionOptions)(OrtSessionOptions**) noexcept;                                    // 10
    OrtStatus* (*SetOptimizedModelFilePath)(OrtSessionOptions*, const char*) noexcept;                   // 11
    OrtStatus* (*CloneSessionOptions)(const OrtSessionOptions*, OrtSessionOptions**) noexcept;           // 12
    OrtStatus* (*SetSessionExecutionMode)(OrtSessionOptions*, ExecutionMode) noexcept;                   // 13
    OrtStatus* (*EnableProfiling)(OrtSessionOptions*, const char*) noexcept;                             // 14
    OrtStatus* (*DisableProfiling)(OrtSessionOptions*) noexcept;                                         // 15
    OrtStatus* (*EnableMemPattern)(OrtSessionOptions*) noexcept;                                         // 16
    OrtStatus* (*DisableMemPattern)(OrtSessionOptions*) noexcept;                                        // 17
    OrtStatus* (*EnableCpuMemArena)(OrtSessionOptions*) noexcept;                                        // 18
    OrtStatus* (*DisableCpuMemArena)(OrtSessionOptions*) noexcept;                                       // 19
    OrtStatus* (*SetSessionLogId)(OrtSessionOptions*, const char*) noexcept;                             // 20
    OrtStatus* (*SetSessionLogVerbosityLevel)(OrtSessionOptions*, int) noexcept;                         // 21
    OrtStatus* (*SetSessionLogSeverityLevel)(OrtSessionOptions*, int) noexcept;                          // 22
    OrtStatus* (*SetSessionGraphOptimizationLevel)(OrtSessionOptions*, GraphOptimizationLevel) noexcept; // 23
    OrtStatus* (*SetIntraOpNumThreads)(OrtSessionOptions*, int) noexcept;                                // 24
    OrtStatus* (*SetInterOpNumThreads)(OrtSessionOptions*, int) noexcept;                                // 25
    OrtStatus* (*CreateCustomOpDomain)(const char*, OrtCustomOpDomain**) noexcept;                       // 26
    OrtStatus* (*CustomOpDomain_Add)(OrtCustomOpDomain*, const OrtCustomOp*) noexcept;                   // 27
    OrtStatus* (*AddCustomOpDomain)(OrtSessionOptions*, OrtCustomOpDomain*) noexcept;                    // 28
    OrtStatus* (*RegisterCustomOpsLibrary)(OrtSessionOptions*, const char*, void**) noexcept;            // 29
    OrtStatus* (*SessionGetInputCount)(const OrtSession*, size_t*) noexcept;                             // 30
    OrtStatus* (*SessionGetOutputCount)(const OrtSession*, size_t*) noexcept;                            // 31
    OrtStatus* (*SessionGetOverridableInitializerCount)(const OrtSession*, size_t*) noexcept;            // 32
    OrtStatus* (*SessionGetInputTypeInfo)(const OrtSession*, size_t, OrtTypeInfo**) noexcept;            // 33
    OrtStatus* (*SessionGetOutputTypeInfo)(const OrtSession*, size_t, OrtTypeInfo**) noexcept;           // 34
    OrtStatus* (*SessionGetOverridableInitializerTypeInfo)(const OrtSession*, size_t, OrtTypeInfo**) noexcept; // 35
    OrtStatus* (*SessionGetInputName)(const OrtSession*, size_t, OrtAllocator*, char**) noexcept;        // 36
    OrtStatus* (*SessionGetOutputName)(const OrtSession*, size_t, OrtAllocator*, char**) noexcept;       // 37
    OrtStatus* (*SessionGetOverridableInitializerName)(const OrtSession*, size_t, OrtAllocator*, char**) noexcept; // 38
    OrtStatus* (*CreateRunOptions)(OrtRunOptions**) noexcept;                                            // 39
    OrtStatus* (*RunOptionsSetRunLogVerbosityLevel)(OrtRunOptions*, int) noexcept;                       // 40
    OrtStatus* (*RunOptionsSetRunLogSeverityLevel)(OrtRunOptions*, int) noexcept;                        // 41
    OrtStatus* (*RunOptionsSetRunTag)(OrtRunOptions*, const char*) noexcept;                             // 42
    OrtStatus* (*RunOptionsGetRunLogVerbosityLevel)(const OrtRunOptions*, int*) noexcept;                // 43
    OrtStatus* (*RunOptionsGetRunLogSeverityLevel)(const OrtRunOptions*, int*) noexcept;                 // 44
    OrtStatus* (*RunOptionsGetRunTag)(const OrtRunOptions*, const char**) noexcept;                      // 45
    OrtStatus* (*RunOptionsSetTerminate)(OrtRunOptions*) noexcept;                                       // 46
    OrtStatus* (*RunOptionsUnsetTerminate)(OrtRunOptions*) noexcept;                                     // 47
    OrtStatus* (*CreateTensorAsOrtValue)(OrtAllocator*, const int64_t*, size_t, ONNXTensorElementDataType, OrtValue**) noexcept; // 48
    OrtStatus* (*CreateTensorWithDataAsOrtValue)(const OrtMemoryInfo*, void*, size_t, const int64_t*, size_t,
                                                 ONNXTensorElementDataType, OrtValue**) noexcept;        // 49
    OrtStatus* (*IsTensor)(const OrtValue*, int*) noexcept;                                              // 50
    OrtStatus* (*GetTensorMutableData)(OrtValue*, void**) noexcept;                                      // 51
    OrtStatus* (*FillStringTensor)(OrtValue*, const char* const*, size_t) noexcept;                      // 52
    OrtStatus* (*GetStringTensorDataLength)(const OrtValue*, size_t*) noexcept;                          // 53
    OrtStatus* (*GetStringTensorContent)(const OrtValue*, void*, size_t, size_t*, size_t) noexcept;      // 54
    OrtStatus* (*CastTypeInfoToTensorInfo)(const OrtTypeInfo*, const OrtTensorTypeAndShapeInfo**) noexcept; // 55
    OrtStatus* (*GetOnnxTypeFromTypeInfo)(const OrtTypeInfo*, ONNXType*) noexcept;                       // 56
    OrtStatus* (*CreateTensorTypeAndShapeInfo)(OrtTensorTypeAndShapeInfo**) noexcept;                    // 57
    OrtStatus* (*SetTensorElementType)(OrtTensorTypeAndShapeInfo*, ONNXTensorElementDataType) noexcept;  // 58
    OrtStatus* (*SetDimensions)(OrtTensorTypeAndShapeInfo*, const int64_t*, size_t) noexcept;            // 59
    OrtStatus* (*GetTensorElementType)(const OrtTensorTypeAndShapeInfo*, ONNXTensorElementDataType*) noexcept; // 60
    OrtStatus* (*GetDimensionsCount)(const OrtTensorTypeAndShapeInfo*, size_t*) noexcept;                // 61
    OrtStatus* (*GetDimensions)(const OrtTensorTypeAndShapeInfo*, int64_t*, size_t) noexcept;            // 62
    OrtStatus* (*GetSymbolicDimensions)(const OrtTensorTypeAndShapeInfo*, const char**, size_t) noexcept; // 63
    OrtStatus* (*GetTensorShapeElementCount)(const OrtTensorTypeAndShapeInfo*, size_t*) noexcept;        // 64
    OrtStatus* (*GetTensorTypeAndShape)(const OrtValue*, OrtTensorTypeAndShapeInfo**) noexcept;          // 65
    OrtStatus* (*GetTypeInfo)(const OrtValue*, OrtTypeInfo**) noexcept;                                  // 66
    OrtStatus* (*GetValueType)(const OrtValue*, ONNXType*) noexcept;                                     // 67
    OrtStatus* (*CreateMemoryInfo)(const char*, OrtAllocatorType, int, OrtMemType, OrtMemoryInfo**) noexcept; // 68
    OrtStatus* (*CreateCpuMemoryInfo)(OrtAllocatorType, OrtMemType, OrtMemoryInfo**) noexcept;           // 69
    OrtStatus* (*CompareMemoryInfo)(const OrtMemoryInfo*, const OrtMemoryInfo*, int*) noexcept;          // 70
    OrtStatus* (*MemoryInfoGetName)(const OrtMemoryInfo*, const char**) noexcept;                        // 71
    OrtStatus* (*MemoryInfoGetId)(const OrtMemoryInfo*, int*) noexcept;                                  // 72
    OrtStatus* (*MemoryInfoGetMemType)(const OrtMemoryInfo*, OrtMemType*) noexcept;                      // 73
    OrtStatus* (*MemoryInfoGetType)(const OrtMemoryInfo*, OrtAllocatorType*) noexcept;                   // 74
    OrtStatus* (*AllocatorAlloc)(OrtAllocator*, size_t, void**) noexcept;                                // 75
    OrtStatus* (*AllocatorFree)(OrtAllocator*, void*) noexcept;                                          // 76
    OrtStatus* (*AllocatorGetInfo)(const OrtAllocator*, const OrtMemoryInfo**) noexcept;                 // 77
    OrtStatus* (*GetAllocatorWithDefaultOptions)(OrtAllocator**) noexcept;                               // 78
    OrtStatus* (*AddFreeDimensionOverride)(OrtSessionOptions*, const char*, int64_t) noexcept;           // 79
    OrtStatus* (*GetValue)(const OrtValue*, int, OrtAllocator*, OrtValue**) noexcept;                    // 80
    OrtStatus* (*GetValueCount)(const OrtValue*, size_t*) noexcept;                                      // 81
    OrtStatus* (*CreateValue)(const OrtValue* const*, size_t, ONNXType, OrtValue**) noexcept;            // 82
    OrtStatus* (*CreateOpaqueValue)(const char*, const char*, const void*, size_t, OrtValue**) noexcept; // 83
    OrtStatus* (*GetOpaqueValue)(const char*, const char*, const OrtValue*, void*, size_t) noexcept;     // 84
    OrtStatus* (*KernelInfoGetAttribute_float)(const OrtKernelInfo*, const char*, float*) noexcept;      // 85
    OrtStatus* (*KernelInfoGetAttribute_int64)(const OrtKernelInfo*, const char*, int64_t*) noexcept;    // 86
    OrtStatus* (*KernelInfoGetAttribute_string)(const OrtKernelInfo*, const char*, char*, size_t*) noexcept; // 87
    OrtStatus* (*KernelContext_GetInputCount)(const OrtKernelContext*, size_t*) noexcept;                // 88
    OrtStatus* (*KernelContext_GetOutputCount)(const OrtKernelContext*, size_t*) noexcept;               // 89
    OrtStatus* (*KernelContext_GetInput)(const OrtKernelContext*, size_t, const OrtValue**) noexcept;    // 90
    OrtStatus* (*KernelContext_GetOutput)(const OrtKernelContext*, size_t, const int64_t*, size_t, OrtValue**) noexcept; // 91
    void (*ReleaseEnv)(OrtEnv*) noexcept;                                                                // 92
    void (*ReleaseStatus)(OrtStatus*) noexcept;                                                          // 93
    void (*ReleaseMemoryInfo)(OrtMemoryInfo*) noexcept;                                                  // 94
    void (*ReleaseSession)(OrtSession*) noexcept;                                                        // 95
    void (*ReleaseValue)(OrtValue*) noexcept;                                                            // 96
    void (*ReleaseRunOptions)(OrtRunOptions*) noexcept;                                                  // 97
    void (*ReleaseTypeInfo)(OrtTypeInfo*) noexcept;                                                      // 98
    void (*ReleaseTensorTypeAndShapeInfo)(OrtTensorTypeAndShapeInfo*) noexcept;                          // 99
    void (*ReleaseSessionOptions)(OrtSessionOptions*) noexcept;                                          // 100
    void (*ReleaseCustomOpDomain)(OrtCustomOpDomain*) noexcept;                                          // 101
    void* reserved_102_to_129[28];                                                                       // 102..129
    OrtStatus* (*AddSessionConfigEntry)(OrtSessionOptions*, const char*, const char*) noexcept;          // 130 (ORT API >= 10)
    void* reserved_131_to_215[85];                                                                       // 131..215
    OrtStatus* (*SessionOptionsAppendExecutionProvider)(                                                 // 216 (ORT API >= 14)
        OrtSessionOptions*, const char*, const char* const*, const char* const*, size_t) noexcept;
};

}  // extern "C"
