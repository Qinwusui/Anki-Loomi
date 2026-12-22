package com.anki.loomi.designsystem

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 在本地 JVM 验证设计系统控件的交互、语义和兼容入口。 */
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@RunWith(RobolectricTestRunner::class)
// Robolectric 4.14 的 API 35 环境在 Linux ARM64 上仍会尝试加载原生图形运行时。
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h760dp")
class FluentControlsTest {
    @get:Rule val ui = createComposeRule()

    private val buttonRole = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    /** 五种样式共享按钮语义和点击行为，测试索引与自定义名称由调用方提供。 */
    @Test
    fun buttonStylesKeepClickAndAccessibility(): Unit {
        val clicked = mutableListOf<ButtonStyle>()
        ui.setContent {
            FluentGlassTheme {
                Column {
                    ButtonStyle.entries.forEach { style ->
                        FluentButton(
                            style.name,
                            style,
                            modifier = Modifier.testTag("test.button.${style.name}"),
                            icon = Icons.Rounded.Edit,
                        ) { clicked.add(style) }
                    }
                    FluentButton(
                        ButtonStyle.Primary.name,
                        ButtonStyle.Primary,
                        modifier = Modifier.testTag("test.disabled").semantics { contentDescription = "停用操作" },
                        enabled = false,
                    ) {
                        error("停用按钮不应执行回调")
                    }
                    FluentButton(ButtonStyle.Primary.name, ButtonStyle.Primary) {}
                }
            }
        }

        ButtonStyle.entries.forEach { style ->
            val node = ui.onNodeWithTag("test.button.${style.name}")
            node.assertContentDescriptionEquals(style.name).assert(buttonRole).assertHasClickAction()
                .assertHeightIsAtLeast(36.dp)
            node.performTouchInput { click() }
        }
        ui.onNodeWithTag("test.disabled").assertContentDescriptionEquals("停用操作")
            .assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("button.${ButtonStyle.Primary.name}").assertDoesNotExist()
        ui.runOnIdle { assertEquals(ButtonStyle.entries, clicked) }
    }

    /** 激活的图标可点击，停用的图标保留名称和按钮角色。 */
    @Test
    fun iconButtonKeepsTagLabelAndEnabledState(): Unit {
        var clicks = 0
        ui.setContent {
            FluentGlassTheme {
                Column {
                    FluentIconButton(Icons.Rounded.Favorite, "收藏", "test.favorite", active = true) { clicks++ }
                    FluentIconButton(Icons.Rounded.Edit, "编辑", "test.edit", enabled = false) { clicks++ }
                    IconPill(Icons.Rounded.Edit, "改名", "test.pill") { clicks++ }
                }
            }
        }

        ui.onNodeWithTag("test.favorite").assertContentDescriptionEquals("收藏").assert(buttonRole)
            .assertHeightIsEqualTo(40.dp).performClick()
        ui.onNodeWithTag("test.edit").assertContentDescriptionEquals("编辑").assert(buttonRole)
            .assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("test.pill").assertContentDescriptionEquals("改名").assert(buttonRole).performClick()
        ui.runOnIdle { assertEquals(2, clicks) }
    }

    /** 可操作行合并文本语义，同时保留独立的尾部操作和只读行。 */
    @Test
    fun listRowSupportsClickLongClickAndTrailingAction(): Unit {
        val clicked = mutableListOf<String>()
        ui.setContent {
            FluentGlassTheme {
                Column {
                    FluentListRow("收藏", subtitle = "与伴侣共享", trailingText = "12 项", badgeText = "已同步",
                        showChevron = true, tag = "test.row", trailing = {
                            FluentIconButton(Icons.Rounded.Edit, "编辑", "test.row.edit") { clicked.add("编辑") }
                        }, onLongClick = { clicked.add("长按") }, onClick = { clicked.add("打开") })
                    FluentListRow("只读", tag = "test.readOnly")
                    FluentListRow("停用", enabled = false, tag = "test.row.disabled", onClick = { clicked.add("停用") })
                }
            }
        }

        val row = ui.onNodeWithTag("test.row")
        row.assert(buttonRole).assertTextContains("收藏").assertTextContains("与伴侣共享")
            .assertTextContains("12 项").assertTextContains("已同步").assertHeightIsAtLeast(48.dp)
        row.performClick().performTouchInput { longClick() }
        ui.onNodeWithTag("test.row.edit").assert(buttonRole).performClick()
        ui.onNodeWithTag("test.readOnly").assert(hasClickAction().not()).assertHeightIsAtLeast(48.dp)
        ui.onNodeWithTag("test.row.disabled").assertIsNotEnabled().performTouchInput { click() }
        ui.runOnIdle { assertEquals(listOf("打开", "长按", "编辑"), clicked) }
    }

    /** 菜单按项目索引公开操作，停用项不会关闭菜单，选择后菜单收起。 */
    @Test
    fun moreMenuExposesTaggedItemsAndClosesAfterSelection(): Unit {
        val clicked = mutableListOf<String>()
        ui.setContent {
            FluentGlassTheme {
                Column {
                    FluentMoreMenu(listOf(
                        FluentMenuItem("编辑", "test.menu.edit", enabled = false) { clicked.add("编辑") },
                        FluentMenuItem("删除", "test.menu.delete", destructive = true, showDividerAbove = true) {
                            clicked.add("删除")
                        },
                    ))
                    FluentMoreMenu(emptyList(), tag = "test.menu.empty")
                }
            }
        }

        ui.onNodeWithTag("test.menu.delete").assertDoesNotExist()
        ui.onNodeWithTag("test.menu.empty").assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("menu.more").assertContentDescriptionEquals("更多操作").performClick()
        ui.onNodeWithTag("test.menu.edit").assertIsDisplayed().assertIsNotEnabled().performTouchInput { click() }
        ui.onNodeWithTag("test.menu.delete").assertIsDisplayed().performClick()
        ui.onNodeWithTag("test.menu.delete").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf("删除"), clicked) }
    }

    /** 标签在回调后根据调用方提供的新状态更新选中语义。 */
    @Test
    fun chipExposesControlledSelection(): Unit {
        var selected by mutableStateOf(false)
        ui.setContent {
            FluentGlassTheme {
                Column {
                    FluentChip("收藏", selected, { selected = !selected }, icon = Icons.Rounded.Favorite, tag = "test.chip")
                    FluentChip("停用", selected = true, onClick = { selected = false }, enabled = false, tag = "test.chip.disabled")
                }
            }
        }

        val chip = ui.onNodeWithTag("test.chip").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        chip.assertIsNotSelected().performClick()
        ui.onNodeWithTag("test.chip.disabled").assertIsNotEnabled().assertIsSelected().performTouchInput { click() }
        chip.assertIsSelected().performClick().assertIsNotSelected()
    }

    /** 底部弹层的返回、标题栏操作和关闭分别调用自己的回调。 */
    @Test
    fun sheetHeaderDispatchesBackActionAndClose(): Unit {
        val clicked = mutableListOf<String>()
        ui.setContent {
            FluentGlassTheme {
                FluentSheet(
                    "收藏",
                    onDismiss = { clicked.add("关闭") },
                    modifier = Modifier,
                    sheetGesturesEnabled = true,
                    onBack = { clicked.add("返回") },
                    headerActions = {
                        FluentIconButton(Icons.Rounded.Edit, "编辑", "test.sheet.edit") { clicked.add("编辑") }
                    },
                    content = { Text("正文", Modifier.testTag("test.sheet.body")) },
                )
            }
        }

        ui.onNodeWithTag("test.sheet.body").assertIsDisplayed()
        ui.onNodeWithTag("sheet.back").assertIsDisplayed().assertContentDescriptionEquals("返回")
            .performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("test.sheet.edit").assertIsDisplayed().assertContentDescriptionEquals("编辑")
            .performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("sheet.close").assertIsDisplayed().assertContentDescriptionEquals("关闭")
            .performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(listOf("返回", "编辑", "关闭"), clicked) }
    }

    /** 原有弹层的第五个位置参数仍接收正文。 */
    @Test
    fun sheetKeepsPositionalContentAndDefaultClose(): Unit {
        ui.setContent {
            FluentGlassTheme {
                FluentSheet("收藏", {}, Modifier, true, { Text("正文", Modifier.testTag("test.sheet.legacy")) })
            }
        }

        ui.onNodeWithTag("sheet.back").assertDoesNotExist()
        ui.onNodeWithTag("sheet.close").assertIsDisplayed()
        ui.onNodeWithTag("test.sheet.legacy").assertIsDisplayed()
    }

    /** 原有弹层的公共参数也可全部通过具名方式传入。 */
    @Test
    fun sheetAcceptsNamedContentWithoutHeaderActions(): Unit {
        ui.setContent {
            FluentGlassTheme {
                FluentSheet(
                    "收藏",
                    onDismiss = {},
                    modifier = Modifier,
                    sheetGesturesEnabled = false,
                    content = { Text("正文", Modifier.testTag("test.sheet.named")) },
                )
            }
        }

        ui.onNodeWithTag("test.sheet.named").assertIsDisplayed()
        ui.onNodeWithTag("sheet.back").assertDoesNotExist()
    }

    /** 原有单栏列表在未传刷新回调时仍按顺序展示两组内容。 */
    @Test
    fun pageWithoutRefreshKeepsSingleList(): Unit {
        ui.setContent {
            FluentGlassTheme {
                FluentPage(
                    "test.page",
                    top = {},
                    master = { item { Text("左组", Modifier.testTag("test.master.item")) } },
                    detail = { item { Text("右组", Modifier.testTag("test.detail.item")) } },
                )
            }
        }

        ui.onNodeWithTag("test.page.list").assertIsDisplayed()
        ui.onNodeWithTag("test.master.item").assertIsDisplayed()
        ui.onNodeWithTag("test.detail.item").assertIsDisplayed()
        ui.onNodeWithTag("test.page.refresh").assertDoesNotExist()
    }

    /** 单栏列表可在顶部下拉刷新，刷新期间不会重复触发。 */
    @Test
    fun singlePaneRefreshUsesCallerState(): Unit {
        var refreshes = 0
        var refreshing by mutableStateOf(false)
        ui.setContent {
            FluentGlassTheme {
                FluentPage(
                    "test.page",
                    top = {},
                    onRefresh = {
                        refreshes++
                        refreshing = true
                    },
                    master = { item { Text("主列表") } },
                    detail = {},
                    refreshing = refreshing,
                )
            }
        }

        ui.onNodeWithTag("test.page.refresh").assertIsDisplayed()
        val list = ui.onNodeWithTag("test.page.list")
        list.performTouchInput { swipeDown() }
        ui.runOnIdle { assertEquals(1, refreshes) }
        list.performTouchInput { swipeDown() }
        ui.runOnIdle { assertEquals(1, refreshes) }
    }

    /** 双栏从任一栏顶部刷新，并且滚动左栏不会改变右栏的滚动位置。 */
    @Test
    @Config(qualifiers = "w840dp-h760dp")
    fun tabletPanesRefreshIndependentlyOfEachOthersScroll(): Unit {
        val master = LazyListState()
        val detail = LazyListState()
        var refreshes = 0
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalTablet provides true) {
                    FluentPage("test.tablet", {},
                        { items(30) { Text("左栏 $it", Modifier.height(60.dp)) } },
                        { items(30) { Text("右栏 $it", Modifier.height(60.dp)) } },
                        listState = master, detailState = detail, onRefresh = { refreshes++ })
                }
            }
        }

        val left = ui.onNodeWithTag("test.tablet.master")
        val right = ui.onNodeWithTag("test.tablet.detail")
        left.performScrollToIndex(10)
        right.performTouchInput { swipeDown() }
        ui.runOnIdle {
            assertEquals(10, master.firstVisibleItemIndex)
            assertEquals(0, detail.firstVisibleItemIndex)
            assertEquals(1, refreshes)
        }
        left.performScrollToIndex(0).performTouchInput { swipeDown() }
        ui.runOnIdle { assertEquals(2, refreshes) }
    }

    /** 聊天引用保留原索引和业务来源，仅在宿主提供回调时展示。 */
    @Test
    fun chatLinkKeepsReferenceTagAndQuoteTarget(): Unit {
        val quotes = mutableListOf<Pair<String, String>>()
        val launcher = ChatLinkLauncher({}, { source, id -> quotes.add(source to id) }, { _, _ -> }, { _, _, _ -> })
        ui.setContent {
            FluentGlassTheme {
                Column {
                    LinkToChat("album", "hidden")
                    CompositionLocalProvider(LocalChatLinks provides launcher) { LinkToChat("album", "42") }
                }
            }
        }

        ui.onNodeWithTag("reference.album.hidden").assertDoesNotExist()
        ui.onNodeWithTag("reference.album.42").assertContentDescriptionEquals("引用到聊天").performClick()
        ui.runOnIdle { assertEquals(listOf("album" to "42"), quotes) }
    }

    /** 引用菜单项按宿主可用性创建，并将默认或自定义菜单项的操作转给聊天宿主。 */
    @Test
    fun chatLinkMenuItemUsesHostAndMenuOptions(): Unit {
        val quotes = mutableListOf<Pair<String, String>>()
        val launcher = ChatLinkLauncher({}, { source, id -> quotes.add(source to id) }, { _, _ -> }, { _, _, _ -> })
        ui.setContent {
            FluentGlassTheme {
                val unavailable = rememberChatLinkMenuItem("album", "hidden")
                SideEffect { assertNull(unavailable) }

                CompositionLocalProvider(LocalChatLinks provides launcher) {
                    val defaultItem = requireNotNull(rememberChatLinkMenuItem("album", "42"))
                    val customItem = requireNotNull(
                        rememberChatLinkMenuItem("notes", "7", label = "引用笔记", showDividerAbove = true),
                    )
                    SideEffect {
                        assertEquals(Icons.AutoMirrored.Rounded.Reply, defaultItem.icon)
                        assertFalse(defaultItem.showDividerAbove)
                        assertTrue(customItem.showDividerAbove)
                    }
                    FluentMoreMenu(listOf(defaultItem, customItem))
                }
            }
        }

        ui.onNodeWithTag("menu.more").performClick()
        ui.onNodeWithTag("reference.album.42").assertTextContains("引用到聊天").performClick()
        ui.onNodeWithTag("menu.more").performClick()
        ui.onNodeWithTag("reference.notes.7").assertTextContains("引用笔记").performClick()
        ui.runOnIdle { assertEquals(listOf("album" to "42", "notes" to "7"), quotes) }
    }
}
