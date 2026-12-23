package com.anki.loomi.anniversary

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Favorite
import com.anki.loomi.model.messageKey
import com.anki.loomi.sync.FavoriteChange
import java.time.LocalDate

/** 暂存输入仅随当前弹层存在。关闭、换账号或解绑后不恢复到别的会话。 */
private sealed interface FavoritePage {
    data object Browse : FavoritePage
    data class View(val id: String) : FavoritePage
    data class Edit(val before: Favorite?, val draft: Favorite, val picked: FavoritePhoto? = null) : FavoritePage
    data class Trip(val row: Favorite, val draft: TravelPage.Edit) : FavoritePage
    data class Shop(val row: Favorite, val draft: ProductForm) : FavoritePage
    data class Decide(val row: Favorite, val option: String) : FavoritePage
    data class Remove(val row: Favorite) : FavoritePage
}

/** 检索本人档案，不请求链接、不加载远端图片。 */
@Composable
private fun Browse(s: FavoriteState, go: (FavoritePage) -> Unit): Unit {
    var query by remember { mutableStateOf("") }
    var limit by remember(query) { mutableIntStateOf(12) }
    FluentButton("添加收藏", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("favorite.add"),
        enabled = s.ready && !s.busy) { go(FavoritePage.Edit(null, Favorite(messageKey(), ""))) }
    if (s.rows.isEmpty()) {
        if (s.ready) Muted("还没有收藏。可先记下想去的地方。")
        return
    }
    FluentInput("搜索名称、标签、地点、链接或备注", query, Modifier.testTag("favorite.search")) { query = it }
    val matches = remember(s.rows, query) {
        s.rows.filter { row -> listOf(row.title, row.tags, row.place, row.url, row.note).any { it.contains(query.trim(), true) } }
    }
    if (matches.isEmpty()) Muted("没有匹配的收藏")
    matches.take(limit).forEach { row ->
        FluentListRow(row.title, subtitle = row.tags.takeIf { it.isNotBlank() }, showChevron = true,
            tag = "favorite.view.${row.id}", enabled = !s.busy) { go(FavoritePage.View(row.id)) }
    }
    if (matches.size > limit) FluentButton("更多", ButtonStyle.Ghost, Modifier.testTag("favorite.more")) { limit += 12 }
}

/** 系统单选，不持有原图 URI 权限。去重后由本人选择已有收藏或继续修改。 */
@Composable
private fun FavoriteEditor(page: FavoritePage.Edit, s: FavoriteState, go: (FavoritePage) -> Unit,
    send: (FavoriteIntent) -> Unit): Unit {
    val draft = page.draft
    val enabled = s.ready && !s.busy
    fun edit(next: Favorite) { go(page.copy(draft = next)) }
    var uri by remember { mutableStateOf<Uri?>(null) }
    var unavailable by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri = it }
    // 选择系统图片会触发一次暂停，等配对和档案重新可用才消费返回值。
    LaunchedEffect(uri, enabled) {
        val selected = uri ?: return@LaunchedEffect
        if (enabled) {
            uri = null
            send(FavoriteIntent.Pick(selected))
        }
    }
    val image = s.photo
    LaunchedEffect(image) {
        // 只与当前草稿比较，移除或换图后仍允许重新选中原图。
        if (image != null && image.id != draft.photo) {
            go(page.copy(draft = draft.copy(photo = image.id), picked = image))
        }
    }
    LifeEditorInput(enabled, "名称 · 必填，最多 80 字", draft.title, Modifier.testTag("favorite.title")) { edit(draft.copy(title = it)) }
    LifeEditorInput(enabled, "网页链接 · 仅记录，不访问", draft.url, Modifier.testTag("favorite.url")) { edit(draft.copy(url = it)) }
    LifeEditorInput(enabled, "地点 · 手动输入", draft.place, Modifier.testTag("favorite.place")) { edit(draft.copy(place = it)) }
    LifeEditorInput(enabled, "标签 · 可用空格分隔", draft.tags, Modifier.testTag("favorite.tags")) { edit(draft.copy(tags = it)) }
    LifeEditorInput(enabled, "私人备注", draft.note, Modifier.testTag("favorite.note"), lines = 3) { edit(draft.copy(note = it)) }
    val shown = page.picked ?: image
    if (shown != null && draft.photo == shown.id) {
        LoomiImage(shown.bytes, "本人所选图片", Modifier.height(160.dp).fillMaxWidth().testTag("favorite.picture"))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FluentButton(if (draft.photo == null) "选图片" else "更换图片", ButtonStyle.Ghost, Modifier.testTag("favorite.pick"), enabled = enabled) {
            try { picker.launch("image/*") } catch (_: ActivityNotFoundException) { unavailable = true }
        }
        if (draft.photo != null) FluentButton("移除图片", ButtonStyle.Ghost, Modifier.testTag("favorite.clear"), enabled = enabled) {
            send(FavoriteIntent.ClearPhoto)
            go(page.copy(draft = draft.copy(photo = null), picked = null))
        }
    }
    Muted(if (unavailable) "没有可用的图片选择器，可继续填写文字" else "只保留本机缩略图，不上传原图")
    val next = remember(draft) { draft.copy(title = draft.title.trim(), url = draft.url.trim(), place = draft.place.trim(),
        tags = draft.tags.trim(), note = draft.note.trim()) }
    val match = remember(next, s.rows) { s.rows.find { it.id != next.id && it.sameSource(next) } }
    if (match != null) {
        Text("已收藏「${match.title}」。使用已有收藏不会覆盖原备注。")
        FluentListRow("查看并使用已有收藏", tag = "favorite.duplicate", showChevron = true, enabled = enabled) { go(FavoritePage.View(match.id)) }
    } else {
        if (!next.valid()) Muted("请填写名称。链接限 HTTP 或 HTTPS，地点最多 100 字，标签 160 字，备注 2000 字。")
        FluentButton("保存到本机", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("favorite.save"),
            enabled = enabled && next.valid()) {
            send(FavoriteIntent.Apply(FavoriteChange.Save(page.before, next, page.picked?.encoded)))
        }
    }
}

/** 组合本人选择的名称和地点，行程时间及类型仍可在原编辑器中修改。 */
private fun Favorite.tripTitle(): String = when {
    place.isBlank() || place == title -> title
    else -> "$title · $place".take(100).dropLastWhile { it.isHighSurrogate() }.trim()
}

/** 只展示当前会话中仍有效的目标，不持久化另一份目标摘要。 */
@Composable
private fun FavoriteDetail(row: Favorite, s: FavoriteState, send: (FavoriteIntent) -> Unit): Unit {
    val enabled = s.ready && !s.busy
    Heading(row.title)
    if (row.place.isNotBlank()) Text("地点 · ${row.place}")
    if (row.url.isNotBlank()) Text(row.url)
    if (row.tags.isNotBlank()) Muted(row.tags)
    if (row.note.isNotBlank()) Text("私人备注 · ${row.note}")
    val image = s.photo
    // 反向打开时先等待列表刷新。失败后只接受本人重试，避免 busy 改变触发循环。
    LaunchedEffect(row, enabled, image?.id, s.failedPhotoFor) {
        if (row.photo != null && row.photo != image?.id && enabled && s.failedPhotoFor != row.id) {
            send(FavoriteIntent.Read(row))
        }
    }
    if (image != null && row.photo == image.id) {
        LoomiImage(image.bytes, "本人收藏的图片", Modifier.height(200.dp).fillMaxWidth().testTag("favorite.picture"))
    }
    Muted("转入前可修改。图片、链接、标签和备注仅保留在收藏中。")
    if (row.trip != null || row.product != null) Muted("解绑保留目标。商品发布后本机草稿关联自动解除。")
}

/** 复用行程、商品编辑器，确认后仅将所见内容写入本机。已有目标可直接关联。 */
@Composable
internal fun FavoritePanel(s: FavoriteState, source: String?, travel: TravelState, tasks: TodoState, day: LocalDate, close: () -> Unit,
    openTrip: () -> Unit, openShop: () -> Unit, send: (FavoriteIntent) -> Unit): Unit {
    val member = LocalMember.current
    val decide = LocalFavoriteDecision.current
    val initial = remember { s.saved }
    var page by remember(s.saved) {
        val id = if (s.saved == initial) source else s.selected
        mutableStateOf<FavoritePage>(id?.let { FavoritePage.View(it) } ?: FavoritePage.Browse)
    }
    val enabled = s.ready && !s.busy && member.writable
    fun applyChange(change: FavoriteChange) { send(FavoriteIntent.Apply(change)) }
    fun go(target: FavoritePage) {
        if (target == FavoritePage.Browse || (target is FavoritePage.View && page is FavoritePage.Edit)) {
            send(FavoriteIntent.ClearPhoto)
        }
        page = target
    }
    fun back(row: Favorite) { go(FavoritePage.View(row.id)) }
    val show = page
    val visible = (show as? FavoritePage.View)?.id
    val current = s.rows.find { it.id == visible }
    val problem = s.problem.takeIf { it.isNotBlank() && (s.failedPhotoFor == null || s.failedPhotoFor == visible) }
    val back: (() -> Unit)? = when (show) {
        FavoritePage.Browse -> null
        is FavoritePage.View -> ({ go(FavoritePage.Browse) })
        is FavoritePage.Edit -> ({
            send(FavoriteIntent.ClearPhoto)
            page = show.before?.let { FavoritePage.View(it.id) } ?: FavoritePage.Browse
        })
        is FavoritePage.Trip -> ({ back(show.row) })
        is FavoritePage.Shop -> ({ back(show.row) })
        is FavoritePage.Decide -> ({ back(show.row) })
        is FavoritePage.Remove -> ({ back(show.row) })
    }
    val title = when (show) {
        FavoritePage.Browse -> "生活收藏"
        is FavoritePage.View -> "收藏详情"
        is FavoritePage.Edit -> if (show.before == null) "添加收藏" else "编辑收藏"
        is FavoritePage.Trip -> "转入行程"
        is FavoritePage.Shop -> "转入购物"
        is FavoritePage.Decide -> "一起决定"
        is FavoritePage.Remove -> "删除收藏"
    }
    FluentSheet(title, close, Modifier.imePadding().testTag("life.collection"),
        sheetGesturesEnabled = !s.writing, onBack = back, backTag = when (show) {
            is FavoritePage.View -> "favorite.back"
            is FavoritePage.Shop -> "shop.cancel"
            else -> "favorite.cancel"
        }, backEnabled = if (show is FavoritePage.Shop) {
            enabled && tasks.ready && !tasks.busy && show.row in s.rows
        } else !s.busy, headerActions = {
            if (member.writable) {
                val menu = buildList {
                    if (problem != null) {
                        val missing = s.rows.find { it.id == s.failedPhotoFor && it.photo != null && it.photo != s.photo?.id }
                        if (missing != null && s.ready) {
                            add(FluentMenuItem("重新读取图片", "favorite.retry", enabled = !s.busy) { send(FavoriteIntent.Read(missing)) })
                        } else {
                            add(FluentMenuItem("重新读取", "favorite.retry", enabled = !s.busy) { applyChange(FavoriteChange.Load) })
                        }
                    }
                    if (current != null) {
                        val stop = travel.rows.find { it.id == current.trip }
                        val item = tasks.rows.find { it.revision == 0L && it.id == current.product }
                        if (current.trip == null) {
                            add(FluentMenuItem("转入行程", "favorite.trip", enabled = enabled && travel.ready && !travel.busy) {
                                go(FavoritePage.Trip(current, TravelPage.Edit(null, travelPreview(current.tripTitle(), day))))
                            })
                        } else {
                            if (stop != null) add(FluentMenuItem("查看行程 · ${stop.title}", "favorite.open.trip",
                                enabled = enabled, onClick = openTrip))
                            add(FluentMenuItem("解除行程关联", "favorite.detach.trip", enabled = enabled) {
                                applyChange(FavoriteChange.Detach(current, true))
                            })
                        }
                        if (current.product == null) {
                            add(FluentMenuItem("转入购物", "favorite.shop", enabled = enabled && tasks.ready && !tasks.busy) {
                                go(FavoritePage.Shop(current, ProductForm(title = current.title)))
                            })
                        } else {
                            if (item != null) add(FluentMenuItem("查看购物 · ${item.task.title}", "favorite.open.shop",
                                enabled = enabled, onClick = openShop))
                            add(FluentMenuItem("解除购物关联", "favorite.detach.shop", enabled = enabled) {
                                applyChange(FavoriteChange.Detach(current, false))
                            })
                        }
                        add(FluentMenuItem("一起决定", "favorite.decision", enabled = enabled && decide != null) {
                            go(FavoritePage.Decide(current, current.option))
                        })
                        add(FluentMenuItem("编辑", "favorite.edit", enabled = enabled) { go(FavoritePage.Edit(current, current)) })
                        add(FluentMenuItem("删除", "favorite.delete", enabled = enabled, destructive = true) {
                            go(FavoritePage.Remove(current))
                        })
                    }
                }
                if (menu.isNotEmpty()) FluentMoreMenu(menu, tag = "favorite.menu")
            }
        }) {
        Muted("仅本机 · 仅本人可见 · 解除配对后清除")
        if (!member.writable) {
            Muted("当前配对暂不可用")
            return@FluentSheet
        }
        if (problem != null) Text(problem)
        if (s.busy) Muted("正在处理…")
        when (show) {
            FavoritePage.Browse -> Browse(s, ::go)
            is FavoritePage.View -> {
                if (current != null) FavoriteDetail(current, s, send)
                else if (s.ready) Muted("原收藏已删除，返回后可查看其他收藏。")
            }
            is FavoritePage.Edit -> FavoriteEditor(show, s, ::go, send)
            is FavoritePage.Trip -> {
                val draft = show.draft.draft
                val options = remember(travel.rows, draft.title, show.row) {
                    travel.rows.filter { it.title.equals(draft.title.trim(), true) || it.title == show.row.title ||
                        it.title == show.row.place || it.title == show.row.tripTitle() }
                }
                val valid = enabled && travel.ready && !travel.busy && show.row in s.rows
                Heading("行程预览 · 仅本机")
                options.forEach { stop ->
                    Text("${stop.title} · ${stop.kind.label} · ${stop.localStart} 至 ${stop.localEnd} · ${stop.zone}")
                    FluentListRow("关联这段已有行程", tag = "favorite.link.${stop.id}", enabled = valid) {
                        applyChange(FavoriteChange.Trip(show.row, stop, true))
                    }
                }
                val duplicate = remember(options, draft) { options.any { it.title.equals(draft.title.trim(), true) &&
                    it.start == draft.stop()?.start } }
                if (duplicate) Muted("已有同名同时的行程，可直接关联或调整时间。")
                TravelEditor(show.draft, valid, { go(show.copy(draft = it)) }, allowSave = !duplicate) {
                    if (it is TravelIntent.Save) it.draft.stop()?.let { stop ->
                        applyChange(FavoriteChange.Trip(show.row, stop, false))
                    }
                }
            }
            is FavoritePage.Shop -> {
                Heading("购物预览 · 本人本机草稿")
                val options = remember(tasks.rows, show.draft.title) {
                    tasks.rows.filter { it.task.shopping != null && !it.task.done &&
                        it.task.title.equals(show.draft.title.trim(), true) }
                }
                val valid = enabled && tasks.ready && !tasks.busy && show.row in s.rows
                options.forEach { item ->
                    Text("${item.task.title} · ${item.task.shopping?.summary()}")
                    if (item.revision == 0L) FluentListRow("关联已有商品", tag = "favorite.link.${item.id}", enabled = valid) {
                        applyChange(FavoriteChange.Shop(show.row, item.task, item.id))
                    } else Muted("双方清单已有同名商品。收藏仅关联本机草稿。")
                }
                val sameList = options.filter { it.task.shopping?.list == show.draft.list.trim() }
                val duplicate = sameList.any { it.revision == 0L }
                val shared = sameList.any { it.revision > 0L }
                if (duplicate) Muted("同一清单已有同名商品，请核对后关联或修改。")
                ProductEditor(show.draft, valid, { go(show.copy(draft = it)) },
                    allowSave = !duplicate, saveLabel = if (shared && !duplicate) "仍另存本机草稿" else "保存到本机") {
                    applyChange(FavoriteChange.Shop(show.row, it))
                }
            }
            is FavoritePage.Decide -> {
                Heading("分享预览 · 一起决定")
                Muted("只把下方文字带到邀请编辑页。发送邀请后，问题和选项双方可见。")
                FluentInput("候选 · 最多 24 字", show.option, Modifier.testTag("favorite.option")) {
                    if (it.length <= 24) go(show.copy(option = it))
                }
                FluentButton("继续编辑邀请", ButtonStyle.Primary, Modifier.testTag("favorite.confirm"),
                    enabled = enabled && show.option.isNotBlank() && show.row in s.rows && decide != null) {
                    close()
                    decide?.invoke(show.option.trim())
                }
            }
            is FavoritePage.Remove -> {
                Text("删除「${show.row.title}」及本机图片和关联？已转入的内容会保留。")
                FluentButton("确认删除", ButtonStyle.Danger, Modifier.testTag("favorite.confirm"), enabled = enabled) { applyChange(FavoriteChange.Delete(show.row)) }
            }
        }
    }
}

/** 反向入口只存在于本机目标，另一方同步后的同名条目无法看到收藏标题。 */
@Composable
internal fun FavoriteSources(s: FavoriteState, id: String, trip: Boolean, open: (String) -> Unit): Unit {
    if (!LocalMember.current.writable || !s.ready) return
    val matches = remember(s.rows, id, trip) {
        s.rows.filter { (if (trip) it.trip else it.product) == id }
    }
    matches.forEach { row ->
        FluentListRow(row.title, subtitle = "查看本机收藏", showChevron = true, tag = "favorite.source.${row.id}") { open(row.id) }
    }
}

@Preview
@Composable
private fun FavoritePreview(): Unit {
    FluentGlassTheme {
        Column { Browse(FavoriteState(rows = listOf(Favorite("demo", "湖边咖啡馆", tags = "周末")), ready = true)) {} }
    }
}
