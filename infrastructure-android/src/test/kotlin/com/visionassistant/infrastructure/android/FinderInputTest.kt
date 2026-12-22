package com.visionassistant.infrastructure.android

import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.finder.TargetParseResult
import com.visionassistant.domain.finder.TargetQueryParser
import com.visionassistant.domain.text.VietnameseText
import com.visionassistant.infrastructure.android.catalog.CocoEntryDto
import java.io.File
import java.text.Normalizer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class FinderInputTest {
    private val vocabulary = Json.decodeFromString(
        ListSerializer(CocoEntryDto.serializer()),
        File("src/main/assets/coco80_lexicon_vi.json").readText(),
    ).map { it.toDomain() }
    private val parser = TargetQueryParser(vocabulary)

    @Test fun packagedAliasesAreReproducibleAcrossUserEntryModes() {
        val report = File("build/reports/replay/tu-dien.tsv")
        requireNotNull(report.parentFile).mkdirs()
        val variants = listOf("base", "find", "spoken", "unicode", "unaccented")
        val counts = mutableMapOf<String, Int>()
        report.bufferedWriter(Charsets.UTF_8).use { out ->
            out.appendLine("expected\talias\tvariant\tdraft\tmatched\ttype\tblocked")
            for (entry in vocabulary) {
                val names = (entry.synonymsVi + entry.primaryVi + entry.enLabel).distinct()
                for (name in names) {
                    val texts = listOf(name, "tìm $name", "tìm giúp tôi $name",
                        Normalizer.normalize(name.uppercase(), Normalizer.Form.NFD),
                        VietnameseText.stripDiacriticsVi(name))
                    for ((mode, text) in variants.zip(texts)) {
                        val blocked = parser.requiresOneTarget(text)
                        assertFalse(text, blocked)
                        val (lookup, tag) = when (val value = parser.parse(text)) {
                            is TargetParseResult.ExactSupported -> value.match to "ExactSupported"
                            is TargetParseResult.ShortNameRequiresConfirm -> value.match to "ShortNameRequiresConfirm"
                            else -> error("Unsupported registered form $text")
                        }
                        assertEquals(text, entry.classId, lookup.classId)
                        if (mode != "unaccented") assertEquals(text, "ExactSupported", tag)
                        if (mode == "unaccented") counts[tag] = (counts[tag] ?: 0) + 1
                        out.appendLine(listOf(entry.classId, name, mode, text, lookup.classId, tag, 0).joinToString("\t"))
                    }
                }
            }
        }
        assertEquals("All classes", 80, vocabulary.map { it.classId }.distinct().size)
        assertEquals(246, counts["ExactSupported"])
        assertEquals(4, counts["ShortNameRequiresConfirm"])
    }

    @Test fun ambiguousShortSpellingNeverSelectsAClass() {
        val entries = listOf(CocoEntry(0,"cow","bò", emptyList()), CocoEntry(1,"butter","bơ",emptyList()))
        assertTrue(TargetQueryParser(entries).parse("bo") is TargetParseResult.Unsupported)
        assertEquals(0, (TargetQueryParser(entries).parse("bò") as TargetParseResult.ExactSupported).match.classId)
        assertTrue(parser.parse("bo kho") is TargetParseResult.Unsupported)
    }

    @Test fun moreThanOneTargetAndNegativeCommandsAreNotTrackable() {
        for (query in listOf("cốc hay ghế", "cốc, ghế", "ghế/ly", "cốc ghế", "cốc + ghế",
                "ly và ghế", "coc va ghe", "đừng tìm ghế", "không tìm ghế", "dung tim ghe")) {
            assertTrue(query, parser.requiresOneTarget(query))
        }
    }

    @Test fun nounPhrasesBeatArticlesAndColorsAreNeverSecondTargets() {
        for (query in listOf("tìm một quả bóng", "một quả bóng", "tim qua bong")) {
            assertEquals(query, 32, (parser.parse(query) as TargetParseResult.ExactSupported).match.classId)
        }
        assertEquals(13, (parser.parse("cái ghế dài") as TargetParseResult.ExactSupported).match.classId)
        assertEquals(41, (parser.parse("tim giup toi coc") as TargetParseResult.ExactSupported).match.classId)
        for (q in listOf("cốc màu cam", "cốc trên bàn ăn", "quả bóng màu cam", "tìm cái ly màu cam")) {
            assertFalse(q, parser.requiresOneTarget(q))
            val r = parser.parse(q) as TargetParseResult.ModifiedRequiresConfirm
            assertEquals(q, if (q.startsWith("quả")) 32 else 41, r.match.classId)
        }
    }
}
