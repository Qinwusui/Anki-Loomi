@file:OptIn(ExperimentalSerializationApi::class)

package com.anki.loomi.update

import android.content.Context
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import java.io.IOException
import java.util.Base64
import java.util.UUID

/** 更新独立存储，账号退出不移除安装标识、强更或撤回记录。 */
internal class UpdateStore(context: Context, private val local: Installed) {
    private val prefs by lazy { context.getSharedPreferences("app_updates", Context.MODE_PRIVATE) }

    /** 随机标识不依赖 Android ID、手机号或业务用户。 */
    val installId: String by lazy {
        prefs.getString("install", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("install", it).apply()
        }
    }

    /** 上一次成功验证配置的时间，供关于页展示。 */
    val lastCheck: Long get() = prefs.getLong("checked", 0)

    /** 仅在系统报告已安装到目标版本后记录安装完成。 */
    fun installed(): Boolean {
        val previous = prefs.getLong("requested", 0)
        if (previous <= 0 || previous > local.version) return false
        prefs.edit().remove("requested").apply()
        return true
    }

    /** 系统接受安装请求后记下目标，覆盖应用时进程会被终止。 */
    fun requesting(version: Long): Unit {
        prefs.edit().putLong("requested", version).apply()
    }

    /** 同一基线下的同一加载失败只上报一次。 */
    fun newFailure(version: Long): Boolean {
        val key = "${local.baseId}:$version"
        if (version <= 0 || prefs.getString("failure", null) == key) return false
        prefs.edit().putString("failure", key).apply()
        return true
    }

    /** 缓存仅保存原始信封，每次读取仍须使用安装证书验签。 */
    fun load(verifier: ReleaseVerifier): Map<Release, Envelope> {
        val data = prefs.getString("signed", null) ?: return emptyMap()
        return decode(Base64.getDecoder().decode(data), verifier)
    }

    /** 拒收未通过验证的响应，不能用空白或无效响应替代已缓存强更。 */
    fun decode(bytes: ByteArray, verifier: ReleaseVerifier): Map<Release, Envelope> {
        val config = ProtoBuf.decodeFromByteArray(Config.serializer(), bytes)
        return config.items.associateBy(verifier::verify)
    }

    /** 先持久化再执行下载或撤回，进程中断后可重放同一决策。 */
    fun save(records: Map<Release, Envelope>, decision: Decision, checked: Long): Unit {
        val config = Config(decision.retained.map(records::getValue))
        val bytes = ProtoBuf.encodeToByteArray(Config.serializer(), config)
        val editor = prefs.edit().putString("signed", Base64.getEncoder().encodeToString(bytes))
        if (checked > 0) editor.putLong("checked", checked)
        if (!editor.commit()) throw IOException()
    }
}
