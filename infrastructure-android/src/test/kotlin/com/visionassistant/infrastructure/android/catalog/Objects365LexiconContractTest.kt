package com.visionassistant.infrastructure.android.catalog

import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.TargetParseResult
import com.visionassistant.domain.finder.TargetQueryParser
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.text.VietnameseText
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths
import java.io.File
import java.text.Normalizer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Objects365LexiconContractTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun resolveAsset(fileName: String): File = listOf(
        File("src/main/assets/$fileName"),
        File("infrastructure-android/src/main/assets/$fileName"),
    ).first { it.isFile }

    private fun loadEntries(fileName: String): List<CocoEntry> {
        val raw = resolveAsset(fileName).readText(Charsets.UTF_8)
        return json.decodeFromString(ListSerializer(CocoEntryDto.serializer()), raw).map { it.toDomain() }
    }

    @Test
    fun objects365AssetHasAll365ClassesWithZeroAccentedOrUnaccentedParserCollisions() {
        val cocoEntries = loadEntries(AssetPaths.COCO_LEXICON_VI)
        assertEquals(80, cocoEntries.size)

        val entries = loadEntries(AssetPaths.OBJECTS365_LEXICON_VI)
        assertEquals(365, entries.size)
        assertEquals((0 until 365).toList(), entries.map { it.classId })
        assertEquals("Person", entries.first().enLabel)
        assertEquals("Table Tennis", entries.last().enLabel)

        val seenPrimary = mutableMapOf<String, Int>()
        val accentedOwners = mutableMapOf<String, MutableSet<Int>>()
        val plainOwners = mutableMapOf<String, MutableSet<Int>>()
        val shortOwners = mutableMapOf<String, MutableSet<Int>>()

        for (entry in entries) {
            assertTrue("blank primaryVi at ${entry.classId}", entry.primaryVi.isNotBlank())
            assertTrue("empty synonymsVi at ${entry.classId}", entry.synonymsVi.isNotEmpty())
            assertEquals("primaryVi must lead synonymsVi at ${entry.classId}", entry.primaryVi, entry.synonymsVi.first())

            val prevPrimary = seenPrimary.put(entry.primaryVi, entry.classId)
            assertEquals("duplicate primaryVi ${entry.primaryVi}", null, prevPrimary)

            for (syn in entry.synonymsVi) {
                val nfc = Normalizer.normalize(syn, Normalizer.Form.NFC).trim()
                assertEquals("non-NFC synonym at ${entry.classId}: $syn", nfc, syn)
                val lowered = nfc.lowercase()
                accentedOwners.getOrPut(lowered) { mutableSetOf() }.add(entry.classId)
                val stripped = VietnameseText.stripDiacriticsVi(lowered)
                if (lowered.length >= 3) {
                    plainOwners.getOrPut(stripped) { mutableSetOf() }.add(entry.classId)
                } else if (stripped != lowered) {
                    shortOwners.getOrPut(stripped) { mutableSetOf() }.add(entry.classId)
                }
            }
        }

        val accentedCollisions = accentedOwners.filterValues { it.size > 1 }
        val plainCollisions = plainOwners.filterValues { it.size > 1 }
        val shortCollisions = shortOwners.filterValues { it.size > 1 }
        assertTrue("Accented synonym collisions: $accentedCollisions", accentedCollisions.isEmpty())
        assertTrue("Unaccented stripped collisions (len>=3): $plainCollisions", plainCollisions.isEmpty())
        assertTrue("Unaccented stripped collisions (len<3): $shortCollisions", shortCollisions.isEmpty())

        val parser = TargetQueryParser(entries)
        for (entry in entries) {
            for (syn in entry.synonymsVi) {
                for (query in listOf(syn, "tìm $syn")) {
                    val result = parser.parse(query)
                    assertTrue("Expected ExactSupported for '$query', got $result", result is TargetParseResult.ExactSupported)
                    assertEquals(entry.classId, (result as TargetParseResult.ExactSupported).match.classId)
                }
                if (syn.length >= 3) {
                    val unaccentedQuery = "tim ${VietnameseText.stripDiacriticsVi(syn)}"
                    val unaccentedResult = parser.parse(unaccentedQuery)
                    val matchedId = when (unaccentedResult) {
                        is TargetParseResult.ExactSupported -> unaccentedResult.match.classId
                        is TargetParseResult.ShortNameRequiresConfirm -> unaccentedResult.match.classId
                        else -> -1
                    }
                    assertEquals(
                        "Unaccented query '$unaccentedQuery' resolved to $unaccentedResult instead of ${entry.classId}",
                        entry.classId,
                        matchedId,
                    )
                }
            }
        }

        // Compound longest-match and everyday life synonyms resolve to the expected classes.
        val compoundChecks = listOf(
            "tìm mắt kính" to 7,
            "tìm chìa khóa" to 251,
            "tìm cái bóp" to 238,
            "tìm dép lê" to 45,
            "tìm quạt máy" to 110,
            "tìm tai nghe" to 207,
            "tìm tai nghe chụp tai" to 125,
            "tìm đèn bàn" to 6,
            "tìm gối" to 28,
            "tìm khăn" to 69,
            "tìm máy bay trực thăng" to 263,
            "tìm ghế dài" to 24,
            "tim qua dua" to 298,
            "tìm quả thơm" to 246,
            "tìm cần cẩu" to 131,
            "tìm cần câu cá" to 253,
        )
        for ((query, expectedId) in compoundChecks) {
            val parsed = parser.parse(query)
            assertTrue("Compound query '$query' -> $parsed", parsed is TargetParseResult.ExactSupported)
            assertEquals("Compound query '$query'", expectedId, (parsed as TargetParseResult.ExactSupported).match.classId)
        }
    }

    @Test
    fun all365PrimaryAndSynonymLabelsArePureVietnameseWithZeroEnglishLeakageForTts() {
        val entries = loadEntries(AssetPaths.OBJECTS365_LEXICON_VI)
        val pureViLetters = Regex(
            """^[a-záàảãạăắằẳẵặâấầẩẫậđéèẻẽẹêếềểễệíìỉĩịóòỏõọôốồổỗộơớờởỡợúùủũụưứừửữựýỳỷỹỵ ]+$""",
        )
        val bannedEnglishTokens = setOf(
            "camera", "laptop", "wifi", "wi-fi", "talkback", "android", "pdf", "bluetooth",
            "pizza", "sandwich", "donut", "sofa", "tennis", "golf", "hamburger", "microwave",
            "helicopter", "toaster", "blender", "router", "modem", "hoverboard", "skateboard",
            "highlighter", "steak", "sushi", "baozi", "kiwi", "toilet", "remote", "tablet",
        )

        for (entry in entries) {
            for (phrase in entry.synonymsVi) {
                val low = phrase.lowercase()
                assertTrue("Foreign characters/symbols at ${entry.classId}: '$phrase'", pureViLetters.matches(low))
                assertFalse("Foreign letters f/j/w/z at ${entry.classId}: '$phrase'", low.any { it in charArrayOf('f', 'j', 'w', 'z') })
                val words = low.split(' ').filter { it.isNotEmpty() }
                assertTrue(
                    "Untranslated English token in ${entry.classId}: '$phrase'",
                    words.none { it in bannedEnglishTokens },
                )
            }

            val clauses = VietnameseNormalizer.splitIntoClauses(entry.primaryVi)
            assertEquals("Expected single spoken clause for '${entry.primaryVi}'", 1, clauses.size)
            val sentenceClauses = VietnameseNormalizer.splitIntoClauses("Phía trước có ${entry.primaryVi}.")
            assertTrue("Sentence normalizes cleanly for ${entry.primaryVi}", sentenceClauses.isNotEmpty())
            val joined = sentenceClauses.joinToString(" ").lowercase()
            assertTrue(
                "Normalizer unexpectedly altered pure Vietnamese label '${entry.primaryVi}' -> '$joined'",
                joined.contains(entry.primaryVi.lowercase()),
            )
        }
    }

    @Test
    fun modelCatalogObjectDetectorDescriptorWires365ClassesWithCalibratedThresholds() {
        val catalogText = resolveAsset(AssetPaths.MODEL_CATALOG).readText(Charsets.UTF_8)
        val catalog = json.decodeFromString(ModelCatalogDto.serializer(), catalogText).toDomain()
        val detectorDesc = catalog.descriptors.getValue(com.visionassistant.domain.task.ModelRole.OBJECT_DETECTOR)
        val entries = loadEntries(AssetPaths.OBJECTS365_LEXICON_VI)

        assertEquals(365, detectorDesc.perClassThresholds.size)
        assertEquals(entries.size, detectorDesc.perClassThresholds.size)
        assertTrue(detectorDesc.minConfidenceScore in 0.10f..0.40f)
        assertTrue(detectorDesc.perClassThresholds.all { it.isFinite() && it in 0.10f..0.60f })

        val parser = TargetQueryParser(entries)
        assertTrue(parser.parse("tìm chìa khóa") is TargetParseResult.ExactSupported)
        assertTrue(parser.parse("tìm nồi cơm điện") is TargetParseResult.ExactSupported)
        assertTrue(parser.parse("tìm vợt bóng bàn") is TargetParseResult.ExactSupported)
    }
}
