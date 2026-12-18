package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 单笔支出、明确预览的版本与可见标签。空标签表示撤下，保留版本防止旧预览恢复。 */
@Immutable @Serializable
data class PlaceChange(val couple: String, val transaction: String, val revision: Long, val label: String)

/** 不下发原始定位数据或采样时间。 */
@Immutable @Serializable
data class PlaceBook(val couple: String, val items: List<PlaceChange>)

/** 仅旧服务本机保存。定位来源在本人迁移确认时仍需核实权限。 */
@Immutable @Serializable
data class PlaceDraft(val label: String, val sampled: Boolean = false)
