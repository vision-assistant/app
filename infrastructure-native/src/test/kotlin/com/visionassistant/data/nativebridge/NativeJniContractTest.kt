package com.visionassistant.data.nativebridge

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeJniContractTest {
    @Test fun bridgeExposesSeparateAbortAndImageEntryPoints() {
        // Verify split VLM vs Speech abort, enhancement, and OCR Text-ROI JNI entry points
        val bridgeMethods = NativeJniBridge::class.java.declaredMethods.map { it.name }.toSet()
        assertTrue("nativeRequestVlmAbort" in bridgeMethods)
        assertTrue("nativeClearVlmAbort" in bridgeMethods)
        assertTrue("nativeRequestSpeechAbort" in bridgeMethods)
        assertTrue("nativeClearSpeechAbort" in bridgeMethods)
        assertTrue("nativeEnhanceRgbForTask" in bridgeMethods)
        assertFalse("nativeCropTextRoiAndResizeTo512" in bridgeMethods)
        assertTrue("nativeConvertYuv420AndEvaluateIqaWithPolicy" in bridgeMethods)
        assertFalse("nativeConvertYuv420AndEvaluateIqa" in bridgeMethods)
        assertTrue("nativePrepareVlmRgb512" in bridgeMethods)
        assertTrue("nativeDetectSignsWithGate" in bridgeMethods)
        assertFalse("nativeConfigureOrtCacheDir" in bridgeMethods)
        assertTrue("nativeUnloadPrefix" in bridgeMethods)
        assertFalse("nativeRequestAbort" in bridgeMethods)
        assertFalse("nativeClearAbort" in bridgeMethods)
    }

    @Test fun allPinnedNamesAndDescriptorsSurviveTheModuleBoundary() {
        val expected = requireNotNull(javaClass.getResourceAsStream("/jni.abi")).bufferedReader()
            .use { it.readLines().filter(String::isNotBlank) }
        val methods = NativeJniBridge::class.java.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        assertEquals(25, methods.size)
        val callback = NativeJniBridge.TokenStreamCallback::class.java.declaredMethods.single()
        assertEquals(expected.sorted(), (methods + callback).map { signature(it) }.sorted())
    }

    private fun signature(method: Method): String = method.name + " " +
        method.parameterTypes.joinToString(separator = "", prefix = "(", postfix = ")") { it.descriptorString() } +
        method.returnType.descriptorString()
}
