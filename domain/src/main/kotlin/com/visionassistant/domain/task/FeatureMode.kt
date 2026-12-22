package com.visionassistant.domain.task

enum class FeatureMode(
    val routeKey: String,
    val usesQueryInput: Boolean,
    val usesVlmPrimary: Boolean,
    val maxNewTokens: Int,
) {
    SCENE(routeKey = "scene", usesQueryInput = false, usesVlmPrimary = true, maxNewTokens = 160),
    VQA(routeKey = "vqa", usesQueryInput = true, usesVlmPrimary = true, maxNewTokens = 160),
    OCR(routeKey = "ocr", usesQueryInput = false, usesVlmPrimary = true, maxNewTokens = 224),
    TRAFFIC_SIGN(routeKey = "traffic_sign", usesQueryInput = false, usesVlmPrimary = false, maxNewTokens = 64),
    OBJECT_FINDER(routeKey = "object_finder", usesQueryInput = true, usesVlmPrimary = false, maxNewTokens = 0),
    CURRENCY(routeKey = "currency", usesQueryInput = false, usesVlmPrimary = false, maxNewTokens = 64);

    companion object {
        fun fromRouteKey(key: String): FeatureMode =
            entries.firstOrNull { it.routeKey == key } ?: SCENE
    }
}

enum class ModelRole(
    val wireId: String,
    val aliasWireIds: List<String> = emptyList(),
) {
    VISION_LANGUAGE("qwen3vl-4b"),
    TRAFFIC_SIGN("yolo11s-vietnam82"),
    OBJECT_DETECTOR("yoloe-11s"),
    BANKNOTE_FUSION("vnd-banknote-fusion"),
    SPEECH_TO_TEXT("moonshine-tiny-vi"),
    TEXT_TO_SPEECH("piper-vie");

    val allWireIds: List<String> get() = listOf(wireId) + aliasWireIds

    companion object {
        fun fromWireId(id: String): ModelRole? = entries.firstOrNull { it.wireId == id || id in it.aliasWireIds }
    }
}

enum class BundleId(val wireId: String) {
    RUNTIME("va-runtime-arm64"),
    SPECIALISTS("va-core-specialists"),
    VLM("va-vlm-qwen3vl-4b");

    companion object {
        fun fromWireId(id: String): BundleId? = entries.firstOrNull { it.wireId == id }
    }
}
