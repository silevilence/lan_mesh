package org.lanmesh.android

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

internal const val CACHE_WEEK = 7L * 24 * 60 * 60 * 1000
private val runDirectory = "attachments-" + UUID.randomUUID()
private val priorSession = Regex("attachments-[a-fA-F0-9-]{36}|mesh-[a-zA-Z0-9]{6}")
private val oldStaging = Regex("outgoing-[0-9]+[.]bin")

internal fun Context.attachmentCache(): File =
    File(cacheDir, runDirectory).apply { check(isDirectory || mkdirs() || isDirectory) { "无法创建文件缓存目录" } }

internal fun Context.cleanOldAttachmentSessions() {
    val cutoff = System.currentTimeMillis() - CACHE_WEEK
    for (entry in cacheDir.listFiles().orEmpty()) {
        if (entry.name == runDirectory || entry.lastModified() >= cutoff) continue
        if (oldStaging.matches(entry.name) && entry.isFile) entry.delete()
        if (!priorSession.matches(entry.name) || !entry.isDirectory) continue
        try {
            // The default visitor walks only this private tree and does not follow symlinks.
            Files.walkFileTree(entry.toPath(), object : SimpleFileVisitor<Path>() {
                override fun visitFile(path: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(path)
                    return FileVisitResult.CONTINUE
                }
                override fun postVisitDirectory(path: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(path)
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (_: IOException) { /* Retry on the next cleanup. */ }
    }
}
