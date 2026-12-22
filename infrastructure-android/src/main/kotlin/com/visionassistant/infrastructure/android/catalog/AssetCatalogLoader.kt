package com.visionassistant.infrastructure.android.catalog

import android.content.Context
import com.visionassistant.domain.finder.CocoEntry
import com.visionassistant.domain.sign.SignEntry
import com.visionassistant.domain.task.model.PromptCatalog
import com.visionassistant.infrastructure.android.storage.assets.AssetPaths
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal class AssetCatalogLoader(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true }

    private fun loadLexiconAsset(path: String): List<CocoEntry> {
        val raw = context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return json.decodeFromString(ListSerializer(CocoEntryDto.serializer()), raw).map { it.toDomain() }
    }

    fun loadCocoLexicon(): List<CocoEntry> = loadLexiconAsset(AssetPaths.COCO_LEXICON_VI)

    fun loadObjects365Lexicon(): List<CocoEntry> = loadLexiconAsset(AssetPaths.OBJECTS365_LEXICON_VI)

    fun loadObjectLexicon(expectedClasses: Int): List<CocoEntry> =
        if (expectedClasses == 365) loadObjects365Lexicon() else loadCocoLexicon()

    fun loadTrafficSigns(): List<SignEntry> {
        val raw = context.assets.open(AssetPaths.TRAFFIC_SIGNS_VI).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return json.decodeFromString(ListSerializer(SignEntryDto.serializer()), raw).map { it.toDomain() }
    }

    fun loadPromptCatalog(): PromptCatalog {
        val raw = context.assets.open(AssetPaths.PROMPTS_VI).bufferedReader(Charsets.UTF_8).use { it.readText() }
        return json.decodeFromString(PromptCatalogDto.serializer(), raw).toDomain()
    }
}
