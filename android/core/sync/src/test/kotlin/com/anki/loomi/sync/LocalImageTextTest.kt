package com.anki.loomi.sync

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 对外脱敏错误不泄露原因，本机入口保留用户可恢复的阶段。 */
class LocalImageTextTest {
    @Test fun separatesDecodeEmptyAndModelFailures(): Unit = runTest {
        assertEquals(ImageText.Decode, localImageText({ throw IOException() }) { "不应识别" })
        assertEquals(ImageText.Empty, localImageText({ Unit }) { " \n " })
        assertEquals(ImageText.Model, localImageText({ Unit }) { throw UnsatisfiedLinkError() })
        assertEquals(ImageText.Model, localImageText({ Unit }) { throw IllegalStateException() })
        assertEquals(ImageText.Model, localImageText({ Unit }) { delay(31000); "迟到" })
    }

    @Test fun cancellationEscapesBothStages(): Unit = runTest {
        val stop = CancellationException()
        for (decode in listOf(true, false)) {
            try {
                localImageText({ if (decode) throw stop }) { throw stop }
                fail("取消被当成识别失败")
            } catch (e: CancellationException) {
                assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === stop })
            }
        }
    }

    @Test fun rawTextIsLocalAndNeverStringified(): Unit = runTest {
        val content = "测试私密文字\n咖啡 实付 12.30 元"
        val result = localImageText({ Unit }) { content } as ImageText.Found
        assertEquals(content, result.text)
        assertEquals(1230L, result.payments.single().cents)
        assertFalse(result.toString().contains("私密"))
    }
}
