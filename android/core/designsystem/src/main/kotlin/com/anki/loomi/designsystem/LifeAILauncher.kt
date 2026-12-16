package com.anki.loomi.designsystem

import androidx.compose.runtime.compositionLocalOf

/** 跨页面只传用户当前选择的来源和输入，打开面板本身不会生成内容。 */
class LifeAILauncher(private val show: (String, String, List<String>) -> Unit) {
    /** 空 [feature] 打开总入口，非空时预选具体功能。 */
    fun open(feature: String, text: String = "", ids: List<String> = emptyList()): Unit =
        show(feature, text, ids)
}

/** 未配对、冷静期和投屏时不提供助手入口。 */
val LocalLifeAI = compositionLocalOf<LifeAILauncher?> { null }
