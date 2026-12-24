package com.anki.loomi.datastore

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import com.anki.loomi.model.*
import kotlinx.coroutines.flow.*
import java.security.KeyStore
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private val Context.storage by preferencesDataStore("loomi")

/** 每次加密由 Keystore 生成新的 96 位 IV，并用字段名防止密文互换。 */
internal class Sealer {
    private val key: SecretKey by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore")
        store.load(null)
        val alias = "loomi.storage.v1"
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
            generateKey()
        }
    }

    fun seal(field: String, value: ByteArray): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(field.toByteArray())
        return Base64.encodeToString(cipher.iv + cipher.doFinal(value), Base64.NO_WRAP)
    }

    fun open(field: String, value: String): ByteArray {
        val bytes = Base64.decode(value, Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(field.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }
}

/** 独立的 DataStore 编辑入口，便于在 JVM 上用真实磁盘验证主题。 */
class Themes(private val store: androidx.datastore.core.DataStore<Preferences>) {
    private val key = stringPreferencesKey("theme")
    val values: Flow<ThemeConfig> = store.data.map { p ->
        p[key]?.let { codec.decodeFromString<ThemeConfig>(it) } ?: ThemeConfig()
    }.distinctUntilChanged()

    suspend fun save(theme: ThemeConfig) {
        store.edit { it[key] = codec.encodeToString(theme) }
    }
}

/** 独立的 DataStore 编辑入口，便于在 JVM 上用真实磁盘验证节日主题缓存。 */
class FestivalPreferences(private val store: androidx.datastore.core.DataStore<Preferences>) {
    private val key = stringPreferencesKey("festival_theme")
    val values: Flow<FestivalConfig> = store.data.map { p ->
        p[key]?.let { encoded ->
            runCatching { codec.decodeFromString<FestivalConfig>(encoded) }.getOrNull()
        } ?: defaultFestivalConfig()
    }.distinctUntilChanged()

    suspend fun save(config: FestivalConfig) {
        store.edit { it[key] = codec.encodeToString(config) }
    }
}

/** 会话整体原子替换，防止新旧令牌混用。 */
class SecureStore(context: Context) : Vault, PreferencesStore, FestivalStore {
    private val store = context.applicationContext.storage
    private val themes = Themes(store)
    private val festivals = FestivalPreferences(store)
    private val cipher = Sealer()
    private val auth = stringPreferencesKey("auth")
    private val identity = stringPreferencesKey("installation")
    private val sql = stringPreferencesKey("database")
    private val sharing = stringPreferencesKey("privacy")
    private val reminder = stringPreferencesKey("private-reminder")

    private fun decrypted(key: Preferences.Key<String>): Flow<String?> =
        store.data.map { it[key] }.distinctUntilChanged().map { text ->
            text?.let { cipher.open(key.name, it).decodeToString() }
        }

    override val session: Flow<Session?> = decrypted(auth).map { encoded ->
        encoded?.let { codec.decodeFromString<Session>(it) }
    }
    override val theme: Flow<ThemeConfig> = themes.values
    override val festivalConfig: Flow<FestivalConfig> = festivals.values
    override val privacy: Flow<Privacy> = decrypted(sharing).map { encoded ->
        encoded?.let { codec.decodeFromString<Privacy>(it) } ?: Privacy()
    }

    override suspend fun changeTheme(value: ThemeConfig): Unit = themes.save(value)
    override suspend fun saveFestivalConfig(value: FestivalConfig): Unit = festivals.save(value)
    override suspend fun changePrivacy(value: Privacy) {
        store.edit { it[sharing] = cipher.seal(sharing.name, codec.encodeToString(value).toByteArray()) }
    }

    /** 本机只加密保存提醒偏好和去重日，不保存日历、症状或伴侣信息。 */
    val cycleReminder: Flow<ReminderChoice> = decrypted(reminder).map {
        if (it == null) ReminderChoice() else codec.decodeFromString<ReminderChoice>(it)
    }

    /** 仅允许当前登录账号写入，避免退出后被旧任务恢复。 */
    suspend fun saveReminder(choice: ReminderChoice, sessionId: String): Unit {
        require(choice.days in 0..3)
        store.edit { data ->
            val encoded = data[auth] ?: return@edit
            val current = codec.decodeFromString<Session>(cipher.open(auth.name, encoded).decodeToString())
            if (current.sessionId != sessionId || current.user.id != choice.owner || current.user.gender != "female")
                return@edit
            if (choice.days == 0) data.remove(reminder)
            else data[reminder] = cipher.seal(reminder.name, codec.encodeToString(choice).toByteArray())
        }
    }

    override suspend fun save(session: Session?) {
        store.edit {
            if (session == null) {
                it.remove(auth)
                it.remove(sharing)
                it.remove(reminder)
            } else it[auth] = cipher.seal(auth.name, codec.encodeToString(session).toByteArray())
        }
    }

    override suspend fun deviceId(): String = store.edit {
        if (it[identity] == null) it[identity] = UUID.randomUUID().toString()
    }[identity]!!

    override suspend fun passphrase(): ByteArray {
        val prefs = store.edit {
            if (it[sql] == null) {
                val bytes = ByteArray(32)
                SecureRandom().nextBytes(bytes)
                it[sql] = cipher.seal(sql.name, bytes)
                bytes.fill(0)
            }
        }
        return cipher.open(sql.name, prefs[sql]!!)
    }
}
