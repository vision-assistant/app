package com.visionassistant.application.workspace.session.transition

import com.visionassistant.application.api.Action
import com.visionassistant.application.api.FeatureMenu
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.withGuideLayout

internal class GuideTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun restart() = ui.set(
        current.copy(
            page = Page.HOME,
            walk = FirstUse.Walk(enabled = true, replay = true, overview = 0, pass = current.walk.pass).home(),
            message = "",
        ),
    )

    fun startMode(action: Action.OpenModeGuide) = ui.set(current.copy(
        walk = FirstUse.Walk(enabled = true, replay = true, local = true, modeIntro = true,
            chapter = action.mode, pass = current.walk.pass + 1),
    ))

    fun beginPractice() {
        if (current.currentGuide?.tip?.id?.startsWith("access-") == true) {
            finish()
            return
        }
        val ready = current.copy(walk = current.walk.copy(modeIntro = false, index = 0))
        // A camera failure or permission change can invalidate a live step while help is open.
        // Return to the visible recovery controls instead of keeping an invisible replay active.
        if (ready.currentGuide == null) finish() else ui.set(ready)
    }

    fun advanceOverview(next: Int) {
        val walk = current.walk
        ui.set(current.copy(walk = walk.copy(overview = next.takeIf { it <= FeatureMenu.items.size }, pass = walk.pass + 1)))
    }

    fun finish() = ui.set(current.copy(walk = FirstUse.Walk(pass = current.walk.pass + 1),
        message = if (current.walk.local) current.message else ""))

    fun move(next: Int, dismissed: Workspace?) =
        ui.set(current.copy(walk = current.walk.copy(index = next), session = dismissed))

    fun layout(action: Action.GuideLayout) {
        val next = current.withGuideLayout(action)
        if (next != current) ui.set(next)
    }
}
