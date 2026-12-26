package com.local.pureime.data

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

object OfflineAssetExtractor {

    private const val ASSET_VERSION_TAG = "v1.0.37"
    private val fileLocks = ConcurrentHashMap<String, Any>()

    private fun lockFor(key: String): Any {
        return fileLocks.computeIfAbsent(key) { Any() }
    }

    fun ensureFile(
        context: Context,
        assetRelativePath: String,
        targetRelativePath: String,
        forceReextract: Boolean = false
    ): File {
        synchronized(lockFor(targetRelativePath)) {
            val outFile = File(context.filesDir, targetRelativePath)
            val marker = File(context.filesDir, "$targetRelativePath.$ASSET_VERSION_TAG.ready")
            if (!forceReextract && outFile.exists() && outFile.length() > 0L && marker.exists()) {
                return outFile
            }
            outFile.parentFile?.mkdirs()
            // 对大体积未压缩 .onnx 模型：若本地已有同字节长度文件，直接复用并更新版本标记，避免升级时额外占用双倍磁盘空间
            if (!forceReextract && targetRelativePath.endsWith(".onnx") && outFile.exists() && outFile.length() > 0L) {
                val assetSize = try {
                    context.assets.openFd(assetRelativePath).use { it.length }
                } catch (_: Exception) {
                    -1L
                }
                if (assetSize > 0L && outFile.length() == assetSize) {
                    marker.writeText("$ASSET_VERSION_TAG:$assetSize")
                    return outFile
                }
            }
            // 清理同目录遗留的临时文件，释放磁盘空间
            outFile.parentFile?.listFiles()?.forEach { f ->
                if (f.name.startsWith("${outFile.name}.") && f.name.endsWith(".tmp")) {
                    f.delete()
                }
            }
            if (forceReextract) {
                marker.delete()
                outFile.delete()
            }
            val tmpFile = File(context.filesDir, "$targetRelativePath.${Thread.currentThread().id}.tmp")
            var totalBytes = 0L
            try {
                context.assets.open(assetRelativePath).use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        val buf = ByteArray(128 * 1024)
                        var read = input.read(buf)
                        while (read > 0) {
                            output.write(buf, 0, read)
                            totalBytes += read
                            read = input.read(buf)
                        }
                        output.flush()
                    }
                }
                if (totalBytes <= 0L) {
                    tmpFile.delete()
                    throw IllegalStateException("Asset $assetRelativePath is empty")
                }
                if (outFile.exists()) outFile.delete()
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            }
            // 清理旧版本 ready 标记
            outFile.parentFile?.listFiles()?.forEach { f ->
                if (f.name.startsWith("${outFile.name}.") && f.name.endsWith(".ready") && f.name != marker.name) {
                    f.delete()
                }
            }
            marker.writeText("$ASSET_VERSION_TAG:$totalBytes")
            return outFile
        }
    }

    fun invalidate(context: Context, targetRelativePath: String) {
        synchronized(lockFor(targetRelativePath)) {
            File(context.filesDir, "$targetRelativePath.$ASSET_VERSION_TAG.ready").delete()
            File(context.filesDir, targetRelativePath).delete()
        }
    }

    fun assetExists(context: Context, assetRelativePath: String): Boolean {
        return try {
            context.assets.open(assetRelativePath).close()
            true
        } catch (_: Exception) {
            false
        }
    }
}
