package com.visionassistant.presentation.workspace.preview

/**
 * Bounds in dp after system insets, header, dock and IME. A guide is never a second layout row.
 * The same camera viewport is retained across guide, output, dictation and captured photo states.
 */
data class ViewfinderPlan(
    val panelHeight: Float,
    val chatHeight: Float,
    val glassInset: Float,
    val glassWidth: Float,
    val compact: Boolean,
) {
    companion object {
        // Two 48 dp targets and 12 dp clearance remain beside the minimum readable column.
        private const val MIN_CONTENT_DP = 300f
        private const val PHOTO_COLUMN_DP = 108f
        private const val MIN_WIDTH_DP = MIN_CONTENT_DP + PHOTO_COLUMN_DP
        private const val COMPACT_VIEWPORT_HEIGHT_DP = 315
        private const val SIDE_SHARE = .54f
        private const val NORMAL_GUIDE_SHARE = .42f
        private const val COMPACT_GUIDE_SHARE = .45f
        private const val LARGE_GUIDE_SHARE = .59f

        /** Two complete draft lines, or a 48 dp action. Include field padding,
         * compact card padding, the status gap and both outside insets. */
        internal fun editorHeight(lineHeight: Float) = maxOf(48f, lineHeight * 2) + 6f + 12f + 5f + 2 * 10f

        fun useSidePanel(width: Float, height: Float) = width >= MIN_WIDTH_DP && width > height * 1.25f
        fun measure(width: Float, height: Float, largeText: Boolean, keyboard: Boolean): ViewfinderPlan {
            require(width >= 0 && height >= 0)
            val landscape = useSidePanel(width, height)
            val compact = height < 500 || width < 300 || keyboard
            val inset = kotlin.math.floor(minOf(if (compact) 10f else 14f, width * .05f, height * .055f))
            val usable = (height - 2 * inset).coerceAtLeast(0f)
            val panel = when {
                landscape || height < COMPACT_VIEWPORT_HEIGHT_DP || keyboard -> usable
                largeText -> height * LARGE_GUIDE_SHARE
                // Keep the top 55% free even including the bottom inset.
                compact -> height * COMPACT_GUIDE_SHARE - inset
                else -> height * NORMAL_GUIDE_SHARE
            }
            val chat = when {
                landscape -> usable
                largeText -> (height * .56f).coerceIn(284f, 413f)
                else -> (height * .45f).coerceIn(230f, 258f)
            }
            // The result and history use the left column. Insets are outside that fraction.
            val column = if (landscape) {
                (maxOf(width * SIDE_SHARE, MIN_CONTENT_DP) - inset) / (width - 2 * inset)
            } else 1f
            return ViewfinderPlan(
                panel.coerceIn(0f, usable), chat.coerceIn(0f, usable), inset,
                column, compact,
            )
        }
    }
}
