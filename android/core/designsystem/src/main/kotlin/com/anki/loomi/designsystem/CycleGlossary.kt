package com.anki.loomi.designsystem

import androidx.compose.foundation.clickable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.sp

/** 解释只用日常表达，避免用户需要在解释中继续查词。 */
private val explanations = mapOf(
    "下次月经预测" to "根据最近 3 至 6 次相邻来潮的间隔，用最短和最长的间隔估算下次可能开始的日期。它不是已经发生的记录。",
    "平均月经周期" to "取最近最多 6 次相邻来例假首日之间的天数，求平均。漏记会影响结果。",
    "平均经期" to "取最近最多 6 次已经结束的记录，按每次实际持续的天数求平均，开始和结束那天都算。",
    "生活影响" to "本人记录的感受对睡眠、工作、学习或日常活动造成的影响。",
    "心情" to "本人记录的当日情绪感受。",
    "月经周期" to "从一次来月经的第一天，数到下一次来月经的前一天。例如 1 日来，下次 29 日来，两次相隔 28 天。",
    "经期" to "一次来月经从开始到结束的这几天。第一天和最后一天都算，只沾到一点血可以单独记在当天。",
    "经量" to "这一天来月经的出血量，按你平时的情况比较。选项只用来回顾感受，不用精确测量。",
    "点滴出血" to "内裤或纸上只有少量血迹。勾选只会记在当天，不会把这天算作一次新的开始。",
    "预计开始" to "根据最近 3 至 6 次来月经的间隔，用最短和最长的间隔分别推算下次可能开始的日子。实际日期可能提前或推迟。",
    "排卵期" to "卵巢放出卵子的时间因人而异。这里从下次最早和最晚可能来月经的日子，分别往前数 16 天和 10 天，得到一段可能的日期。它不能确认哪天排卵，也不代表会连续多天排卵。",
    "排卵" to "卵巢释放卵子。只靠来例假的日期无法判断是否已经发生。",
    "易孕期" to "较容易怀孕的几天。把可能排卵的日期向前扩 5 天、向后扩 1 天，覆盖不同排卵日的可能情况。范围内每天的概率不同，其他日子也可能怀孕。",
    "疼痛" to "按当天最痛的时候选。0 表示完全不痛，10 表示你能想象到最痛的程度。没有填写就表示没记录。",
    "症状" to "你当天感觉到的身体变化。可以同时选几项，其他感受可以写在备注里。",
    "避孕" to "采取措施降低怀孕的可能。只靠日期推算不可靠，请向医生咨询适合你的方法。",
    "安全期" to "有人把推算中不太容易怀孕的日子叫作安全期，但这些日子仍可能怀孕。",
    "月经" to "子宫内壁的一部分定期脱落，随血液经阴道排出，俗称来例假。",
)

/** 长词在前，避免将「月经周期」拆成两个链接。 */
private val termPattern = Regex(explanations.keys.joinToString("|"))
private val LocalExplain = staticCompositionLocalOf<(String) -> Unit> { error("需要在术语解释容器内打开词条") }

/** 日历和正在编辑的表单共用一个浮层。查看解释不会替换表单或丢失草稿。 */
@Composable
fun CycleGlossary(content: @Composable () -> Unit): Unit {
    var term by remember { mutableStateOf<String?>(null) }
    val explain: (String) -> Unit = remember { { term = it } }
    CompositionLocalProvider(LocalExplain provides explain, content = content)
    term?.let { word ->
        FluentSheet("读懂记录", { term = null }, Modifier.testTag("cycle.glossary")) {
            Text(word, textDecoration = TextDecoration.Underline)
            Text(explanations.getValue(word))
            Muted("推算只供参考，不能据此判断哪天不会怀孕。")
        }
    }
}

/** 仅处理应用内说明文字，不把用户填写的备注或姓名变成链接。 */
@Composable
fun CycleText(text: String, modifier: Modifier = Modifier): Unit {
    val explain = LocalExplain.current
    val p = LocalFluentPalette.current
    if (text in explanations) {
        Text(text, modifier.clickable { explain(text) }, color = p.primary, fontSize = 13.sp, lineHeight = 21.sp,
            textDecoration = TextDecoration.Underline)
        return
    }
    val richText = remember(text, explain, p.primary) {
        val style = TextLinkStyles(SpanStyle(color = p.primary, textDecoration = TextDecoration.Underline))
        buildAnnotatedString {
            var start = 0
            termPattern.findAll(text).forEach { match ->
                append(text.substring(start, match.range.first))
                val word = match.value
                withLink(LinkAnnotation.Clickable(word, style) { explain(word) }) { append(word) }
                start = match.range.last + 1
            }
            append(text.substring(start))
        }
    }
    Text(richText, modifier, color = p.textSecondary, fontSize = 13.sp, lineHeight = 21.sp)
}
