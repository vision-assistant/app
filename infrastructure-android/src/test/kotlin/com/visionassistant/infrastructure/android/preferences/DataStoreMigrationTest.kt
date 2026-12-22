package com.visionassistant.infrastructure.android.preferences

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.visionassistant.domain.task.PreferencesSchema
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.infrastructure.android.DataGraph
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DataStoreMigrationTest {
    @Test
    fun r6_dataStoreMigrationPreservesAllElevenKeysAndMapsLegacySystemToAuto() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pbFile = File(context.filesDir, "datastore/${PreferencesSchema.DATASTORE_NAME}.preferences_pb")
        pbFile.parentFile?.mkdirs()
        pbFile.writeBytes(buildLegacyPreferencesProto())

        val store = DataGraph(context).preferencesStore
        val migrated = store.preferencesFlow.first()
        assertEquals(ThemeMode.AUTO, migrated.themeMode)
        assertEquals(4, migrated.fontScaleStep)
        assertTrue(migrated.highContrast)
        assertEquals(1.5f, migrated.speechSpeedScale, 0.01f)
        assertFalse(migrated.autoReadResult)
        assertFalse(migrated.volumeShortcuts)
        assertFalse(migrated.hapticFeedback)
        assertTrue(migrated.hasSeenIntro)
        assertEquals(setOf("SCENE", "OCR"), migrated.guidedModes)
        assertFalse(migrated.showGuides)
        assertFalse(migrated.wifiOnlyModelDownload)
    }

    private fun buildLegacyPreferencesProto(): ByteArray {
        val mapOut = ByteArrayOutputStream()
        fun writeVarint(out: ByteArrayOutputStream, value: Int) {
            var v = value
            while (v and -0x80 != 0) {
                out.write((v and 0x7F) or 0x80)
                v = v ushr 7
            }
            out.write(v and 0x7F)
        }
        fun writeLenDelim(out: ByteArrayOutputStream, tag: Int, bytes: ByteArray) {
            writeVarint(out, tag)
            writeVarint(out, bytes.size)
            out.write(bytes)
        }
        fun writeEntry(key: String, valueBytes: ByteArray) {
            val entry = ByteArrayOutputStream()
            writeLenDelim(entry, 0x0A, key.toByteArray(Charsets.UTF_8))
            writeLenDelim(entry, 0x12, valueBytes)
            writeLenDelim(mapOut, 0x0A, entry.toByteArray())
        }
        fun boolVal(b: Boolean) = ByteArrayOutputStream().apply {
            write(0x08); write(if (b) 1 else 0)
        }.toByteArray()
        fun intVal(i: Int) = ByteArrayOutputStream().apply {
            write(0x18); writeVarint(this, i)
        }.toByteArray()
        fun floatVal(f: Float) = ByteArrayOutputStream().apply {
            write(0x15)
            write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(f).array())
        }.toByteArray()
        fun strVal(s: String) = ByteArrayOutputStream().apply {
            writeLenDelim(this, 0x2A, s.toByteArray(Charsets.UTF_8))
        }.toByteArray()
        fun strSetVal(items: List<String>) = ByteArrayOutputStream().apply {
            val inner = ByteArrayOutputStream()
            items.forEach { writeLenDelim(inner, 0x0A, it.toByteArray(Charsets.UTF_8)) }
            writeLenDelim(this, 0x32, inner.toByteArray())
        }.toByteArray()

        // 7 legacy keys + 4 new keys + legacy "SYSTEM" string
        writeEntry(PreferencesSchema.KEY_THEME_MODE, strVal(PreferencesSchema.LEGACY_THEME_SYSTEM))
        writeEntry(PreferencesSchema.KEY_FONT_SCALE_STEP, intVal(4))
        writeEntry(PreferencesSchema.KEY_HIGH_CONTRAST, boolVal(true))
        writeEntry(PreferencesSchema.KEY_SPEECH_SPEED_SCALE, floatVal(1.5f))
        writeEntry(PreferencesSchema.KEY_AUTO_READ_RESULT, boolVal(false))
        writeEntry(PreferencesSchema.KEY_VOLUME_SHORTCUTS, boolVal(false))
        writeEntry(PreferencesSchema.KEY_HAPTIC_FEEDBACK, boolVal(false))
        writeEntry(PreferencesSchema.KEY_HAS_SEEN_INTRO, boolVal(true))
        writeEntry(PreferencesSchema.KEY_GUIDED_FEATURE_NAMES, strSetVal(listOf("SCENE", "OCR")))
        writeEntry(PreferencesSchema.KEY_SHOW_GUIDES, boolVal(false))
        writeEntry(PreferencesSchema.KEY_WIFI_ONLY_DOWNLOAD, boolVal(false))
        return mapOut.toByteArray()
    }
}
