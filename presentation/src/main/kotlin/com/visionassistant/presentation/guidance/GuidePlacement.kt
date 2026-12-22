package com.visionassistant.presentation.guidance

import androidx.compose.ui.geometry.Rect

/** Coordinates and clearances in dp. The highlighted control stays at its normal hit target. */
internal enum class TipSide { TOP, BOTTOM, LEFT, RIGHT }
internal data class TipPlacement(
    val side: TipSide, val x: Float, val y: Float, val width: Float, val room: Float,
    val anchorX: Float, val anchorY: Float, val horizontal: Boolean, val up: Boolean, val mirror: Boolean,
)

/** Keep the photo, fold, input and reply actions usable throughout a guided tour.
 * All measurements are safe-area dp. In split view the note sits on the image, beside
 * the transcript. In portrait it occupies only the unused strip above the panel. */
internal fun photoGuidePlacement(
    w: Float, box: Rect, headerBottom: Float, dockTop: Float,
    panel: Rect, photo: Rect?, fold: Rect?, lamp: Rect? = null,
): TipPlacement? {
    val split = panel.center.x < w * .45f && panel.right < w * .80f
    val start = maxOf(headerBottom, photo?.bottom ?: 0f, if (split) 0f else fold?.bottom ?: 0f, lamp?.bottom ?: 0f)
    val before = box.bottom <= start + 1f
    val limit = if (split) minOf(dockTop, fold?.top ?: dockTop) else panel.top
    val beside = split && box.right <= panel.right + 1f && box.top < dockTop
    val side = when {
        beside -> TipSide.RIGHT
        before -> TipSide.BOTTOM
        else -> TipSide.TOP
    }
    val top = if (before) maxOf(start + 5f, box.bottom + 15f) else start + 5f
    val end = if (side == TipSide.TOP) minOf(limit - 5f, box.top - 15f, if (split) limit else panel.top - 15f)
        else limit - 5f
    val x = if (split) panel.right + 15f else maxOf(10f, (w - 394f) / 2)
    val width = minOf(394f, if (split) w - x - 4f else w - 2 * x)
    if (width < 244f || end - top < 49f) return null
    val region = Rect(x, top, x + width, end)
    if (region.overlaps(box)) return null
    return TipPlacement(side, x, top, width, end - top, box.center.x - x, box.center.y - top,
        beside, before, beside || box.center.x < x + width / 2f)
}

/** A dimmed header does not outrank the text of the active lesson. On short
 * screens a dedicated strip would fit icons only. Expand into locked space
 * without covering the target, the editor it owns, or the active torch.
 */
internal fun TipPlacement.withReadingRoom(
    height: Float, header: Float, dock: Float, target: Rect, lamp: Rect?,
    scale: Float, photoPanel: Rect?, photo: Rect?, fold: Rect?, keepHeading: Boolean,
    protectDock: Boolean = false,
): TipPlacement {
    val minimum = 48f + 18f + 3f * 15f * 1.38f * scale
    if (room >= minimum) return this
    val edge = 4f
    // Leave photo and fold controls in their own lane on a wide camera.
    if (horizontal && photoPanel != null && side == TipSide.RIGHT && x >= photoPanel.right) {
        val end = minOf(x + width, minOf(photo?.left ?: Float.MAX_VALUE, fold?.left ?: Float.MAX_VALUE) - edge)
        val span = end - x
        val top = header + edge
        val free = dock - top - edge
        if (free > room) {
            if (span >= 244f) return copy(width = span, y = top, room = free)
            // On narrow landscape screens there is only one lane wide enough
            // for the controls. For a panel lesson the opposite image buttons
            // are locked. Never obscure the active target or the editor.
            if (target == photoPanel) return copy(y = top, room = free)
        }
    }
    if (horizontal) return this
    // TalkBack's traversal starts at the title. A card overlapping that node can
    // remove it from the accessibility tree even when it is visually translucent.
    val titleBottom = if (keepHeading) header else 0f
    val lampBottom = lamp?.takeIf { x < it.right && x + width > it.left }?.bottom ?: 0f
    val top = if (side == TipSide.TOP) maxOf(titleBottom, lampBottom) + edge else y
    val bottom = if (side == TipSide.TOP) y + room else (if (protectDock) minOf(height, dock) else height) - edge
    if (bottom - top <= room) return this
    val region = Rect(x, top, x + width, bottom)
    if (region.overlaps(target) || lamp?.overlaps(region) == true) return this
    return copy(y = top, room = bottom - top)
}

/** Dp on the safe application surface. Position is derived from the actual clipped control bounds. */
internal fun placeGuide(
    w: Float, h: Float, box: Rect, headerBottom: Float = 0f, dockTop: Float = h,
    photoBottom: Float = 0f, homeTile: Boolean = false, lamp: Rect? = null,
): TipPlacement {
    // Two 48 dp rows plus a divider fit above an expanded chat even on a short screen.
    val clearance = maxOf(box.top, h - box.bottom)
    val tight = clearance < 140f
    val margin = if (tight || w <= 350f || h < 450f) 10f else 16f
    val gap = if (homeTile || tight || h < 440f) 15f else 20f
    val above = box.top - margin - gap
    val below = h - box.bottom - margin - gap
    val before = box.left - margin - gap
    val after = w - box.right - margin - gap
    // Preserve both 48 dp rows of the guide. Use the greeting space on the home screen
    // if there is also room for its introduction above the highlighted tile.
    // Keep the header and dock reachable even when only the 48 dp controls fit.
    val minBar = 49f
    val header = maxOf(margin, headerBottom + 6f)
    val dock = minOf(h - margin, dockTop - 6f)
    val inGreeting = homeTile && box.top - gap - header >= 152f
    val horizontal = !inGreeting && maxOf(above, below) < 219f && maxOf(before, after) >= 244f
    val side = when {
        inGreeting -> TipSide.TOP
        horizontal && before > after -> TipSide.LEFT
        horizontal -> TipSide.RIGHT
        above > below -> TipSide.TOP
        else -> TipSide.BOTTOM
    }
    var width = minOf(394f, if (horizontal) maxOf(before, after) else w - 2 * margin).coerceAtLeast(0f)
    var left = when (side) {
        TipSide.LEFT -> box.left - gap - width
        TipSide.RIGHT -> box.right + gap
        else -> (box.center.x - width / 2).coerceIn(margin, maxOf(margin, w - width - margin))
    }
    val endAbove = box.top - gap
    val startBelow = box.bottom + gap
    val protectRows = horizontal && dock - header >= minBar
    val y = when {
        side == TipSide.BOTTOM -> startBelow
        protectRows -> header
        horizontal -> margin
        endAbove - maxOf(header, photoBottom + 6f) >= minBar -> maxOf(header, photoBottom + 6f)
        endAbove - header >= minBar -> header
        else -> margin
    }
    val end = when {
        side == TipSide.TOP -> endAbove
        protectRows || (!horizontal && dock - startBelow >= minBar) -> dock
        else -> h - margin
    }
    // Only reserve the top-right corner when the card spans that control horizontally.
    // A short landscape camera can still use the entire left lane.
    val clearTop = lamp?.takeIf { left < it.right + 4f && left + width > it.left - 4f }
        ?.bottom?.plus(6f) ?: y
    val top = if (end - clearTop >= minBar) maxOf(y, clearTop) else y
    if (lamp != null && end - clearTop < minBar && !horizontal && lamp.left - margin >= 244f) {
        val right = lamp.left - 6f
        width = minOf(width, right - margin)
        left = minOf(left, right - width)
    }
    val room = end - top
    val up = if (horizontal) box.center.y < h / 2 else side == TipSide.BOTTOM
    val mirror = if (horizontal) side == TipSide.RIGHT else box.center.x < left + width / 2 - 1f
    return TipPlacement(side, left, top, width, room.coerceAtLeast(0f), box.center.x - left,
        box.center.y - top, horizontal, up, mirror)
}

/**
 * Leave room for a heading, four body lines, the playback controls and the arrow.
 * Keep this budget stable while swiping through the menu to avoid moving its rows.
 * On short displays the copy scrolls, and a layout that cannot fit the controls uses
 * the floating placement instead of reserving inaccessible blank space.
 */
internal fun spokenMenuHeight(width: Float, height: Float, scale: Float): Float {
    val minContent = 204f
    val gap = 21f // 13 dp above the card and 8 dp below it
    val minStrip = 49f + gap
    if (width < 236f || height < minContent + minStrip) return 0f
    val text = (18f + 4 * 16f) * 1.38f * scale
    val padded = gap + 62f + 30f + 4f + text + 8f
    val maxShare = when {
        scale >= 1.6f -> .48f
        scale >= 1.35f -> .40f
        else -> .32f
    }
    return minOf(padded, height * maxShare, height - minContent)
}
