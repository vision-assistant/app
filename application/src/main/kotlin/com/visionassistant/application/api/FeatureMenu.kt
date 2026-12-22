package com.visionassistant.application.api

import com.visionassistant.domain.task.FeatureMode

/** Visual order, the spoken menu and the first-use walkthrough share these six entries.
 * Lesson ids are independent of routes in the model catalog and of the translated labels.
 */
object FeatureMenu {
    class Item internal constructor(
        val mode: FeatureMode,
        internal val lessonId: String,
        val verb: String,
        val subject: String,
    ) {
        val title = "$verb $subject"
    }

    val items = listOf(
        Item(FeatureMode.SCENE, "scene", "Mô tả", "cảnh"),
        Item(FeatureMode.VQA, "vqa", "Hỏi về", "ảnh"),
        Item(FeatureMode.OCR, "ocr", "Đọc", "văn bản"),
        Item(FeatureMode.CURRENCY, "currency", "Đếm", "tiền"),
        Item(FeatureMode.OBJECT_FINDER, "finder", "Tìm", "vật thể"),
        Item(FeatureMode.TRAFFIC_SIGN, "sign", "Đọc", "biển báo"),
    )
    private val byMode = items.associateBy(Item::mode)

    internal operator fun get(mode: FeatureMode): Item = byMode.getValue(mode)
}
