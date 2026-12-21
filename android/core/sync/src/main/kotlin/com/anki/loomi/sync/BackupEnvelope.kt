package com.anki.loomi.sync

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.SecureRandom
import javax.crypto.Cipher

/** 单一认证载荷，不使用压缩、目录或可嵌套文件；固定密钥派生参数与清单交换一致。 */
private val backupHeader = "LOOMI-BACKUP-1".encodeToByteArray()
private const val LIMIT = 8_000_000

/** 输入明文由调用者负责清零。文件头只公开版本和随机盐、随机数。 */
fun encryptBackup(raw: ByteArray, password: CharArray): ByteArray {
    require(raw.size in 1..(LIMIT - backupHeader.size - 44))
    val random = SecureRandom()
    val salt = ByteArray(16).also(random::nextBytes)
    val nonce = ByteArray(12).also(random::nextBytes)
    val cipher = exchangeCipher(Cipher.ENCRYPT_MODE, password, salt, nonce, backupHeader)
    return backupHeader + salt + nonce + cipher.doFinal(raw)
}

/** 严格按实读大小限制，认证成功前不解析内容。每次读取检查宿主取消。 */
fun decryptBackup(input: InputStream, password: CharArray, check: () -> Unit): ByteArray {
    val buffer = ByteArray(8192)
    val output = ByteArrayOutputStream()
    while (true) {
        check()
        val count = input.read(buffer)
        if (count < 0) break
        require(count > 0 && output.size() + count <= LIMIT)
        output.write(buffer, 0, count)
    }
    val bytes = output.toByteArray()
    val n = backupHeader.size
    require(bytes.size > n + 44 && backupHeader.contentEquals(bytes.copyOfRange(0, n)))
    val cipher = exchangeCipher(Cipher.DECRYPT_MODE, password, bytes.copyOfRange(n, n + 16),
        bytes.copyOfRange(n + 16, n + 28), backupHeader)
    check()
    return cipher.doFinal(bytes, n + 28, bytes.size - n - 28)
}
