package com.anki.loomi.update

import java.io.File

/** 隔离动态补丁框架。已运行、待重启和已失败的版本均以当前基线为准。 */
internal interface PatchEngine {
    val running: Long
    val staged: Long
    val failed: Long

    /** 回调可能丢失，撤回决策必须包含尚在合成中的编号。 */
    val merging: Long get() = 0L
    suspend fun recover(): Unit = Unit
    suspend fun blockWithdrawn(numbers: Set<Long>, baseRemoved: Boolean): Unit = Unit

    /** 等待合成结果，成功后由实现持久化 staged。 */
    suspend fun merge(file: File, version: Long): Boolean

    /** 移除磁盘上的补丁，已加载代码在下一次进程启动时恢复到基线。 */
    suspend fun revoke(): Unit
}

/** 页面只根据阶段展示操作，不依赖网络或加载器。 */
internal enum class UpdatePhase {
    IDLE, CHECKING, CURRENT, AVAILABLE, DOWNLOADING, VERIFYING, INSTALL, MERGING, RESTART, ERROR
}

/** 补丁完成后的重启策略。 */
internal enum class PatchMode { SILENT, PROMPT, FORCE }

/** 进度单位为字节，剩余秒数为 -1 时暂时不能估算。通话期间只隐藏交互。 */
internal data class UpdateState(
    val phase: UpdatePhase = UpdatePhase.IDLE,
    val version: Long = 0,
    val versionName: String = "",
    val patchVersion: Long = 0,
    val mode: PatchMode = PatchMode.SILENT,
    val changelog: String = "",
    val total: Long = 0,
    val downloaded: Long = 0,
    val bytesPerSecond: Long = 0,
    val remainingSeconds: Long = -1,
    val mandatory: Boolean = false,
    val metered: Boolean = false,
    val message: String = "",
    val visible: Boolean = false,
)
