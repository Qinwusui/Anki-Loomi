package com.anki.loomi.update

import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

/** 用内存拦截器模拟续传、服务器忽略 Range 和错误分段，不连接外部服务。 */
class UpdateTransportTest {
    @get:Rule val directory: TemporaryFolder = TemporaryFolder()
    private val item = Release(2, "v2", "/api/updates/files/${"a".repeat(64)}", 5,
        "a".repeat(64), patchBaseId = "base", channel = "debug", packageName = "app")

    private fun transport(status: Int, content: String, range: String? = null): UpdateTransport {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request: Request = chain.request()
            assertEquals("bytes=2-", request.header("Range"))
            assertEquals(null, request.header("Authorization"))
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(status).message("test").body(content.toResponseBody())
            if (range != null) response.header("Content-Range", range)
            response.build()
        }.build()
        return UpdateTransport(client)
    }

    /** 服务器按请求返回 206 应追加，忽略 Range 时 200 须覆盖。 */
    @Test fun resumesOrRestarts(): Unit = runTest {
        for (transport in listOf(transport(206, "345", "bytes 2-4/5"), transport(200, "12345"))) {
            val file = directory.newFile()
            file.writeText("12")
            transport.download(item, file) {}
            assertArrayEquals("12345".toByteArray(), file.readBytes())
        }
    }

    /** 错位的 206 绝不能拼到旧文件上，丢弃分段从头重试。 */
    @Test fun rejectsMismatchedRange(): Unit {
        val file = directory.newFile()
        file.writeText("12")
        assertThrows(IOException::class.java) {
            runTest { transport(206, "345", "bytes 1-3/5").download(item, file) {} }
        }
        assertTrue(file.length() == 0L)
    }

    /** 断流后保留有效前缀，下一轮可从实际落盘位置续传。 */
    @Test fun keepsPartialAfterTruncation(): Unit {
        val file = directory.newFile()
        file.writeText("12")
        assertThrows(IOException::class.java) {
            runTest { transport(206, "3", "bytes 2-4/5").download(item, file) {} }
        }
        assertEquals("123", file.readText())
    }
}
