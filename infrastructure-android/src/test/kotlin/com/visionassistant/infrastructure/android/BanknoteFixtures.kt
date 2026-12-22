package com.visionassistant.infrastructure.android

import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ModelDescriptor
import com.visionassistant.infrastructure.android.catalog.ModelDescriptorDto
import java.io.File
import kotlinx.serialization.json.Json

/** Descriptor of the original nine-class packets in hub-money.tsv (c4e6e17a). */
internal fun lexicalBanknote(): ModelDescriptor = Json.decodeFromString(
    ModelDescriptorDto.serializer(),
    File("src/test/resources/banknote-lexical.json").readText(),
).toDomain(ModelRole.BANKNOTE_FUSION)
