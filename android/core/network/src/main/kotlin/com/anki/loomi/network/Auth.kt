package com.anki.loomi.network

import com.anki.loomi.model.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 按会话串行轮换。迟到的 401 复用已换发的令牌，不能重放 refresh_token。 */
class Rotation(private val vault: Vault, private val exchange: suspend (Credentials) -> Session) {
    private val lock = Mutex()
    private fun expired(): Nothing = throw RequestFailure(401, "登录已过期，请重新登录")

    suspend fun install(session: Session): Unit = lock.withLock { vault.save(session) }

    suspend fun updateUser(user: User): Unit = lock.withLock {
        val current = vault.session.first() ?: return@withLock
        vault.save(current.copy(user = user))
    }

    suspend fun kick(id: String): Unit = lock.withLock {
        if (vault.session.first()?.sessionId == id) vault.save(null)
    }

    suspend fun token(rejected: Session? = null): Session = lock.withLock {
        val current = vault.session.first() ?: expired()
        if (rejected != null && rejected.sessionId != current.sessionId) expired()
        if (rejected?.accessToken != current.accessToken && current.expiresAt > now() + 45) {
            return@withLock current
        }
        // 服务器兑换成功即废止旧令牌，因此必须完成限时请求和本地原子替换。
        withContext(NonCancellable) {
            try {
                val fresh = exchange(Credentials(deviceId = vault.deviceId(), refreshToken = current.refreshToken))
                check(fresh.sessionId == current.sessionId && fresh.user.id == current.user.id)
                vault.save(fresh)
                fresh
            } catch (e: RequestFailure) {
                if (e.status == 401) vault.save(null)
                throw e
            }
        }
    }
}
