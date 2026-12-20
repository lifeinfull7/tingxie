package com.local.pureime.data

import android.content.Context
import java.io.File
import java.io.FileOutputStream

object OfflineAssetExtractor {

    private const val ASSET_VERSION_TAG = "v2.0.0"

    fun ensureFile(context: Context, assetRelativePath: String, targetRelativePath: String): File {
        val outFile = File(context.filesDir, targetRelativePath)
        val marker = File(context.filesDir, "$targetRelativePath.$ASSET_VERSION_TAG.ready")
        if (outFile.exists() && outFile.length() > 0L && marker.exists()) {
            return outFile
        }
        outFile.parentFile?.mkdirs()
        val tmpFile = File(context.filesDir, "$targetRelativePath.tmp")
        context.assets.open(assetRelativePath).use { input ->
            FileOutputStream(tmpFile).use { output ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    output.write(buf, 0, read)
                }
                output.flush()
            }
        }
        if (outFile.exists()) outFile.delete()
        if (!tmpFile.renameTo(outFile)) {
            tmpFile.copyTo(outFile, overwrite = true)
            tmpFile.delete()
        }
        marker.writeText(ASSET_VERSION_TAG)
        return outFile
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
