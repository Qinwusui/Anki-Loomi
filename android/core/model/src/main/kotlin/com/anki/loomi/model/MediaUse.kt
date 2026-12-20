package com.anki.loomi.model

import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * 进程内文件借用表。读写先登记，常规清理只处理空闲文件。
 * 撤回优先级更高，作废尚未发布的写入。锁内只操作登记表或单个目录项，不等待网络或复制。
 */
object MediaUse {
    private val active = mutableMapOf<File, MutableSet<Lease>>()
    private val valid = Regex("[A-Za-z0-9_-]{1,128}")

    private class Lease(val file: File) : Closeable {
        var revoked = false
        override fun close(): Unit = synchronized(active) {
            val leases = active[file] ?: return
            leases.remove(this)
            if (leases.isEmpty()) active.remove(file)
        }
    }

    private fun borrow(file: File): Lease = synchronized(active) {
        Lease(file).also { active.getOrPut(file) { mutableSetOf() }.add(it) }
    }

    /** 展示、识别、导出期间持有，结束时 close。不阻止隐私撤回。 */
    fun pin(file: File): Closeable = borrow(file)

    /** 仅按路径结构定位缓存根目录，允许系统将 /data/user/0 映射到 /data/data。 */
    fun cacheRoot(file: File): File? {
        val owner = file.parentFile?.parentFile?.parentFile ?: return null
        if (owner.name == "session-media") return owner.parentFile
        val downloads = owner.parentFile
        return if (downloads?.name == "media-downloads") downloads.parentFile else null
    }

    /** 缓存根以下任何一层符号链接都不能绕过账号、配对或类型边界。 */
    fun direct(file: File): Boolean {
        val root = cacheRoot(file) ?: return file.canonicalFile == file.absoluteFile.normalize()
        return file.canonicalFile == root.canonicalFile.resolve(file.relativeTo(root))
    }

    /** 仅对明确的缓存原件更新使用时间，不读写导出副本、模型和草稿。调用方切到 IO。 */
    fun touch(file: File): Unit {
        if (file.isFile && !Files.isSymbolicLink(file.toPath())) {
            file.setLastModified(System.currentTimeMillis())
        }
    }

    /** 删除与登记互斥，已在使用时返回 false。 */
    fun whenIdle(file: File, action: () -> Boolean): Boolean = synchronized(active) {
        file !in active && action()
    }

    /** 与发布共用临界区，撤回后旧下载即使已经完成也不得落盘。 */
    fun revoke(file: File): Boolean = synchronized(active) {
        active[file]?.forEach { it.revoked = true }
        !file.exists() || file.delete()
    }

    /** 登出与解除配对撤销整个分区的在途写入；实际递归删除由既有隐私清理负责。 */
    fun invalidate(root: File): Unit = synchronized(active) {
        for ((file, leases) in active) if (file.startsWith(root)) leases.forEach { it.revoked = true }
    }

    /**
     * [fetch] 为空时只读本机。成功后才在同目录原子发布，取消或失败不得留下半件。
     * 调用方负责在 [fetch] 返回前复核登录、配对与来源。
     */
    suspend fun cached(dir: File, id: String, refresh: Boolean = false, fetch: (suspend (File) -> Unit)?): File? {
        require(valid.matches(id))
        val file = File(dir, "$id.bin")
        return borrow(file).use { lease ->
            require(direct(file))
            if (!refresh && file.isFile && file.length() > 0) {
                touch(file)
                return@use file
            }
            if (fetch == null) return@use null
            dir.mkdirs()
            val staging = File.createTempFile("media-", ".part", dir)
            try {
                fetch(staging)
                currentCoroutineContext().ensureActive()
                require(staging.length() > 0)
                synchronized(active) {
                    check(!lease.revoked)
                    Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
                }
                file
            } finally {
                staging.delete()
            }
        }
    }
}
