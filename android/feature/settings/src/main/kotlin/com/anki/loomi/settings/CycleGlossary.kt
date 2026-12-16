package com.anki.loomi.settings

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.anki.loomi.designsystem.CycleGlossary as SharedGlossary
import com.anki.loomi.designsystem.CycleText as SharedTermText

/** 日历与聊天使用相同的术语、解释和交互。 */
@Composable
internal fun CycleGlossary(content: @Composable () -> Unit): Unit = SharedGlossary(content)

/** 只为应用提供的说明和标签添加链接，不解析用户输入。 */
@Composable
internal fun CycleText(text: String, modifier: Modifier = Modifier): Unit = SharedTermText(text, modifier)
