package com.anki.loomi.auth

import com.anki.loomi.model.RequestFailure
import com.anki.loomi.model.ScreenModel
import com.anki.loomi.model.User
import com.anki.loomi.model.hasGender
import com.anki.loomi.network.Api
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first

/** 仅在线核对仍未设置的账号可进入选择页，已锁定账号由宿主观察会话后放行。 */
sealed interface GenderState {
    data object Checking : GenderState
    data object Failed : GenderState
    data object Saving : GenderState
    data object Complete : GenderState
    /** [selected] 初始为空。[confirming] 表示正在核对不可更改的选择。 */
    data class Choice(val selected: Gender? = null, val confirming: Boolean = false) : GenderState
}

/** 补录页面的操作及会话生命周期。 */
sealed interface GenderIntent {
    data class Open(val sessionId: String) : GenderIntent
    data class Close(val sessionId: String) : GenderIntent
    data class Select(val gender: Gender) : GenderIntent
    data object Review : GenderIntent
    data object Cancel : GenderIntent
    data class Confirm(val gender: Gender) : GenderIntent
    data object Retry : GenderIntent
    data object Logout : GenderIntent
}

/** 补录与注册各自持有状态，切换会话时取消上一账号未完成的操作。 */
class GenderViewModel(private val api: Api) : ScreenModel<GenderState, GenderIntent>(GenderState.Checking) {
    private var sessionId: String? = null
    private var request: Job? = null

    /** 只有用户确认仍在展示的选项时才允许写入。 */
    override fun accept(intent: GenderIntent): Unit {
        val current = state.value
        val choice = current as? GenderState.Choice
        when (intent) {
            is GenderIntent.Open -> {
                request?.cancel()
                sessionId = intent.sessionId
                sync(intent.sessionId)
            }
            is GenderIntent.Close -> if (intent.sessionId == sessionId) {
                sessionId = null
                request?.cancel()
                reduce { GenderState.Checking }
            }
            is GenderIntent.Select -> if (choice != null && !choice.confirming) {
                reduce { GenderState.Choice(intent.gender) }
            }
            GenderIntent.Review -> if (choice?.selected != null) reduce { choice.copy(confirming = true) }
            GenderIntent.Cancel -> if (choice != null) reduce { choice.copy(confirming = false) }
            is GenderIntent.Confirm -> if (choice?.confirming == true && choice.selected == intent.gender) {
                sync(sessionId ?: return, intent.gender)
            }
            GenderIntent.Retry -> if (current == GenderState.Failed) sync(sessionId ?: return)
            GenderIntent.Logout -> if (choice != null || current == GenderState.Failed) {
                val id = sessionId ?: return
                reduce { GenderState.Checking }
                request = perform {
                    var next: GenderState = GenderState.Failed
                    try {
                        if (api.sessions.first()?.sessionId == id) api.logout()
                        next = GenderState.Complete
                    } finally {
                        if (isActive && sessionId == id) reduce { next }
                    }
                }
            }
        }
    }

    /** [id] 绑定发起操作的会话。失败后先重新读取，避免网络中断后重复写入。 */
    private fun sync(id: String, gender: Gender? = null): Unit {
        reduce { if (gender == null) GenderState.Checking else GenderState.Saving }
        request = perform {
            var next: GenderState = GenderState.Failed
            try {
                val user = if (gender == null) api.refreshProfile(id) else save(gender, id)
                ensureActive()
                next = when {
                    user.hasGender -> GenderState.Complete
                    gender == null && user.gender.isEmpty() -> GenderState.Choice()
                    else -> GenderState.Failed
                }
            } finally {
                if (isActive && sessionId == id) reduce { next }
            }
        }
    }

    /** 另一设备已锁定时以服务端最新资料为准，绝不覆盖。 */
    private suspend fun save(gender: Gender, id: String): User = try {
        api.setGender(gender.wire, id)
    } catch (e: RequestFailure) {
        if (e.status != 409) throw e
        api.refreshProfile(id)
    }
}
