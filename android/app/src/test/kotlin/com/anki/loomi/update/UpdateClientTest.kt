package com.anki.loomi.update

import android.content.Context
import android.content.SharedPreferences
import com.anki.loomi.BuildConfig
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.mockito.ArgumentMatchers.anyString
import org.mockito.ArgumentMatchers.isNull
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.io.File
import java.security.KeyPairGenerator
import java.security.Signature

/** 使用模拟宿主、虚拟时间和内存 HTTP 验证更新状态迁移，不连接实际服务。 */
@OptIn(ExperimentalSerializationApi::class, ExperimentalCoroutinesApi::class)
class UpdateClientTest {
    @get:Rule val directory: TemporaryFolder = TemporaryFolder()
    private val app = mock(Context::class.java)

    /** 仅模拟本轮读写的持久化字段。基于真实 protobuf 缓存验证进程重建。 */
    init {
        val values = mutableMapOf<String, String>()
        val prefs = mock(SharedPreferences::class.java)
        val editor = mock(SharedPreferences.Editor::class.java, RETURNS_SELF)
        `when`(app.applicationContext).thenReturn(app)
        `when`(app.getSharedPreferences("app_updates", Context.MODE_PRIVATE)).thenReturn(prefs)
        `when`(prefs.edit()).thenReturn(editor)
        `when`(editor.commit()).thenReturn(true)
        `when`(editor.putString(anyString(), anyString())).thenAnswer {
            values[it.getArgument(0)] = it.getArgument(1)
            editor
        }
        `when`(prefs.getString(anyString(), isNull())).thenAnswer { values[it.getArgument<String>(0)] }
    }
    private val key = KeyPairGenerator.getInstance("EC").generateKeyPair()
    private val local = Installed(10, "base", "example", "debug")
    private val hash = "b".repeat(64)
    private val path = "/api/updates/files/$hash"
    private val full = Release(11, "v11", path, 2, hash, patchBaseId = "new",
        channel = "debug", packageName = local.packageName)
    private var article = full
    private var checks = 0
    private var configStatus = 200

    /** 接口缺失可重查，不解除已经核验的强制更新。 */
    @Test fun missingConfigurationIsRecoverable(): Unit = runTest {
        val client = client()
        try {
            configStatus = 404
            client.check()
            advanceUntilIdle()
            assertEquals(UpdatePhase.ERROR, client.state.value.phase)
            assertTrue(client.state.value.message.contains("服务器暂未提供"))
            assertFalse(client.state.value.mandatory)
            configStatus = 200
            client.check()
            advanceUntilIdle()
            assertTrue(client.state.value.mandatory)
            configStatus = 404
            client.check()
            advanceUntilIdle()
            assertTrue(client.state.value.mandatory)
        } finally {
            client.close()
        }
    }
    private var downloads = 0

    private fun signed(): ByteArray {
        val input = ProtoBuf.encodeToByteArray(Release.serializer(), article)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key.private)
        signer.update(input)
        val envelope = Envelope(input, signer.sign(), byteArrayOf(1))
        return ProtoBuf.encodeToByteArray(Config.serializer(), Config(listOf(envelope)))
    }

    private fun TestScope.client(): UpdateClient {
        val files = mock(UpdateFiles::class.java)
        `when`(files.verifier).thenReturn(ReleaseVerifier(local, byteArrayOf(1), key.public))
        `when`(files.metered).thenReturn(true)
        `when`(files.file(article)).thenReturn(File(directory.root, "test.apk"))
        val http = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val data = when (request.url.encodedPath) {
                "/api/config" -> { checks++; signed() }
                path -> { downloads++; byteArrayOf() }
                "/api/updates/events" -> byteArrayOf()
                else -> error("意外请求")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(when (request.url.encodedPath) {
                    path -> 503
                    "/api/config" -> configStatus
                    else -> 200
                })
                .message("test").body(data.toResponseBody()).build()
        }.build()
        return UpdateClient(app, this, StandardTestDispatcher(testScheduler), mock(PatchEngine::class.java),
            local, files, { UpdateTransport(http) }, { testScheduler.currentTime })
    }

    /** 通话不打断，计费网络需确认，重试失败仍强更。跨进程恢复后只由签名撤回解除。 */
    @Test fun mandatorySurvivesRestartUntilWithdrawal(): Unit = runTest {
        val first = client()
        val id = first.installId
        try {
            first.setInCall(true)
            first.check()
            advanceUntilIdle()
            assertEquals(0, checks)
            first.setInCall(false)
            advanceUntilIdle()
            assertEquals(UpdatePhase.AVAILABLE, first.state.value.phase)
            assertTrue(first.state.value.mandatory)
            assertEquals(0, downloads)
            first.setInCall(true)
            assertTrue(first.state.value.mandatory)
            assertFalse(first.state.value.visible)
            first.setInCall(false)
            assertTrue(first.state.value.visible)
            first.download()
            advanceUntilIdle()
            assertEquals(3, downloads)
            assertEquals(UpdatePhase.ERROR, first.state.value.phase)
            first.dismiss()
            assertTrue(first.state.value.visible)
        } finally {
            first.close()
        }
        val second = client()
        try {
            second.foreground()
            advanceUntilIdle()
            if (BuildConfig.DEBUG) assertEquals(1, checks)
            assertEquals(id, second.installId)
            assertTrue(second.state.value.mandatory)
            article = full.copy(withdrawn = true)
            second.check()
            advanceUntilIdle()
            assertEquals(UpdatePhase.CURRENT, second.state.value.phase)
            assertFalse(second.state.value.mandatory)
        } finally {
            second.close()
        }
    }

    /** 小补丁允许直接下载，即使要求立即生效，失败三次后也不能锁死应用。 */
    @Test fun forcePatchFailsOpen(): Unit = runTest {
        article = Release(10, "v10", patchVersion = 1, patchBaseId = local.baseId, patchUrl = path,
            patchSize = 2, patchSha256 = hash, patchMode = "force", channel = local.channel,
            packageName = local.packageName)
        val client = client()
        try {
            client.setInCall(true)
            client.check()
            advanceUntilIdle()
            assertEquals(0, downloads)
            assertFalse(client.state.value.visible)
            client.setInCall(false)
            advanceUntilIdle()
            assertEquals(3, downloads)
            assertEquals(UpdatePhase.ERROR, client.state.value.phase)
            assertFalse(client.state.value.mandatory)
            client.dismiss()
            assertFalse(client.state.value.visible)
        } finally {
            client.close()
        }
    }
}
