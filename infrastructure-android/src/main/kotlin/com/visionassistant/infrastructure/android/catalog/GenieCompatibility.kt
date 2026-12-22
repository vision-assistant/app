package com.visionassistant.infrastructure.android.catalog

import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.inference.NativeLibraries

/** A usable QNN bridge for detectors does not imply a loadable GenieX vision plugin. */
internal object GenieCompatibility {
    // The pinned libgeniex_plugin_qairt.so imports _Unwind_Resume@LIBC_R.
    // Verify this against the APK and the NDK stubs with kiem-tra/thu_thu_vien.py.
    const val MIN_API = 30
    const val PLUGIN = NativeLibraries.GENIEX_PLUGIN_QAIRT
    private const val MIN_TOTAL_RAM_MIB = 6144

    fun probe(api: Int, htp: Boolean, totalRamMb: Int, loads: (String) -> Boolean): Boolean =
        htp && api >= MIN_API && totalRamMb >= MIN_TOTAL_RAM_MIB && loads(PLUGIN)

    fun eligible(profile: DeviceProfile): Boolean =
        profile.recommendedTier == PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN &&
            profile.htpSmokeProbePassed && profile.genieRuntimeReady && profile.totalRamMb >= MIN_TOTAL_RAM_MIB
}
