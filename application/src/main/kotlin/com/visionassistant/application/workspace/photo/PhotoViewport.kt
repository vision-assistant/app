package com.visionassistant.application.workspace.photo

import kotlin.math.min

/** Coordinates refer to a stationary viewport. x/y shift the fitted image relative to its centre. */
data class PhotoPose(val scale: Float = 1f, val x: Float = 0f, val y: Float = 0f) {
    companion object {
        const val MAX_ZOOM = 5f
        const val ZOOM_STEP = .5f
        const val PAN_STEP = .28f
    }
}

class PhotoViewport(width: Int, height: Int, imageWidth: Int, imageHeight: Int) {
    val viewportWidth = width.coerceAtLeast(1).toFloat()
    val viewportHeight = height.coerceAtLeast(1).toFloat()
    private val fit = min(viewportWidth / imageWidth.coerceAtLeast(1), viewportHeight / imageHeight.coerceAtLeast(1))
    private val photoWidth = imageWidth.coerceAtLeast(1) * fit
    private val photoHeight = imageHeight.coerceAtLeast(1) * fit

    fun clamp(pose: PhotoPose): PhotoPose {
        val clampedScale = pose.scale.takeIf { it.isFinite() }?.coerceIn(1f, PhotoPose.MAX_ZOOM) ?: 1f
        if (clampedScale <= 1f) return PhotoPose()
        val limitX = ((photoWidth * clampedScale - viewportWidth) * .5f).coerceAtLeast(0f)
        val limitY = ((photoHeight * clampedScale - viewportHeight) * .5f).coerceAtLeast(0f)
        return PhotoPose(clampedScale, pose.x.takeIf { it.isFinite() }?.coerceIn(-limitX, limitX) ?: 0f,
            pose.y.takeIf { it.isFinite() }?.coerceIn(-limitY, limitY) ?: 0f)
    }

    /** Keep the pixel under the fingers fixed on zoom. The same clamp runs on button zoom and pan. */
    fun move(
        pose: PhotoPose,
        targetScale: Float = pose.scale,
        panX: Float = 0f,
        panY: Float = 0f,
        pivotX: Float = viewportWidth / 2f,
        pivotY: Float = viewportHeight / 2f,
    ): PhotoPose {
        val old = clamp(pose)
        val clampedScale = targetScale.takeIf { it.isFinite() }?.coerceIn(1f, PhotoPose.MAX_ZOOM) ?: old.scale
        val ratio = clampedScale / old.scale
        val anchorOffsetX = pivotX - viewportWidth / 2f
        val anchorOffsetY = pivotY - viewportHeight / 2f
        return clamp(
            PhotoPose(
                clampedScale,
                anchorOffsetX + (old.x - anchorOffsetX) * ratio + panX,
                anchorOffsetY + (old.y - anchorOffsetY) * ratio + panY,
            ),
        )
    }
}
