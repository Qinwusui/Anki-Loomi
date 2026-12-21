package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val MAX_FILE = 1_500_000
private val header = "LOOMI-LIFE-1".encodeToByteArray()

/** 独立白名单格式，不包含本机标识、提醒、共享状态、授权、系统链接和日历外的受限数据。 */
@Immutable @Serializable
data class Exchange(val tasks: List<Todo>, val plans: List<Plan>) {
    /** 严格验证全部项目后才可预览或写入。 */
    fun checked(): Exchange {
        require(tasks.size + plans.size in 1..200 && tasks.all { it.valid() } && plans.all { it.valid() })
        return Exchange(tasks.distinct(), plans.distinct())
    }

    /** 先完成认证加密，再接触文件提供方。 */
    fun encrypt(password: CharArray): ByteArray {
        val random = SecureRandom()
        val salt = ByteArray(16).also(random::nextBytes)
        val nonce = ByteArray(12).also(random::nextBytes)
        val plaintext = Json.encodeToString(checked()).encodeToByteArray()
        try {
            require(plaintext.size + header.size + 44 <= MAX_FILE)
            val cipher = exchangeCipher(Cipher.ENCRYPT_MODE, password, salt, nonce)
            return header + salt + nonce + cipher.doFinal(plaintext)
        } finally { plaintext.fill(0) }
    }
}

/** 固定每版工作因子，文件不能请求任意内存或迭代数。 */
internal fun exchangeCipher(mode: Int, password: CharArray, salt: ByteArray, nonce: ByteArray,
    authenticatedHeader: ByteArray = header): Cipher {
    require(password.size in 10..128 && password.any { !it.isWhitespace() })
    val spec = PBEKeySpec(password, salt, 600_000, 256)
    val key = try { SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded }
        finally { spec.clearPassword() }
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(authenticatedHeader)
        return cipher
    } finally { key.fill(0) }
}

/** [input] 归调用者关闭。不依赖提供方报告的文件大小，认证通过后才解析。 */
fun decryptExchange(input: InputStream, password: CharArray): Exchange {
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream()
    while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        require(count > 0 && output.size() + count <= MAX_FILE)
        output.write(buffer, 0, count)
    }
    val bytes = output.toByteArray()
    val n = header.size
    require(bytes.size > n + 44 && header.contentEquals(bytes.copyOfRange(0, n)))
    val cipher = exchangeCipher(Cipher.DECRYPT_MODE, password, bytes.copyOfRange(n, n + 16),
        bytes.copyOfRange(n + 16, n + 28))
    val raw = cipher.doFinal(bytes, n + 28, bytes.size - n - 28)
    return try { Json.decodeFromString<Exchange>(raw.decodeToString(throwOnInvalidSequence = true)).checked() }
        finally { raw.fill(0) }
}
