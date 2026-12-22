package com.visionassistant.application.api

import kotlinx.coroutines.flow.StateFlow

/** Optical control of the live preview only. Coordinates refer to the visible crop, before sensor mapping. */
interface ViewfinderFocus {
    val state: StateFlow<FocusState>
    fun aim(xFraction: Float, yFraction: Float, lock: Boolean): Boolean
    fun resumeAuto()
}

sealed interface FocusState {
    data object Unavailable : FocusState
    data object Auto : FocusState
    data class Point(val x: Float, val y: Float, val phase: Phase) : FocusState
    enum class Phase { SEEKING, FOCUSED, LOCKED, MISSED }
}

/** Keep controls behind the guide, prompts and the frozen photo inactive, even on a late pointer-up. */
val AssistantState.canAimCamera: Boolean
    get() = previewWanted && setup.ready && prompt == null && !recording &&
        (currentGuide?.allows(FirstUse.Target.OPTICS) != false) &&
        session?.let { it.feed == Feed.READY && !it.zoomed && !it.lightBusy && (!it.busy || it.following) } == true
