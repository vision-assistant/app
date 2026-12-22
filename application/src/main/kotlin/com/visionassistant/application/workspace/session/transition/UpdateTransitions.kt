package com.visionassistant.application.workspace.session.transition

import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus

internal class UpdateTransitions(private val ui: ScreenStore) : ScreenSnapshot by ui {
    fun reader(words: String, viaCoach: Boolean = false, turn: Int? = null) = ui.reader(words, viaCoach, turn)

    fun checking(prior: OtaCheckResult) = ui.set(
        current.copy(
            settings = current.settings.copy(
                otaCheck = OtaCheckResult(
                    status = OtaCheckStatus.CHECKING,
                    activeVersion = prior.activeVersion,
                    catalogSeq = prior.catalogSeq,
                    messageVi = "Đang kiểm tra bản cập nhật mới…",
                ),
            ),
        ),
    )

    fun result(outcome: OtaCheckResult) = ui.set(current.copy(settings = current.settings.copy(otaCheck = outcome)))
}
