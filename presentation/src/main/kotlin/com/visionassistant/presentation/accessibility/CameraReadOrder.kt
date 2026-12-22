package com.visionassistant.presentation.accessibility

import com.visionassistant.application.api.Access
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Workspace

/** Allow the text field to follow the microphone even though the two have different parents. */
internal fun AssistantState.directEntry(session: Workspace): Boolean =
    session.acceptsVoice && !recording && !session.search.finderStopped &&
        (session.chatVisible || settings.access.camera == Access.GRANTED && session.feed == Feed.READY)

/**
 * Group priorities only. No focus request on camera frames, live results or a recomposition.
 * The title is the landmark. Ask for permission only after the reason is available.
 */
internal object CameraReadOrder {
    // During this one instruction the switch follows the title. The shutter keeps its physical position.
    const val GuidedSwitch = -2.5f
    const val Default = -1f
}
