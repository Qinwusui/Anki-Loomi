@file:OptIn(ExperimentalSerializationApi::class)

package com.anki.loomi.update

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoNumber
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature

/** 与服务端的 proto3 协议一致，零值字段可省略。 */
@Serializable
internal class Config(@ProtoNumber(1) val items: List<Envelope> = emptyList())

/** 签名覆盖原始 payload，禁止通过反序列化再编码来还原签名输入。 */
@Serializable
internal data class Envelope(
    @ProtoNumber(1) val payload: ByteArray,
    @ProtoNumber(2) val signature: ByteArray,
    @ProtoNumber(3) val certificate: ByteArray,
)

/** 整包与累计补丁共用的已签名发布内容，version 始终是 versionCode。 */
@Serializable
internal data class Release(
    @ProtoNumber(1) val version: Long,
    @ProtoNumber(2) val versionName: String = "",
    @ProtoNumber(3) val apkUrl: String = "",
    @ProtoNumber(4) val apkSize: Long = 0,
    @ProtoNumber(5) val apkSha256: String = "",
    @ProtoNumber(6) val changelog: String = "",
    @ProtoNumber(7) val patchVersion: Long = 0,
    @ProtoNumber(8) val patchBaseId: String = "",
    @ProtoNumber(9) val patchUrl: String = "",
    @ProtoNumber(10) val patchSize: Long = 0,
    @ProtoNumber(11) val patchSha256: String = "",
    @ProtoNumber(12) val patchMode: String = "",
    @ProtoNumber(13) val channel: String,
    @ProtoNumber(14) val withdrawn: Boolean = false,
    @ProtoNumber(15) val packageName: String,
) {
    val full: Boolean get() = patchVersion == 0L
    val hash: String get() = if (full) apkSha256 else patchSha256
    val size: Long get() = if (full) apkSize else patchSize
    val url: String get() = if (full) apkUrl else patchUrl
    val mode: PatchMode get() = if (full) PatchMode.FORCE else PatchMode.valueOf(patchMode.uppercase())

    /** 计费网络仅允许小补丁自动下载。 */
    fun canAutoDownload(metered: Boolean): Boolean = !metered || (!full && size < 5 * 1024 * 1024)
}

/** 安装时的可信身份，由本地 BuildConfig 提供。 */
internal data class Installed(val version: Long, val baseId: String, val packageName: String, val channel: String) {
    /** 仅允许按摘要寻址的相对路径，禁止客户端跟随任意链接。 */
    fun accepts(item: Release): Boolean {
        if (item.packageName != packageName || item.channel != channel || item.version !in 1..Int.MAX_VALUE.toLong() ||
            item.versionName.isBlank() || item.patchBaseId.isBlank() || item.patchBaseId.length > 256 ||
            item.size <= 0 || !SHA.matches(item.hash) ||
            item.url != "/api/updates/files/${item.hash}") return false
        return if (item.full) {
            item.patchMode.isEmpty() && item.patchUrl.isEmpty() && item.patchSize == 0L && item.patchSha256.isEmpty()
        } else {
            item.patchVersion > 0 && item.patchMode in setOf("silent", "prompt", "force") &&
                item.apkUrl.isEmpty() && item.apkSize == 0L && item.apkSha256.isEmpty()
        }
    }

    /** 缓存与本次响应一起决策。保留撤回证明，旧签名不能重新打开已撤回版本。 */
    fun select(items: Collection<Release>, patchFloor: Long): Decision {
        val full = items.filter { it.full && it.version >= version }
        val removed = full.filter { it.withdrawn }
        val blocked = removed.mapTo(mutableSetOf()) { it.version }
        // 只展示最高版本，但每一条尚未撤回的强更均有独立效力。
        val active = full.filter { it.version > version && it.version !in blocked }
        val required = active.maxByOrNull { it.version }
        val baseRevoked = removed.any { it.version == version && it.patchBaseId == baseId }
        val patches = items.filter { !it.full && it.version == version && it.patchBaseId == baseId }
        val revoked = patches.filter { it.withdrawn }
        val high = revoked.maxOfOrNull { it.patchVersion } ?: 0L
        val candidate = patches.maxByOrNull { it.patchVersion }?.takeIf {
            !baseRevoked && it.patchVersion > high && it.patchVersion >= patchFloor
        }
        val retained = (removed + active + revoked + listOfNotNull(candidate)).toSet()
        return Decision(required, candidate, retained, baseRevoked, revoked.map { it.patchVersion }.toSet())
    }

    private companion object {
        val SHA = Regex("[0-9a-f]{64}")
    }
}

/** 撤回已运行旧补丁时保留更高版本的待生效补丁。 */
internal data class Decision(
    val full: Release?,
    val patch: Release?,
    val retained: Set<Release>,
    val baseRevoked: Boolean,
    val revoked: Set<Long>,
) {
    val target: Release? get() = full ?: patch

    /** Tinker 只可清理整组补丁，因此以重启后会加载的补丁为准。 */
    fun shouldRevoke(running: Long, staged: Long): Boolean {
        val next = staged.takeIf { it > 0 } ?: running
        return next > 0 && (baseRevoked || next in revoked)
    }
}

/** 只信任当前安装包签名证书，网络携带的证书永远不参与公钥选择。 */
internal class ReleaseVerifier(
    private val local: Installed,
    private val certificate: ByteArray,
    private val key: PublicKey,
) {
    /** 验签和发布约束都通过后才能参与选择。 */
    fun verify(envelope: Envelope): Release {
        if (!MessageDigest.isEqual(certificate, envelope.certificate)) throw SecurityException()
        val algorithm = when (key.algorithm) {
            "RSA" -> "SHA256withRSA"
            "EC", "ECDSA" -> "SHA256withECDSA"
            else -> throw SecurityException()
        }
        val verifier = Signature.getInstance(algorithm)
        verifier.initVerify(key)
        verifier.update(envelope.payload)
        if (!verifier.verify(envelope.signature)) throw SecurityException()
        val item = ProtoBuf.decodeFromByteArray(Release.serializer(), envelope.payload)
        if (!local.accepts(item)) throw SecurityException()
        return item
    }
}
