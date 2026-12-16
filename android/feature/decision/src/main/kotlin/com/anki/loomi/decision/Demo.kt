package com.anki.loomi.decision

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.DecisionScore
import kotlin.math.roundToInt

/** Same 60/40 scoring as the server for the offline dinner example. No session or API involved. */
internal fun dinnerResult(first: List<Int>, second: List<Int>): List<DecisionScore> {
    val scale = listOf(0, 55, 80, 100)
    return first.indices.mapNotNull { i ->
        val a = scale[first[i]]
        val b = scale[second[i]]
        if (a == 0 || b == 0) null
        else DecisionScore(i, ((minOf(a,b) * 3 + a + b) / 5.0).roundToInt())
    }.sortedByDescending { it.score }
}

@Composable
private fun DemoScore(name: String, rating: Int, index: Int, change: (Int) -> Unit) {
    val labels = listOf("不接受","可以","喜欢","首选")
    FluentButton(name + " · " + labels[rating], if (rating == 0) ButtonStyle.Danger else ButtonStyle.Tonal,
        Modifier.testTag("decision.demo.$name.$index"), onClick = { change((rating + 1) % 4) })
}

/** Changes are discarded when the sheet closes. */
@Composable
internal fun DinnerDemo() {
    var first by remember { mutableStateOf(listOf(2,3,1,2)) }
    var second by remember { mutableStateOf(listOf(3,1,2,0)) }
    val options = topics.first().options
    val result = remember(first,second) { dinnerResult(first,second) }
    val top = result.firstOrNull()
    Muted("本机模拟 · 点击两人的胶囊切换偏好。不会联网、发消息或保存记录。")
    HeroGlassCard("decision.demo.result") {
        Heading(top?.let { "推荐 " + options[it.index] + " · " + it.score + " 分" } ?: "暂无共同选项")
        Muted("任一人不接受即排除。较低分占 60%，两人均分占 40%。")
    }
    options.forEachIndexed { i, label ->
        GlassCard("", "decision.demo.item.$i") {
            Text(label + "  ·  " + (result.find { it.index == i }?.let { "${it.score} 分" } ?: "已排除"))
            Actions {
                DemoScore("小满", first[i], i) { next -> first = first.mapIndexed { n, old -> if (i == n) next else old } }
                DemoScore("阿屿", second[i], i) { next -> second = second.mapIndexed { n, old -> if (i == n) next else old } }
            }
        }
    }
}

@Preview @Composable
private fun DinnerPreview() {
    FluentGlassTheme { GlassPillButtons { Column { DinnerDemo() } } }
}
