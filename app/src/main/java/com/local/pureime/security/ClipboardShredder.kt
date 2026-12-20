package com.local.pureime.security

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle

object ClipboardShredder {

    private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"

    fun shred(context: Context): Boolean {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return false
        return try {
            val blankClip = ClipData.newPlainText("", "")
            blankClip.description.extras = PersistableBundle().apply {
                putBoolean(EXTRA_IS_SENSITIVE, true)
            }
            cm.setPrimaryClip(blankClip)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                cm.clearPrimaryClip()
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
