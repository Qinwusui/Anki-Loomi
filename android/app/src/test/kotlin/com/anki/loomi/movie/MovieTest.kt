package com.anki.loomi.movie

import com.anki.loomi.model.*
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 时间线、逐出处权限和临时文件寿命均跑生产逻辑。 */
class MovieTest {
    @get:Rule val temp = TemporaryFolder()
    private val photo = PlazaAlbumPhoto("photo", "album", "ab", "same")
    private val message = Message("msg", "ab", "me", seq = 81, msgType = "video", mediaId = "same")
    private val chat = message.movieSources("ab").single()
    private val album = photo.movieSource("ab")!!
    private val draft = MovieDraft().add(listOf(chat, album))

    @Test fun coverIsIndependentOfReorderAndDurationIncludesCover(): Unit {
        val edit = draft.caption(0, "旅行").copy(cover = album).move(0, 1)
        assertEquals("旅行", edit.clips.last().caption)
        assertEquals(album, edit.cover)
        assertNull(edit.remove(0).cover)
        assertNull(edit.music)
        for (seconds in listOf(30, 90)) {
            val timeline = edit.copy(seconds = seconds).timeline()
            assertEquals(seconds * 15, timeline.sumOf { it.frames })
            assertEquals(listOf(album, album, chat), timeline.map { it.clip.source })
            assertEquals(15, timeline.first().frames)
            assertEquals(1_000_000L, timeline[1].timeUs(0))
            val last = timeline.last()
            assertEquals(seconds * 1_000_000L, last.timeUs(last.frames))
            assertEquals(0L, last.sourceUs(15, 1_000_000L))
        }
    }

    @Test fun noQuotedCardsFilesOrWithdrawnMedia(): Unit {
        val normal = message.copy(attachmentsJson = """[{"kind":"video","media_id":"same","thumb_id":"thumb","name":"v","mime":"video/mp4","size_bytes":123}]""")
        assertEquals(listOf(chat), normal.movieSources("ab"))
        val inline = normal.copy(msgType = "markdown", mediaId = null, attachmentsJson =
            """[{"kind":"image","media_id":"x","name":"i","mime":"image/png","size_bytes":123}]""")
        assertEquals("x", inline.movieSources("ab").single().media)
        assertEquals("x", inline.copy(msgType = "quote", quotePostMediaId = "other").movieSources("ab").single().media)
        for (bad in listOf(normal.copy(recalledAt = 1), normal.copy(botCard = "card"),
            normal.copy(cycleCard = 1), normal.copy(coupleId = "new"),
            message.copy(mediaId = null, quotePostMediaId = "same"), normal.copy(msgType = "file"),
            normal.copy(attachmentsJson = "[]"))) assertTrue(bad.movieSources("ab").isEmpty())
    }

    @Test fun exactRowsRequiredEvenWhenAnotherReferenceIsLive(): Unit = runTest {
        val cases = listOf(
            listOf(message.copy(id = "other")) to listOf(photo),
            listOf(message.copy(recalledAt = 4)) to listOf(photo),
            listOf(message.copy(seq = 80)) to listOf(photo),
            listOf(message) to listOf(photo.copy(id = "new")),
            listOf(message) to listOf(photo.copy(albumId = "moved")),
            listOf(message) to listOf(photo.copy(coupleId = "new"))
        )
        for ((messages, photos) in cases) {
            try {
                draft.checkShared("ab", { messages }, { photos })
                fail()
            } catch (_: MovieAccessDenied) { /* 原出处失效。 */ }
        }
        draft.checkShared("ab", { listOf(message) }, { listOf(photo) })
        try {
            draft.checkShared("ab", { throw IOException() }, { listOf(photo) })
            fail()
        } catch (_: IOException) { /* 网络读取失败不得使用旧结果。 */ }
        MovieDraft().add(listOf(MovieSource.Phone("content://x", false)))
            .checkShared("ab", { error("offline") }, { error("offline") })
    }

    /** AAC 时间戳由采样率决定，短歌从第一包循环，片尾不多写一包。 */
    @Test fun shortAndLongMusicStopAtTheBoundary(): Unit {
        val song = MovieMusic(48_000)
        for (id in 1..3) song.packets.add(ByteBuffer.wrap(byteArrayOf(id.toByte())))
        val packets = mutableListOf<Pair<Long, Int>>()
        var index = song.emit(0, 40_000L) { time, data -> packets.add(time to data.get().toInt()) }
        assertEquals(listOf(0L to 1, 21_333L to 2), packets)
        index = song.emit(index, 90_000_000L) { time, data -> packets.add(time to data.get().toInt()) }
        assertEquals(4_219, index)
        assertEquals(64_000L to 1, packets[3])
        assertEquals(89_984_000L to 1, packets.last())
    }

    @Test fun failureAndCancellationRemovePartialOutputAndBlockPublication(): Unit = runTest {
        for (failure in listOf(IOException(), MovieAccessDenied(), CancellationException())) {
            val target = File(temp.root, "preview.mp4")
            var published = false
            try {
                produceMovie(target, { it.writeBytes(byteArrayOf(1)) }, { throw failure }) { published = true }
                fail()
            } catch (e: Exception) { assertSame(failure, e) }
            assertFalse(published)
            assertFalse(target.exists())
        }
    }
}
