package com.anki.loomi.finance

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.hasGender
import com.anki.loomi.network.Api
import com.anki.loomi.sync.LoomiWorker
import com.anki.loomi.sync.Sync
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.component.inject

/** 仅在已登录且同步层确认配对仍可写时打开归档。 */
internal class LocalCycleStore(private val sync: Sync, private val api: Api) : CycleStore {
    override suspend fun current(): CycleOwner? {
        val login = api.sessions.first() ?: return null
        val member = sync.member.value
        if (!login.user.hasGender || login.user.id != member.uid || !member.writable ||
            member.pair.id.isBlank() || login.sessionId.isBlank()) return null
        return CycleOwner(member, login.sessionId)
    }

    override suspend fun read(key: String): String? = sync.archive().read(key, "recurring")

    override suspend fun write(row: Snapshot): Unit = sync.saveBillImports(row.owner, listOf(row))

    override suspend fun post(owner: CycleOwner, input: TransactionInput): Transaction =
        api.importTransaction(owner.session, input)
}

/** 无网络约束、无输入参数。由系统持久化唯一任务，设备重启后无需开机广播。 */
internal fun scheduleCycles(context: Context): Unit {
    WorkManager.getInstance(context).enqueueUniquePeriodicWork("loomi.recurring", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<CycleWorker>(6, TimeUnit.HOURS).build())
}

/** 先恢复登录、后恢复配对时，等待当前账号真正具备写权限。 */
internal suspend fun awaitCyclePair(members: Flow<Membership>, uid: String): String? =
    withTimeoutOrNull(5_000) {
        members.first { it.uid == uid && it.writable && it.pair.id.isNotBlank() }.key
    }

/** 冷启动短暂等待已有同步进程提供身份，不主动联网或猜测所属配对。 */
internal class CycleWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    private val repository: CycleRepository by inject()

    override suspend fun execute(): Unit {
        val uid = api.sessions.first()?.user?.id ?: return
        val key = awaitCyclePair(sync.member, uid) ?: return
        repository.check(key)
    }
}
