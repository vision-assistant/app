package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse.ChatLesson
import com.visionassistant.application.api.FirstUse.Route
import com.visionassistant.application.api.FirstUse.Target
import com.visionassistant.application.api.GuidePlan

/** Resolve a child action against the controls that still exist when it returns. */
internal fun AssistantState.continueGuideFrom(old: AssistantState): AssistantState {
    if (!old.walk.enabled || old.walk != walk || !foreground || !old.foreground) return this
    val before = old.session ?: return this
    val after = session ?: return this
    if (walk.chapter != after.mode || before.mode != after.mode || walk.modeIntro) return this
    if (before === after && settings.access == old.settings.access && recording == old.recording) return this

    // Only count an answer actually committed in this tour. Reviewing an existing
    // conversation still starts with the full instructions for its controls.
    if (after.asking && before.conversation.transcript.isNotEmpty()) {
        val lesson = when {
            before.replacement && after.chatVisible && before.photoId !== after.photoId -> ChatLesson.REPLACED
            after.conversation.latestTurn > before.conversation.latestTurn -> ChatLesson.FOLLOWED_UP
            else -> null
        }
        if (lesson != null) return copy(walk = walk.copy(index = 0, chatLesson = lesson))
    }

    // Layout belongs to the underlying result. Never carry an old zoom or a failed
    // bitmap into a new viewer on the same photo.
    if (before.zoomed && !after.zoomed) {
        val restored = copy(walk = walk.copy(layout = walk.layout.copy(viewer = null)))
        val route = GuidePlan.route(restored) ?: return restored.atIndex(0)
        return restored.atIndex(restored.nextControlAfter(route, Target.PHOTO) ?: 0)
    }

    val currentRoute = GuidePlan.route(this)
    if (recording || after.replacement) return this
    // An edited target can switch between detection and a visual scan. Their
    // feedback differs, so a step number from the previous route is meaningless.
    if (currentRoute == Route.FINDDRAFT && walk.index != 0 && before.draft != after.draft &&
        GuidePlan.steps(old, currentRoute) != GuidePlan.steps(this, currentRoute)
    ) return atIndex(0)
    if (currentRoute != null) {
        val resume = when {
            before.collapsed && !after.collapsed && currentRoute == Route.CHAT -> nextControlAfter(currentRoute, Target.FOLD)
            old.recording && !after.hasDraft && after.photoId === before.photoId -> walk.index
            before.replacement && currentRoute == Route.PRESERVED -> 0
            before.replacement && before.photoId === after.photoId -> walk.index
            else -> null
        }
        if (resume != null) return atIndex(resume)
    }
    return if (walk.index != 0 && (GuidePlan.route(old) != currentRoute || before.bindGeneration != after.bindGeneration)) {
        atIndex(0)
    } else this
}

private fun AssistantState.nextControlAfter(route: Route, target: Target): Int? {
    val steps = GuidePlan.steps(this, route)
    val index = steps.indexOfFirst { it.target == target }
    return if (index in 0 until steps.lastIndex) index + 1 else null
}

private fun AssistantState.atIndex(index: Int): AssistantState =
    if (index == walk.index) this else copy(walk = walk.copy(index = index))
