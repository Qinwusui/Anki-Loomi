package com.anki.loomi.plaza

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.ChatLinkLauncher
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalChatLinks
import com.anki.loomi.designsystem.LocalLock
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Couple
import com.anki.loomi.model.GuestbookEntry
import com.anki.loomi.model.LockArea
import com.anki.loomi.model.LockOptions
import com.anki.loomi.model.LockSession
import com.anki.loomi.model.Membership
import com.anki.loomi.model.PlazaAlbum
import com.anki.loomi.model.PlazaAlbumPhoto
import com.anki.loomi.model.Post
import com.anki.loomi.model.Reaction
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 覆盖收纳后的触发路径与相册授权撤回。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class PlazaControlsTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active"))
    private val intents = mutableListOf<Intent>()
    private val references = mutableListOf<Pair<String, String>>()
    private val links = ChatLinkLauncher({}, { source, id -> references += source to id }, { _, _ -> }, { _, _, _ -> })

    /** 只有已存在的表态显示在说说下方，其他表情从同一个选择器添加。 */
    @Test fun refreshAndReactionSelectorDispatchExistingIntents(): Unit {
        val post = Post(id = "a", authorId = "me")
        val reaction = Reaction(id = "r", postId = "a", authorId = "me", emoji = "👏", reactionType = "emoji")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    PlazaScreen(State(threads = listOf(Thread(post, listOf(reaction)))), send = intents::add)
                }
            }
        }
        ui.onNodeWithTag("post.refresh").assertDoesNotExist()
        val refresh = ui.onNodeWithTag("plaza.refresh").fetchSemanticsNode()
        ui.runOnIdle { assertTrue(refresh.config[SemanticsActions.CustomActions].single().action()) }
        ui.onNodeWithTag("plaza.list").performScrollToNode(hasTestTag("emoji.more.a"))
        ui.onNodeWithTag("emoji.a.❤️").assertDoesNotExist()
        ui.onNodeWithTag("emoji.a.👏").assertIsSelected().performClick()
        ui.runOnIdle {
            assertTrue(Intent.Reload in intents)
            assertTrue(Intent.React("a", "", "👏") in intents)
        }
        ui.onNodeWithTag("emoji.more.a").performClick()
        ui.onNodeWithTag("emoji.picker.sheet").assertIsDisplayed()
    }

    /** 引用和删除只在照片浏览器内可用，删图或撤回授权立即收起浏览器。 */
    @Test fun photoOperationsFollowCurrentAlbumAuthorization(): Unit {
        val first = PlazaAlbumPhoto("one", "album", mediaId = "media1")
        val second = PlazaAlbumPhoto("two", "album", mediaId = "media2")
        var lock by mutableStateOf(LockSession(LockOptions(album = true), setOf(LockArea.Album)))
        val state = State(tab = PlazaTab.Albums, albums = listOf(PlazaAlbum("album", name = "旅行")),
            albumPhotos = mapOf("album" to listOf(first, second)), selectedAlbumId = "album",
            media = mapOf("media1" to File("/fixture/one.png"), "media2" to File("/fixture/two.png")))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member, LocalLock provides lock, LocalChatLinks provides links) {
                    PlazaScreen(state, send = intents::add)
                }
            }
        }
        fun openPhoto(): Unit {
            ui.onNodeWithTag("plaza.list").performScrollToNode(hasTestTag("album.photos.card"))
            ui.onAllNodesWithContentDescription("相册照片", useUnmergedTree = true)[0].performClick()
        }
        ui.onNodeWithTag("reference.photo.one").assertDoesNotExist()
        ui.onNodeWithTag("album.photo.del.one").assertDoesNotExist()
        openPhoto()
        ui.onNodeWithTag("reference.photo.one").performClick()
        ui.runOnIdle { assertEquals(listOf("photo" to "one"), references) }
        ui.onNodeWithTag("plaza.gallery.pages").assertDoesNotExist()
        openPhoto()
        ui.onNodeWithTag("plaza.gallery.pages").performScrollToIndex(1)
        ui.onNodeWithTag("album.photo.del.two").performClick()
        ui.runOnIdle { assertTrue(Intent.DeleteAlbumPhoto("album", "two") in intents) }
        ui.onNodeWithTag("plaza.gallery.pages").assertDoesNotExist()
        openPhoto()
        ui.runOnIdle { lock = lock.copy(grants = emptySet()) }
        ui.onNodeWithTag("plaza.gallery.pages").assertDoesNotExist()
        ui.onNodeWithTag("reference.photo.one").assertDoesNotExist()
    }

    /** 留言菜单调用聊天宿主或打开原回复表单。 */
    @Test fun guestbookKeepsReferenceAndReplyInOneMenu(): Unit {
        val state = State(tab = PlazaTab.Guestbook, guestbook = listOf(GuestbookEntry(id = "gb", content = "晚安")))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member, LocalChatLinks provides links) {
                    PlazaScreen(state, send = intents::add)
                }
            }
        }
        ui.onNodeWithTag("plaza.list").performScrollToNode(hasTestTag("gb.menu.gb"))
        ui.onNodeWithTag("gb.reply.gb").assertDoesNotExist()
        ui.onNodeWithTag("gb.menu.gb").performClick()
        ui.onNodeWithTag("reference.guestbook.gb").performClick()
        ui.runOnIdle { assertEquals(listOf("guestbook" to "gb"), references) }
        ui.onNodeWithTag("gb.menu.gb").performClick()
        ui.onNodeWithTag("gb.reply.gb").performClick()
        ui.onNodeWithText("回复留言").assertIsDisplayed()
    }
}
