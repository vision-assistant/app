package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.currency.BanknoteFusionPolicy
import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.domain.task.result.TallyOutcome
import com.visionassistant.infrastructure.android.catalog.ModelCatalogDto
import com.visionassistant.infrastructure.android.catalog.ModelDescriptorDto
import com.visionassistant.infrastructure.android.lexicalBanknote
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** The labels are pinned independently of the application mapping by the original checkpoint and the three R2 jobs. */
class MoneyContractTest {
    private val original = listOf(100000L, 10000L, 1000L, 200000L, 20000L, 2000L, 500000L, 50000L, 5000L)
    private companion object {
        val codec = Json { ignoreUnknownKeys = true }
    }
    private val lexical = lexicalBanknote()
    private val deployed = codec.decodeFromString(
        ModelCatalogDto.serializer(), File("src/main/assets/model_catalog.json").readText()
    ).toDomain().descriptors.getValue(ModelRole.BANKNOTE_FUSION)

    private fun packet(head: BanknoteHead, det: Int, cls: Int): FloatArray {
        val raw = FloatArray(head.outputs+7)
        raw[2]=.4f
        raw[3]=.5f
        raw[4]=det.toFloat()
        raw[5]=.97f
        raw[6+cls]=1f
        raw[raw.lastIndex]=-3.8f
        return raw
    }

    @Test fun eachClassPreservesItsDenominationForEachContract() {
        for (desc in listOf(lexical, deployed)) {
            val head = requireNotNull(desc.banknoteHead)
            val rule = BanknoteNmsTally.forModel(desc)
            val order = if (desc == lexical) original else original.sorted()
            assertEquals(order,head.labels)
            for ((i,denom) in order.withIndex()) {
                val raw = packet(head, original.indexOf(denom), i)
                val decoded = VisionPackets.notes(head,raw)
                val note = decoded.single()
                assertEquals(head.hasRejection,note.nonVndProb != null)
                assertEquals(denom,note.detectorDenomVnd)
                assertEquals(1f,note.classifierProbsByDenom.getValue(denom),0f)
                val total = rule.evaluate(decoded)
                assertEquals(TallyOutcome.VALID_VND_SUM,total.outcome)
                assertEquals(denom,total.totalConfirmedVnd)
                assertEquals(desc==lexical,total.requiresVndInput)
            }
        }
    }

    @Test fun aForeignOrUnknownRegionIsNeverConvertedIntoMoney() {
        val head = requireNotNull(deployed.banknoteHead)
        val rule = BanknoteNmsTally.forModel(deployed)
        val other = packet(head, 6, 9).apply { this[0]=.5f; this[2]=.99f }
        val known = packet(head, 0, 6)
        val unknown = rule.evaluate(VisionPackets.notes(head,other))
        assertTrue(unknown.hasRejectedNonVnd)
        assertTrue(unknown.confirmedNotes.isEmpty())
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM,unknown.outcome)
        val mixed = rule.evaluate(VisionPackets.notes(head,known+other))
        assertTrue(mixed.hasRejectedNonVnd)
        assertEquals(100_000L,mixed.totalConfirmedVnd)
        assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING,mixed.outcome)
    }

    @Test fun malformedAndMismatchedOutputsCannotBecomeAValidSum() {
        val nine = BanknoteHead.VND_LEXICAL
        val ten = BanknoteHead.VND_ASCENDING_WITH_OTHER
        val raw = packet(nine,0,0)
        for (wrong in listOf(raw.copyOf(15), packet(ten,0,6),raw+raw.copyOf(10),
                raw.copyOf().apply { this[8]=.5f },raw.copyOf().apply { this[lastIndex]=Float.NaN })) {
            assertThrows(InferenceFailure::class.java) { VisionPackets.notes(nine,wrong) }
        }
        assertThrows(InferenceFailure::class.java) { VisionPackets.notes(ten,raw) }
        val mismatch = BanknoteNmsTally.forModel(lexical).evaluate(VisionPackets.notes(nine,packet(nine,0,6)))
        assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM,mismatch.outcome)
        assertEquals(1,mismatch.ambiguousNoteCount)
        assertFalse(mismatch.hasRejectedNonVnd)
        assertTrue(VisionPackets.notes(nine,floatArrayOf()).isEmpty())
    }

    @Test fun replayTheHostPacketsThroughTheShippingPolicy() {
        val rows = File("src/test/resources/hub-money.tsv").readLines().drop(1)
        assertEquals(24,rows.size)
        assertEquals(6,rows.map { it.split('\t')[2] }.distinct().size)
        val out=File("build/reports/replay/heads.tsv")
        requireNotNull(out.parentFile).mkdirs()
        out.bufferedWriter().use { writer ->
            writer.appendLine("scope\tmode\tclasses\trgb_sha\toutcome\tamount\tbag\tambiguous\trejected\tvnd_only\tfixture")
            for (row in rows) {
                val (scope,mode,digest,wire,fixture) = row.split('\t')
                val desc = when (scope) {
                    "stable" -> lexical
                    "candidate" -> deployed
                    else -> error("Unknown packet scope $scope")
                }
                val head = requireNotNull(desc.banknoteHead)
                val raw = if (wire == "[]") floatArrayOf() else wire.replace("[","").replace("]","").split(',').map(String::toFloat).toFloatArray()
                val result=BanknoteNmsTally.forModel(desc).evaluate(VisionPackets.notes(head,raw))
                val bag=result.confirmedNotes.map { it.denominationVnd }.sorted()
                writer.appendLine(listOf(scope,mode,head.outputs,digest,result.outcome,result.totalConfirmedVnd,
                    bag.joinToString(","), result.ambiguousNoteCount,result.hasRejectedNonVnd,result.requiresVndInput,fixture).joinToString("\t"))
                if (fixture != "bg_money") {
                    val possibleNote = fixture=="bg_room" && mode=="rgb" && scope=="stable"
                    assertEquals(if (possibleNote) 1 else 0, result.ambiguousNoteCount)
                    assertEquals(TallyOutcome.UNDETERMINED_NO_ZERO_SUM,result.outcome)
                    assertTrue(result.confirmedNotes.isEmpty())
                    assertFalse(result.hasRejectedNonVnd)
                } else if (scope=="candidate" && mode=="rgb") {
                    assertEquals(TallyOutcome.PARTIAL_SUM_WITH_WARNING,result.outcome)
                    assertEquals(200_000L,result.totalConfirmedVnd)
                    assertEquals(1,result.ambiguousNoteCount)
                } else {
                    assertEquals(TallyOutcome.VALID_VND_SUM,result.outcome)
                    assertEquals(250_000L,result.totalConfirmedVnd)
                    assertEquals(listOf(50_000L,100_000L,100_000L),bag)
                }
            }
        }
    }

    @Test
    fun trace20_v6DefaultsAndCalibrationEnergyThresholdJsonParseCleanly() {
        val defaultPolicy = BanknoteFusionPolicy()
        assertEquals(1.01f, defaultPolicy.nonVndThreshold, 1e-6f)
        assertNull(defaultPolicy.energyThreshold)

        val defaultDescriptor = ModelDescriptor(
            modelId = ModelRole.BANKNOTE_FUSION,
            banknoteHead = BanknoteHead.VND_ASCENDING_WITH_OTHER,
        )
        assertEquals(1.01f, defaultDescriptor.nonVndThreshold, 1e-6f)
        assertNull(defaultDescriptor.energyThreshold)

        val v6 = BanknoteFusionPolicy.V6_CALIBRATED
        assertEquals(1.01f, v6.nonVndThreshold, 1e-6f)
        assertEquals(-2.8f, v6.energyThreshold ?: 0f, 1e-6f)

        // ModelDescriptorDto(energyThreshold = -2.8f) and omitted energyThreshold (null) both parse cleanly from JSON.
        val v6Json = """{"modelId":"vnd-banknote-fusion","minConfidenceScore":0.3,"classAwareNmsIou":0.45,"containmentIouMax":0.58,"fusionAlpha":0.4,"maxDetections":12,"nonVndThreshold":1.01,"uncertainMarginThreshold":0.0,"energyThreshold":-2.8}"""
        val decodedV6 = codec.decodeFromString(ModelDescriptorDto.serializer(), v6Json)
        assertEquals(-2.8f, decodedV6.energyThreshold ?: 0f, 1e-6f)

        val legacyJson = """{"modelId":"vnd-banknote-fusion","minConfidenceScore":0.3,"classAwareNmsIou":0.45,"containmentIouMax":0.58,"fusionAlpha":0.4,"maxDetections":12,"nonVndThreshold":0.45,"uncertainMarginThreshold":0.0}"""
        val decodedLegacy = codec.decodeFromString(ModelDescriptorDto.serializer(), legacyJson)
        assertNull(decodedLegacy.energyThreshold)
    }
}
