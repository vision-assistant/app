package com.visionassistant.presentation.shell

import com.visionassistant.application.api.Tone
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.FinderRequest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.TurnInFlight
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.withGuideLayout
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.vision.CameraLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

class ScreenReaderTraversalTest : ScreenContract() {
    @Test
    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    fun readerReachesTheRealActionAndCanSwitchInputModes() {
        host()
        val failures = mutableListOf<String>()
        fun expect(id: String, model: AssistantState, vararg expected: String) {
            rule.runOnIdle { screen = model }
            rule.waitForIdle()
            val tree = rule.onNodeWithTag("canvas").fetchSemanticsNode()
            val chain = rule.runOnIdle {
                val nodes = mutableMapOf<Int, Pair<String, Int>>()
                var title = -1
                fun visit(node: SemanticsNode) {
                    val c = node.config
                    val info = root.accessibilityNodeProvider?.createAccessibilityNodeInfo(node.id)
                    if (info != null && info.isScreenReaderFocusable && info.isVisibleToUser) {
                        val name = c.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
                            ?: c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text ?: "?"
                        if (title == -1 && SemanticsProperties.Heading in c) title = node.id
                        val next = info.extras.getInt("android.view.accessibility.extra.EXTRA_DATA_TEST_TRAVERSALBEFORE_VAL", -1)
                        nodes[node.id] = name to next
                    }
                    node.children.forEach(::visit)
                }
                visit(tree)
                val found = mutableListOf<String>()
                var cursor = title
                val visited = mutableSetOf<Int>()
                while (visited.add(cursor)) {
                    val (name, next) = nodes[cursor] ?: break
                    found.add(name)
                    cursor = next
                }
                found
            }
            val ok = chain.isNotEmpty() && chain.drop(1).take(expected.size) == expected.toList()
            val summary = listOf(w, h, scale, id, chain.firstOrNull().orEmpty(), expected.last(),
                chain.indexOf(expected.last()), chain.take(6).joinToString(" → ").replace('\n', ' '),
                if (ok) "ok" else "check").joinToString("\t")
            if (!ok) failures += summary
        }
        for ((width, height, font) in listOf(Triple(390,844,1f), Triple(320,568,2f), Triple(320,420,2f), Triple(568,320,1f))) {
            rule.runOnIdle { w=width; h=height; scale=font }
            val finder = Workspace(FeatureMode.OBJECT_FINDER,feed=Feed.READY)
            val question = chat.copy(conversation = chat.conversation.copy(transcript=emptyList()), output="")
            for (s in listOf(finder, question)) {
                val name = if (s.finder) "finder" else "ask"
                val field = if (s.finder) "Tên vật cần tìm" else "Câu hỏi về ảnh"
                val speak = if (s.finder) "Nói tên vật" else "Nói câu hỏi"
                val live = home.copy(page=Page.FEATURE,session=s)
                expect(name,live,speak,field)
                expect(name+"-guided",guided(s),speak,field)
                expect(name+"-keyboard",guided(s,2),field)
                expect(name+"-no-mic",live.copy(
                    settings = live.settings.copy(
                        access=home.settings.access.copy(mic=Access.UNAVAILABLE),
                    ),
                ),field)
                expect(name+"-recording",live.copy(playback = live.playback.copy(voice=Voice.LISTENING)),"Kết thúc thu âm","Hủy thu âm")
            }
            for (mode in FeatureMode.entries.filter { it!=FeatureMode.OBJECT_FINDER }) {
                val s = Workspace(mode,feed=Feed.READY)
                expect(mode.name,home.copy(page=Page.FEATURE,session=s),"Chụp","Nghe lại hướng dẫn")
                expect(mode.name+"-guided",guided(s),"Chụp","Nghe lại hướng dẫn")
            }
            val cameraPage = Workspace(FeatureMode.SCENE, feed = Feed.READY)
            val available = guided(cameraPage, 4).copy(
                light = CameraLight.OFF,
                settings = home.settings.copy(
                    access = home.settings.access.copy(touchExploration = true),
                ),
            )
            expect("lamp-guide", available, "Đèn trợ sáng", "Chụp")
            expect("lamp-on", available.copy(light = CameraLight.ON), "Đèn trợ sáng", "Chụp")
            expect("lamp-normal", available.copy(walk = FirstUse.Walk()), "Chụp", "Nghe lại hướng dẫn")
            for ((operation, description) in listOf(Operation.CAPTURING to "Dừng chụp",
                Operation.INFERRING to "Dừng xử lý", Operation.ASKING to "Dừng trả lời")) {
                val source = if (operation == Operation.ASKING) chat.copy(
                    draft = "Câu sau",
                    conversation = chat.conversation.copy(pending = TurnInFlight("Câu trước", 0L)),
                )
                    else Workspace(FeatureMode.SCENE, feed = Feed.READY)
                expect(operation.name, guided(source.copy(operation = operation, operationId = 17L)), description)
                rule.onNodeWithContentDescription(description).assertHasClickAction().performClick()
                assertEquals(Action.StopOperation(17L), events.last())
            }
            expect("send",guided(chat.copy(draft="Màu gì?")), "Câu hỏi về ảnh","Xóa câu hỏi","Gửi câu hỏi")
            expect("answer",guided(chat), "Nói câu hỏi","Câu hỏi về ảnh","Nghe lại câu trả lời mới nhất")
            expect("target",guided(finder.copy(draft="cốc", search = finder.search.copy(request = FinderRequest.Track(TargetLexiconMatch(0, "cốc", "cup", "cốc"))))), "Tìm cốc","Tên vật cần tìm")
            expect("stop",guided(finder.copy(operation=Operation.FINDING,output="Cốc ở giữa.")), "Dừng tìm","Nghe lại vị trí vật")
        }
        assertTrue(failures.take(6).joinToString("\n"), failures.isEmpty())
    }

    @Test
    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    fun liveGuidesFollowVisibleControlsAndNeverReplaceTheirActions() {
        host()
        val errors = mutableListOf<String>()
        val info = Workspace(FeatureMode.SCENE, feed = Feed.READY, photoId = frame, output = "Một chiếc bàn gỗ cạnh ghế.")
        val asking = chat.copy(conversation = chat.conversation.copy(transcript = emptyList()), output = "")
        val finder = Workspace(FeatureMode.OBJECT_FINDER, feed = Feed.READY, draft = "cốc")
        val samples = listOf(null) + FeatureMode.entries.map { Workspace(it, feed=Feed.READY) } +
            listOf(info, info.copy(mode = FeatureMode.OCR), moneyState(), unknownSign(),
                asking, chat, chat.copy(collapsed = true), chat.copy(draft = "Có gì trên bàn?"), finder,
                finder.copy(search = finder.search.copy(stopTone = Tone.NORMAL)), info.copy(zoomed = true),
                finder.copy(
                    operation = Operation.FINDING,
                    search = finder.search.copy(trackingExpired = true),
                    output = "Chưa có hình ảnh đủ mới.",
                ))
        for ((width, height, font) in listOf(Triple(390,844,1f), Triple(320,568,2f), Triple(360,640,1.3f),
                Triple(568,320,1f), Triple(320,420,1.18f), Triple(320,420,2f), Triple(320,480,1.4f),
                Triple(640,360,1.4f), Triple(390,530,1.4f), Triple(412,915,1.1f), Triple(844,390,1.4f),
                Triple(800,360,1.4f), Triple(360,800,1.1f))) {
            val pages = samples.map { guided(it).copy(light = CameraLight.OFF) } + listOf(Page.SETTINGS, Page.PERMISSIONS).map {
                guided().copy(page = it)
            }
            for (initialPage in pages) {
                val workspace = initialPage.session
                rule.runOnIdle {
                    w = width; h = height; scale = font
                    events.clear()
                    screen = initialPage
                }
                rule.waitForIdle()
                if (workspace?.zoomed == true) awaitPhoto()
                val measured = events.filterIsInstance<Action.GuideLayout>().lastOrNull()
                val base = if (measured == null) initialPage else initialPage.withGuideLayout(measured)
                val initial = requireNotNull(base.currentGuide)
                for (index in 0 until initial.count) {
                    val page = base.copy(walk=base.walk.copy(index=index))
                    val hint = requireNotNull(page.currentGuide)
                    rule.runOnIdle {
                        w = width
                        h = height
                        scale = font
                        screen = page
                    }
                    rule.waitForIdle()
                    val surface = rule.onNodeWithTag("canvas").fetchSemanticsNode().boundsInRoot
                    fun parts(tag: String) = rule.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes()
                    val issues = mutableListOf<String>()
                    val activeTag = when (hint.tip.target) {
                        FirstUse.Target.PANEL -> if (workspace?.chatVisible == true) "conversation" else "result"
                        FirstUse.Target.RESIZE -> "resize-panel"
                        FirstUse.Target.LAMP -> "rear-light"
                        else -> "guideTarget"
                    }
                    val nodes = parts(activeTag)
                    val cards = parts("guideCard")
                    val speakers = parts("guideSpeak")
                    if (nodes.size != 1) issues += "targets-${nodes.size}"
                    if (cards.size != 1) issues += "cards-${cards.size}"
                    if (speakers.size != 1) issues += "speakers-${speakers.size}"
                    if (hint.tip.target == FirstUse.Target.PANEL && parts("guideBody").isEmpty()) issues += "no-copy"
                    if (hint.home && hint.open != null && nodes.size == 1) {
                        rule.onNodeWithTag("guideTarget", useUnmergedTree = true).performScrollTo()
                        rule.waitForIdle()
                    }
                    val a = parts(activeTag).firstOrNull()?.boundsInRoot ?: androidx.compose.ui.geometry.Rect.Zero
                    val note = cards.firstOrNull()?.boundsInRoot ?: androidx.compose.ui.geometry.Rect.Zero
                    val underlying = rule.onAllNodes((hasClickAction() or hasSetTextAction() or
                        SemanticsMatcher.keyIsDefined(SemanticsActions.SetProgress)) and isEnabled() and
                        !hasAnyAncestor(hasTestTag("guideCard")), useUnmergedTree = true).fetchSemanticsNodes()
                        .filter { it.boundsInRoot.width >= 47.98f && it.boundsInRoot.height >= 47.98f }
                    if (parts("rear-light").any { it.boundsInRoot.overlaps(note) }) issues += "light-covered"
                    val masked = underlying.filter { note.contains(it.boundsInRoot.center) }
                    if (masked.isNotEmpty()) issues += "secondary-controls-" + masked.size
                    val buttons = parts("guideSpeak")+parts("guideSkip")+parts("guideNext")+parts("guidePrevious")
                    if (parts("guideNext").isNotEmpty() != hint.canNext) issues += "next"
                    if (parts("guidePrevious").isNotEmpty() != hint.canPrevious) issues += "previous"
                    if (hint.tip.target == FirstUse.Target.TALK || hint.tip.target == FirstUse.Target.SUBMIT) {
                        val field = rule.onAllNodes(hasSetTextAction(), useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()
                        if (field == null || field.boundsInRoot.overlaps(note)) issues += "entry"
                    }
                    if (a.overlaps(note)) issues += "overlap"
                    if (a.width < 47.98f || a.height < 47.98f) issues += "target"
                    if (buttons.any { b ->
                        val box = b.boundsInRoot
                        box.width < 47.98f || box.height < 47.98f || box.top < surface.top - .5f ||
                            box.bottom > surface.bottom + .5f || box.left < surface.left - .5f || box.right > surface.right + .5f
                    }) issues += "clipped"
                    if (speakers.size==1) {
                        val shortcuts=speakers.single().config.getOrNull(SemanticsActions.CustomActions).orEmpty()
                        if (shortcuts.size != 1 + listOf(hint.canPrevious, hint.canNext).count { it }) issues += "shortcuts"
                        if (width==320 && height==420 && shortcuts.isNotEmpty()) {
                            rule.runOnIdle { shortcuts.last().action() }
                            assertEquals(Action.CloseHints(hint.address),events.last())
                            if (hint.canPrevious) {
                                rule.runOnIdle { shortcuts.first().action() }
                                assertEquals(Action.NextHint(hint.address,previous=true),events.last())
                            }
                        }
                    }
                    if (speakers.size==1 && width==390) {
                        val speaker = rule.onNodeWithTag("guideSpeak", useUnmergedTree = true)
                        speaker.assertHasClickAction().performClick()
                        if (events.lastOrNull() != Action.ReplayHint(hint.address)) issues += "replay"
                    }
                    val foldable = parts("guideTuck").singleOrNull()?.boundsInRoot
                    var returnWidth = 0f
                    var returnHeight = 0f
                    if (foldable == null || foldable.height < 47.95f || foldable.width < 47.95f) {
                        issues += "tuck"
                    } else {
                        val before = events.size
                        rule.onNodeWithTag("guideTuck", useUnmergedTree = true).performClick()
                        rule.waitForIdle()
                        val resume = parts("guideResume").singleOrNull()?.boundsInRoot
                        if (parts("guideCard").isNotEmpty()) issues += "stale"
                        if (resume == null) issues += "resumeMissing"
                        else {
                            returnWidth = resume.width
                            returnHeight = resume.height
                            if (resume.height < 47.95f || resume.width < 47.95f ||
                                resume.left < surface.left - 0.5f || resume.right > surface.right + 0.5f ||
                                resume.top < surface.top - 0.5f || resume.bottom > surface.bottom + 0.5f) issues += "resumeClipped"
                            val original = parts(activeTag).firstOrNull()?.boundsInRoot
                            if (original != null && original.overlaps(resume)) issues += "bookmarkOverlap"
                            rule.onNodeWithTag("guideResume", useUnmergedTree = true).performClick()
                            rule.waitForIdle()
                            if (parts("guideCard").isEmpty() || parts("guideResume").isNotEmpty()) issues += "lost"
                            val afterTuck = events.drop(before).filterNot { it is Action.GuideLayout }
                            val stopHints = afterTuck.filterIsInstance<Action.StopHint>()
                            val unexpected = afterTuck.filterNot { it is Action.StopHint && it.address == hint.address }
                            if (stopHints.size > 1 || unexpected.isNotEmpty()) issues += "unexpectedEvent-" + afterTuck.joinToString { it.javaClass.simpleName }
                        }
                    }
                    val summary = listOf(w,h,scale,index+1,workspace?.mode?:hint.open,hint.address.route,hint.tip.id,a.left-surface.left,a.top-surface.top,
                        a.width,a.height,note.left-surface.left,note.top-surface.top,note.width,note.height,buttons.size,foldable?.height?:0f,returnWidth,returnHeight,issues.joinToString(","))
                        .joinToString("\t")
                    if (issues.isNotEmpty()) errors += summary
                    if (width == 390 && hint.tip.id in listOf("settingsGuide", "settingsSpeed", "settingsTheme", "permMic", "draft", "tracking")) {
                        render("live-" + hint.tip.id, page)
                    }
                    if (width in listOf(320,568) && index == 0 &&
                        (workspace == null || workspace == chat || workspace == info || workspace.mode == FeatureMode.SCENE && !workspace.frozen))
                        render("live-$height-${hint.address.route}", page)
                }
            }
        }
        assertTrue(errors.take(6).joinToString("\n"), errors.isEmpty())
    }
}
