package com.visionassistant.presentation.workspace.conversation

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.presentation.R
import com.visionassistant.presentation.accessibility.readerPlayback
import com.visionassistant.presentation.design.Glyph
import com.visionassistant.presentation.design.Label
import com.visionassistant.presentation.design.Mark
import com.visionassistant.presentation.design.Square
import com.visionassistant.presentation.design.StatusText
import com.visionassistant.presentation.design.ink
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.design.palette
import com.visionassistant.presentation.design.panel
import com.visionassistant.presentation.design.textLineHeight
import com.visionassistant.presentation.guidance.hintAnchor

/** Each question and its answer keep separate scroll targets. A pending answer occupies the same slot. */
@Composable
internal fun Transcript(
    state: AssistantState, session: Workspace, send: (Action) -> Unit,
    modifier: Modifier, pendingStatus: String?, compact: Boolean,
) {
    val pending = session.conversation.pending
    val last = session.conversation.transcript.lastOrNull()
    val retry = session.conversation.failedQuestion != null && pending == null && !session.busy && !state.recording
    val rows = session.conversation.transcript.size * 2 + when {
        pendingStatus != null || retry -> 2
        pending != null -> 1
        else -> 0
    }
    val offset = if (session.conversation.reducedContext) 1 else 0
    val newest = rows - 1 + offset
    val scroll = rememberLazyListState(initialFirstVisibleItemIndex = newest.coerceAtLeast(0))
    KeepLatestInView(scroll, newest, last?.turnIndex, pending != null, retry, state.currentGuide?.tip?.target)
    // A pending answer and a short first reply occupy the same two-line slot.
    val replyRoom = if (rows == 2) with(androidx.compose.ui.platform.LocalDensity.current) {
        maxOf(48.dp, textLineHeight(17).toDp() * 2)
    } else 48.dp
    val alignment = if (rows <= 2) Alignment.Top else Alignment.Bottom
    LazyColumn(modifier.fillMaxWidth().padding(top = 5.dp).testTag("transcript"), state = scroll,
        verticalArrangement = Arrangement.spacedBy(9.dp, alignment), contentPadding = PaddingValues(vertical = 8.dp)) {
        if (session.conversation.reducedContext) item(key = "short-context") {
            StatusText("Khi trả lời, ứng dụng có thể bỏ qua các câu hỏi cũ.", Tone.WARNING, live = false, compact = true)
        }
        items(session.conversation.transcript.size * 2, key = { index ->
            val turn = session.conversation.transcript[index / 2]
            turn.turnIndex.toLong() * 2 + index % 2
        }) { index ->
            val turn = session.conversation.transcript[index / 2]
            if (index % 2 == 0) {
                Question(turn.userQuestion)
            } else {
                Box(Modifier.heightIn(min = replyRoom)) { AssistantReply(turn, turn == last, state, session, send) }
            }
        }
        if (pending != null) item(key = "question-pending") { Question(pending.question) }
        if (pendingStatus != null) item(key = "answer-pending") {
            Box(Modifier.fillMaxWidth().heightIn(min = replyRoom), contentAlignment = Alignment.CenterStart) {
                StatusText(pendingStatus, session.noticeTone, live = true, compact = compact, working = true)
            }
        }
        if (retry) {
            item(key = "send-failed") {
                StatusText("Câu trước chưa gửi được.", Tone.ERROR, live = true, compact = true)
            }
            item(key = "retry") { RetryBubble(session, send) }
        }
    }
}

@Composable
private fun KeepLatestInView(
    scroll: LazyListState, newest: Int, turn: Int?, pending: Boolean, retry: Boolean, target: FirstUse.Target?,
) {
    // A retained sliding window can replace a turn without changing the list length.
    LaunchedEffect(newest, turn, pending, retry) {
        if (newest >= 0) scroll.scrollToItem(newest)
    }
    LaunchedEffect(target) {
        if ((target == FirstUse.Target.PANEL || target == FirstUse.Target.TURN) && newest >= 0 && !retry)
            scroll.scrollToItem(newest)
    }
    // Observe size changes without recomposing the conversation on every scrolled pixel.
    // Keep a reader at the turn they chose. Re-pin only if they were following the last reply.
    val latest by rememberUpdatedState(newest)
    LaunchedEffect(scroll) {
        var previousHeight = 0
        var follow = true
        snapshotFlow {
            val layout = scroll.layoutInfo
            val atEnd = !scroll.canScrollForward ||
                (scroll.firstVisibleItemIndex == layout.totalItemsCount - 1 && scroll.firstVisibleItemScrollOffset == 0)
            Triple(layout.viewportSize.height, atEnd, scroll.isScrollInProgress)
        }.collect { (height, atEnd, moving) ->
            if (height > 0) {
                val keepEnd = !moving && follow && previousHeight > 0 && height != previousHeight
                previousHeight = height
                follow = !moving && (atEnd || keepEnd)
                if (keepEnd && latest >= 0 && !atEnd) scroll.scrollToItem(latest)
            }
        }
    }
}

@Composable
private fun AssistantReply(
    turn: ConversationTurn, latest: Boolean, state: AssistantState, session: Workspace, send: (Action) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        if (!largeText) Mark(24.dp, Modifier.padding(top = 6.dp, end = 6.dp))
        Label(turn.assistantAnswer, Modifier.weight(1f).semantics {
            if (latest && state.playback.resultLive && !state.recording && session.conversation.pending == null) {
                liveRegion = LiveRegionMode.Polite
            }
        }, size = 17, color = if (turn.turnIndex in session.conversation.warningTurns)
            palette.ink(Tone.WARNING) else palette.text)
        if (!state.recording && session.conversation.pending == null && !session.busy) Square(
            if (state.playback.playingTurn == turn.turnIndex) "Dừng đọc câu thứ ${turn.turnIndex}"
            else "Nghe câu trả lời thứ ${turn.turnIndex}",
            if (state.playback.playingTurn == turn.turnIndex) R.drawable.ic_stop else R.drawable.ic_audio,
            { send(Action.ReadAnswer(turn.turnIndex)) }, Modifier.padding(start = 5.dp)
                .readerPlayback(state.playback.readerCue?.takeIf { it.turn == turn.turnIndex })
                .hintAnchor(if (latest) FirstUse.Target.TURN else null),
            side = 48.dp, fill = palette.tint, color = palette.accent,
            holdLabel = "Nghe cả câu hỏi và câu trả lời",
            hapticOnHold = state.settings.preferences.hapticFeedback && !state.settings.access.touchExploration,
            hold = { send(Action.ReadAnswer(turn.turnIndex, includeQuestion = true)) })
        else Spacer(Modifier.size(width = 53.dp, height = 48.dp))

    }
}

@Composable
internal fun RetryBubble(session: Workspace, send: (Action) -> Unit) {
    val colors = palette
    val failed = session.conversation.failedQuestion ?: return
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .hintAnchor(FirstUse.Target.RETRY, corner = 14.dp)
        .panel(14.dp, colors.danger.copy(alpha = if (colors.dark) .14f else .09f))
        .semantics { contentDescription = "Gửi lại câu hỏi. $failed" }
        .clickable(role = Role.Button) { send(Action.RetryFailedQuestion) }
        .padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(R.drawable.ic_retry, tint = colors.danger)
        Spacer(Modifier.width(8.dp))
        Label(if (largeText) "Gửi lại" else "Gửi lại câu trước", Modifier.clearAndSetSemantics { }, 16, FontWeight.Bold, colors.danger)
    }
}

@Composable
private fun Question(value: String) {
    val colors = palette
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopEnd) {
        Label(value, Modifier.widthIn(max = 310.dp)
            .semantics { stateDescription = "Câu hỏi của bạn" }
            .clip(RoundedCornerShape(15.dp, 15.dp, 5.dp, 15.dp)).background(colors.tint)
            .padding(horizontal = 11.dp, vertical = 6.dp), size = 17, weight = FontWeight.SemiBold)
    }
}
