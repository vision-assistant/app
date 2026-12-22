package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.result.DenominationCount
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.infrastructure.android.catalog.ModelCatalogDto
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class MoneyReplayTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun descriptor(): ModelDescriptor = json.decodeFromString(
        ModelCatalogDto.serializer(),
        File("src/main/assets/model_catalog.json").readText(Charsets.UTF_8),
    ).toDomain().descriptors.getValue(ModelRole.BANKNOTE_FUSION)

    @Test
    fun disagreementDoesNotProduceAnUnqualifiedTotal() {
        val input = descriptor()
        val policy = BanknoteNmsTally.forModel(input)
        assertTrue(input.requireDenominationAgreement && input.keepOriginalCurrencyRgb)
        val note = NoteCandidate(RectNorm(.0f, .0f, .40f, .48f), 1_000L, .98f, mapOf(1_000L to .97f))
        val other = note.copy(boxNorm = RectNorm(.60f, .05f, .9f, .38f),
            classifierProbsByDenom = mapOf(50_000L to .98f, 1_000L to .01f))
        val unknown = policy.evaluate(listOf(other))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, unknown.outcome)
        val partial = policy.evaluate(listOf(note, other))
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, partial.outcome)
        assertEquals(1, partial.ambiguousNoteCount)
        assertEquals(1_000L, partial.totalConfirmedVnd)
        val tie = other.copy(classifierProbsByDenom = mapOf(1_000L to .5f, 50_000L to .5f))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM, policy.evaluate(listOf(tie)).outcome)
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM,
            policy.evaluate(listOf(note.copy(nonVndProb = .45f))).outcome)
    }

    @Test
    fun partialOcclusionSurvivesDedupAndDoesNotInventAnotherNote() {
        val note = NoteCandidate(RectNorm(0f, 0f, .5f, .4f), 2_000L, .96f, mapOf(2_000L to .98f))
        val other = note.copy(boxNorm = RectNorm(.3f, 0f, .8f, .4f))
        assertTrue(note.boxNorm.iouWith(other.boxNorm) < .28f)
        assertTrue(note.boxNorm.ioMinWith(other.boxNorm) in .32f..0.5f)
        val result = BanknoteNmsTally.forModel(descriptor()).evaluate(listOf(note, other, note))
        assertTrue(result.overlapWarning)
        assertEquals(0, result.ambiguousNoteCount)
        assertEquals(2, result.confirmedNotes.size)
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, result.outcome)
    }

    @Test
    fun hostOnnxPacketsSupportOnlyAPartialSumBeforeColorCorrection() {
        val rows = File("src/test/resources/smoke-cpu.tsv").readLines().drop(1)
        assertEquals(2, rows.size)
        assertEquals(1, rows.map { it.split('\t')[1] }.distinct().size)
        val policy = BanknoteNmsTally.forModel(descriptor())
        for (row in rows) {
            val (mode, _, flat) = row.split('\t')
            val bytes = flat.replace("[", "").replace("]", "").split(',').map(String::toFloat).toFloatArray()
            val notes = VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, bytes)
            assertEquals(3, notes.size)
            val result = policy.evaluate(notes)
            if (mode == "rgb") {
                assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, result.outcome)
                assertEquals(200_000L, result.totalConfirmedVnd)
                assertEquals(1, result.ambiguousNoteCount)
                assertEquals(listOf(DenominationCount(100_000L, 2)), result.denominationCounts)
            } else {
                assertEquals("enhance", mode)
                assertEquals(TallyOutcome.VALID_VND_SUM, result.outcome)
                assertEquals(250_000L, result.totalConfirmedVnd)
            }
        }
    }

    @Test
    fun decodeExactWireFormatAndReplayAvailableResearchArchive() {
        val wire = FloatArray(17).apply {
            this[2] = 1f
            this[3] = 1f
            this[4] = 8f
            this[5] = .8f
            this[8] = 1f
        }
        assertEquals(5_000L, VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, wire).single().detectorDenomVnd)
        val root = System.getenv("VA_REPLAY_DIR")?.let(::File) ?: return
        val actual = descriptor()
        val controls = linkedMapOf(
            "fusion" to actual.copy(requireDenominationAgreement = false),
            "agreement" to actual,
        ).mapValues { BanknoteNmsTally.forModel(it.value) }
        val output = File("build/reports/replay/money.tsv")
        val folder = requireNotNull(output.parentFile)
        check(folder.mkdirs() || folder.isDirectory)
        val expected = linkedMapOf("money-app-tensors.tsv" to 2394, "money-foreign-tensors.tsv" to 1200)
        output.bufferedWriter().use { writer ->
            writer.appendLine("table\tline\tid\tinput\tpolicy\tretained\toutcome\tamount\tbag\tambiguous\trejected\toverlap")
            for ((table, total) in expected) {
                val rows = mutableSetOf<Pair<String, String>>()
                File(root, table).useLines { lines ->
                    lines.forEachIndexed { index, row ->
                        val parts = row.split('\t')
                        if (index == 0 || parts[1] !in setOf("r3-app", "r3-raw")) return@forEachIndexed
                        check(rows.add(parts[0] to parts[1]))
                        val flat = parts[8].replace("[", "").replace("]", "")
                        val raw = if (flat.isEmpty()) floatArrayOf() else flat.split(',').map(String::toFloat).toFloatArray()
                        assertEquals(parts[5].toInt() * 17, raw.size)
                        val data = ByteBuffer.allocate(4 * raw.size).order(ByteOrder.LITTLE_ENDIAN)
                        for (value in raw) data.putFloat(value)
                        assertEquals(parts[6], HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data.array())))
                        // These tensors were already cropped. A higher threshold can drop, never recover, a proposal.
                        val candidates = VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, raw).filter { it.detectorScore >= actual.minConfidenceScore }
                        for ((policy, rule) in controls) {
                            val decision = rule.evaluate(candidates)
                            val bag = decision.confirmedNotes.map { it.denominationVnd }.sorted().joinToString(",")
                            writer.appendLine(listOf(table, index + 1, parts[0], parts[1], policy, candidates.size,
                                decision.outcome, decision.totalConfirmedVnd, bag, decision.ambiguousNoteCount,
                                decision.hasRejectedNonVnd, decision.overlapWarning).joinToString("\t"))
                        }
                    }
                }
                assertEquals(table, total, rows.size)
            }
        }
    }

    @Test
    fun cropSensitivityUsesTheActualAgreementPolicy() {
        val rows = File("src/test/resources/viewport-cpu.tsv").readLines().drop(1)
        val policy = BanknoteNmsTally.forModel(descriptor())
        val destination = File("build/reports/replay/viewports.tsv")
        val parent = requireNotNull(destination.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        val observed = mutableSetOf<Pair<String, String>>()
        destination.bufferedWriter().use { writer ->
            writer.appendLine("source_line\tfixture\tmode\trgb_sha\toutcome\tamount\tbag\tambiguous\trejected\toverlap")
            for (row in rows) {
                val (sourceLine, fixture, mode, digest, flat) = row.split('\t')
                check(observed.add(fixture to mode))
                val bytes = flat.replace("[", "").replace("]", "").split(',').map(String::toFloat).toFloatArray()
                val result = policy.evaluate(VisionPackets.notes(BanknoteHead.VND_ASCENDING_WITH_OTHER, bytes))
                val bag = result.confirmedNotes.map { it.denominationVnd }.sorted().joinToString(",")
                val fields = listOf(sourceLine, fixture, mode, digest, result.outcome, result.totalConfirmedVnd,
                    bag, result.ambiguousNoteCount, result.hasRejectedNonVnd, result.overlapWarning)
                writer.appendLine(fields.joinToString("\t"))
                // Regression pin for this one controlled asset. Never a selection rule for field data.
                if (mode == "rgb" && fixture.endsWith("_+0")) {
                    assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING, result.outcome)
                    assertEquals(200_000L, result.totalConfirmedVnd)
                    assertEquals(1, result.ambiguousNoteCount)
                }
            }
        }
        assertEquals(18, observed.size)
    }
}
