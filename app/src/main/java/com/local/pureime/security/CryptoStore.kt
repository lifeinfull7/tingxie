package com.local.pureime.security

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object CryptoStore {

    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "pure_ime_aes256_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private const val FILE_PHRASES = "private_phrases.enc"
    private const val FILE_BLACKLIST = "sensitive_blacklist.enc"

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    private fun encryptAndWrite(context: Context, fileName: String, plainText: String) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val encrypted = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))

        val payload = ByteArray(1 + iv.size + encrypted.size)
        payload[0] = iv.size.toByte()
        System.arraycopy(iv, 0, payload, 1, iv.size)
        System.arraycopy(encrypted, 0, payload, 1 + iv.size, encrypted.size)

        val target = File(context.filesDir, fileName)
        val tmp = File(context.filesDir, "$fileName.tmp")
        tmp.writeBytes(payload)
        if (!tmp.renameTo(target)) {
            target.writeBytes(payload)
            tmp.delete()
        }
    }

    private fun readAndDecrypt(context: Context, fileName: String): String? {
        val file = File(context.filesDir, fileName)
        if (!file.exists()) return null
        return try {
            val payload = file.readBytes()
            if (payload.size < 3) return null
            val ivLen = payload[0].toInt() and 0xFF
            if (payload.size <= 1 + ivLen) return null
            val iv = payload.copyOfRange(1, 1 + ivLen)
            val cipherText = payload.copyOfRange(1 + ivLen, payload.size)

            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(cipherText), Charsets.UTF_8)
        } catch (_: Exception) {
            null
        }
    }

    fun loadPhrases(context: Context): MutableList<String> {
        val json = readAndDecrypt(context, FILE_PHRASES) ?: return mutableListOf()
        return try {
            val arr = JSONArray(json)
            MutableList(arr.length()) { i -> arr.optString(i, "") }
                .filter { it.isNotEmpty() }
                .toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun savePhrases(context: Context, phrases: List<String>) {
        val arr = JSONArray()
        phrases.filter { it.isNotEmpty() }.forEach { arr.put(it) }
        encryptAndWrite(context, FILE_PHRASES, arr.toString())
    }

    fun loadBlacklist(context: Context): Set<String> {
        val json = readAndDecrypt(context, FILE_BLACKLIST)
            ?: return SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES
        return try {
            val arr = JSONArray(json)
            val result = LinkedHashSet<String>()
            for (i in 0 until arr.length()) {
                val pkg = arr.optString(i, "").trim()
                if (pkg.isNotEmpty()) result.add(pkg)
            }
            result
        } catch (_: Exception) {
            SensitiveDetector.DEFAULT_SENSITIVE_PACKAGES
        }
    }

    fun saveBlacklist(context: Context, packages: Collection<String>) {
        val arr = JSONArray()
        packages.map { it.trim() }.filter { it.isNotEmpty() }.distinct().forEach { arr.put(it) }
        encryptAndWrite(context, FILE_BLACKLIST, arr.toString())
    }
}
