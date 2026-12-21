package com.anki.loomi.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role

/** 仅向此刻和聊天页提供可见心情摘要、头像操作及编辑入口。 */
@Immutable
class MomentActions(val summary: String, val pat: () -> Unit, val edit: () -> Unit)

/** 宿主在配对失效和共享屏幕时撤销入口。 */
val LocalMoment: ProvidableCompositionLocal<MomentActions?> = compositionLocalOf { null }

/** 有效配对才提供读屏操作，原有头像和状态描述保持不变。 */
fun Modifier.patAvatar(actions: MomentActions?, tag: String): Modifier =
    if (actions == null) this else testTag(tag).clickable(
        role = Role.Button, onClickLabel = "摸摸头", onClick = actions.pat,
    )
