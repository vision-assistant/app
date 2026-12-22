package com.visionassistant.infrastructure.android.inference

/** Shared library names resolved by the Android runtime adapters. */
internal object NativeLibraries {
    const val ONNX_RUNTIME = "libonnxruntime.so"
    const val ESPEAK_NG = "libespeak-ng.so"
    const val QNN_SYSTEM = "libQnnSystem.so"
    const val QNN_HTP = "libQnnHtp.so"
    const val QNN_GPU = "libQnnGpu.so"
    const val QNN_CPU = "libQnnCpu.so"
    const val QNN_MODEL_DLC = "libQnnModelDlc.so"
    const val CDSPRPC = "libcdsprpc.so"
    const val OPENCL = "libOpenCL.so"
    const val MTMD = "libmtmd.so"
    const val GENIEX_PLUGIN_QAIRT = "libgeniex_plugin_qairt.so"
    const val QNN_HTP_SKEL_SUFFIX = "Skel.so"

    fun qnnHtpStub(arch: String): String = "libQnnHtp${arch}Stub.so"
}
