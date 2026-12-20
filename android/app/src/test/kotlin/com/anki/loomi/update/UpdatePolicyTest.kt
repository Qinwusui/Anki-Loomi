package com.anki.loomi.update

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature

/** 验证协议的信任边界、版本选择与撤回顺序，不依赖真实签名材料。 */
@OptIn(ExperimentalSerializationApi::class)
class UpdatePolicyTest {
    private val local = Installed(10, "base", "app", "debug")
    private val hash = "a".repeat(64)
    private val url = "/api/updates/files/$hash"
    private val apk = Release(11, "v11", url, 123, hash, patchBaseId = "new",
        channel = "debug", packageName = "app")
    private val patch = Release(10, "v10", patchVersion = 3, patchBaseId = "base",
        patchUrl = url, patchSize = 99, patchSha256 = hash, patchMode = "force",
        channel = "debug", packageName = "app")

    /** 验签必须针对原始字节，消息和证书均不可信。 */
    @Test fun verifiesOriginalPayload(): Unit {
        val key = KeyPairGenerator.getInstance("EC").generateKeyPair()
        val payload = ProtoBuf.encodeToByteArray(Release.serializer(), apk)
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key.private)
        signer.update(payload)
        val cert = byteArrayOf(42)
        val env = Envelope(payload, signer.sign(), cert)
        val verifier = ReleaseVerifier(local, cert, key.public)
        assertEquals(apk, verifier.verify(env))
        assertThrows(SecurityException::class.java) { verifier.verify(env.copy(certificate = byteArrayOf(1))) }
        assertThrows(SecurityException::class.java) { verifier.verify(env.copy(payload = payload + 0)) }
    }

    /** 旧基准不知道 16 号字段，也应按原字节验签并继续识别补丁。 */
    @Test fun signedVerificationDigestIsBackwardCompatible(): Unit {
        val key = KeyPairGenerator.getInstance("EC").generateKeyPair()
        val payload = ProtoBuf.encodeToByteArray(Release.serializer(), patch) +
            byteArrayOf(0x82.toByte(), 1, 64) + hash.encodeToByteArray()
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(key.private)
        signer.update(payload)
        val envelope = Envelope(payload, signer.sign(), byteArrayOf(42))
        val verifier = ReleaseVerifier(local, envelope.certificate, key.public)
        assertEquals(patch, verifier.verify(envelope))
        val altered = payload.copyOf().also { it[it.lastIndex] = 'b'.code.toByte() }
        assertThrows(SecurityException::class.java) { verifier.verify(envelope.copy(payload = altered)) }
    }

    /** 拒绝跨渠道、跨包名和带外下载路径。 */
    @Test fun checksDownloadScope(): Unit {
        assertTrue(local.accepts(apk))
        assertTrue(local.accepts(patch))
        assertFalse(local.accepts(apk.copy(apkUrl = "https://invalid.com$url")))
        assertFalse(local.accepts(apk.copy(versionName = "")))
        assertFalse(local.accepts(apk.copy(patchMode = "force")))
        assertFalse(local.accepts(apk.copy(channel = "release")))
        assertFalse(local.accepts(apk.copy(packageName = "other")))
        assertFalse(local.accepts(apk.copy(apkSize = -1)))
        assertFalse(local.accepts(patch.copy(patchMode = "random")))
        assertFalse(local.accepts(patch.copy(patchVersion = -1)))
    }

    /** 空结果和旧版本都不能解除整包强更，撤回后仍拒收重放。 */
    @Test fun retainsMandatoryUntilSignedWithdrawal(): Unit {
        val first = local.select(listOf(apk, patch, apk.copy(version = 8)), 0)
        assertEquals(apk, first.target)
        assertEquals(apk, local.select(first.retained, 0).target)
        val second = local.select(first.retained + apk.copy(withdrawn = true), 0)
        assertEquals(patch, second.target)
        assertEquals(patch, local.select(second.retained + apk, 0).target)
        assertNull(local.copy(version = 12).select(first.retained, 0).target)
    }

    /** 已缓存的低一档强更不会因新版本出现后撤回而失效。 */
    @Test fun newerWithdrawalDoesNotCancelPreviousRequirement(): Unit {
        val newer = apk.copy(version = 12, versionName = "v12")
        val previous = local.select(listOf(apk), 0)
        val latest = local.select(previous.retained + newer, 0)
        assertEquals(newer, latest.target)
        val fallback = local.select(latest.retained + newer.copy(withdrawn = true), 0)
        assertEquals(apk, fallback.target)
        assertEquals(apk, local.select(fallback.retained + newer, 0).target)
        assertNull(local.copy(version = 11).select(fallback.retained, 0).target)
    }

    /** 累计补丁只选择同基线的最高版本，撤回后不能自动降级。 */
    @Test fun respectsPatchWatermarkAndBase(): Unit {
        val items = listOf(patch, patch.copy(patchVersion = 2),
            patch.copy(patchBaseId = "foreign", patchVersion = 5))
        assertEquals(patch, local.select(items, 0).target)
        assertNull(local.select(items, 4).target)
        val revoked = local.select(items + patch.copy(withdrawn = true), 0)
        assertNull(revoked.target)
        assertTrue(revoked.shouldRevoke(running = 3, staged = 0))
        assertFalse(revoked.shouldRevoke(running = 3, staged = 4))
        assertFalse(revoked.shouldRevoke(running = 4, staged = 0))
        val base = apk.copy(version = 10, patchBaseId = "base", withdrawn = true)
        val blocked = local.select(items + base, 0)
        assertNull(blocked.target)
        assertTrue(blocked.shouldRevoke(running = 0, staged = 3))
    }

    /** 计费网络下小于阈值的补丁才允许自动下载，整包始终确认。 */
    @Test fun appliesMeteredBoundary(): Unit {
        assertFalse(apk.canAutoDownload(metered = true))
        assertTrue(apk.canAutoDownload(metered = false))
        assertTrue(patch.canAutoDownload(metered = true))
        assertFalse(patch.copy(patchSize = 5 * 1024 * 1024).canAutoDownload(metered = true))
    }
}
