package com.anki.loomi.designsystem

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf

/** Dashboard-owned slots avoid direct dependencies between sibling features. */
class DecisionSlots(
    val home: @Composable () -> Unit,
    val profile: @Composable () -> Unit,
    val launch: @Composable () -> Unit,
    val invitation: @Composable (String) -> Unit,
    val invitations: Set<String>,
    /** 只传需要本人操作的下一步，不向其他页面暴露偏好和邀请内容。 */
    val pendingAction: String? = null,
    val openDecision: (() -> Unit)? = null,
)

val LocalDecisions = compositionLocalOf<DecisionSlots?> { null }

/** 仅传入本人预览的单个候选。邀请编辑器沿用原有发送确认。 */
val LocalFavoriteDecision = compositionLocalOf<((String) -> Unit)?> { null }
