package com.visionassistant

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PackageAccessTest {
    @Test
    fun minimalPermissionsIdentityVersioningAndOfflineAssets() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        assertEquals("com.visionassistant", context.packageName)

        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS or PackageManager.GET_CONFIGURATIONS,
        )
        assertEquals("1.0.0", info.versionName)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
        assertEquals(1L, versionCode)

        val permissions = info.requestedPermissions.orEmpty().toList()
        assertTrue(android.Manifest.permission.CAMERA in permissions)
        assertTrue(android.Manifest.permission.RECORD_AUDIO in permissions)
        assertFalse(android.Manifest.permission.POST_NOTIFICATIONS in permissions)
        assertFalse(permissions.any { "STORAGE" in it || "MEDIA_IMAGES" in it })

        // #R6: usesCleartextTraffic = false and camera.any not required=true
        val appFlags = info.applicationInfo?.flags ?: 0
        assertEquals(0, appFlags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC)
        val reqFeatures = info.reqFeatures.orEmpty().toList()
        val camAny = reqFeatures.firstOrNull { it.name == PackageManager.FEATURE_CAMERA_ANY }
        assertTrue("Expected FEATURE_CAMERA_ANY in manifest", camAny != null)
        assertEquals(0, camAny!!.flags and android.content.pm.FeatureInfo.FLAG_REQUIRED)

        assertTrue(context.assets.open("coco80_lexicon_vi.json").bufferedReader().use { "điện thoại" in it.readText() })
    }
}
