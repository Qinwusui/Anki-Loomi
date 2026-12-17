package com.anki.loomi.designsystem

import androidx.compose.runtime.compositionLocalOf

/** 共享当前会话的未读数，手机底栏、平板侧栏和伴侣卡使用同一快照。 */
val LocalChatUnread = compositionLocalOf { 0 }
val LocalChatCovered = compositionLocalOf { false }

/** 通知跳转是一次性请求，已处理后移除，避免返回聊天时重复定位。 */
data class NoticeJump(val seq: Long, val consumed: () -> Unit)
val LocalNoticeJump = compositionLocalOf<NoticeJump?> { null }
