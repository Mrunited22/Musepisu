package com.mrunited.musepisu.data

import android.util.Base64
import org.json.JSONObject
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Enkripsi file Export Sync dengan password user.
 *
 * File lama (plaintext) berisi cookie login + password SSH apa adanya,
 * jadi siapa pun yang dapat file itu bisa masuk akun tanpa password.
 * Format baru: JSON pembungkus berisi salt/iv/ciphertext base64,
 * plaintext di dalamnya sama seperti export lama ditambah netSettings.
 *
 * Onepisu dan Musepisu menerima KEDUA nama format saat import, jadi
 * file export dari satu app bisa diimport ke app satunya.
 * Password tidak pernah disimpan dan tidak pernah di-log.
 */
object SyncCrypto {

    const val FORMAT_ONEPISU = "onepisu-sync-encrypted"
    const val FORMAT_MUSEPISU = "musepisu-sync-encrypted"

    private const val ITERATIONS = 120_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val KEY_BITS = 256
    private const val GCM_TAG_BITS = 128

    fun isEncrypted(raw: String): Boolean {
        return try {
            val format = JSONObject(raw.trim()).optString("format", "")
            format == FORMAT_ONEPISU || format == FORMAT_MUSEPISU
        } catch (_: Exception) {
            false
        }
    }

    fun encrypt(plaintext: String, password: String, formatName: String): String {
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { random.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { random.nextBytes(it) }
        val key = deriveKey(password, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return JSONObject().apply {
            put("format", formatName)
            put("version", 2)
            put("kdf", "PBKDF2WithHmacSHA256")
            put("iterations", ITERATIONS)
            put("salt", Base64.encodeToString(salt, Base64.NO_WRAP))
            put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            put("data", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
        }.toString(2)
    }

    /**
     * Lempar IllegalArgumentException bila password salah / file rusak.
     * Pesan exception sengaja umum, tidak membocorkan isi file.
     */
    fun decrypt(raw: String, password: String): String {
        try {
            val root = JSONObject(raw.trim())
            val format = root.optString("format", "")
            require(format == FORMAT_ONEPISU || format == FORMAT_MUSEPISU) { "format tidak dikenal" }
            val iterations = root.optInt("iterations", ITERATIONS)
            require(iterations in 10_000..2_000_000) { "iterasi tidak valid" }
            val salt = Base64.decode(root.getString("salt"), Base64.DEFAULT)
            val iv = Base64.decode(root.getString("iv"), Base64.DEFAULT)
            val ciphertext = Base64.decode(root.getString("data"), Base64.DEFAULT)
            require(salt.isNotEmpty() && iv.isNotEmpty() && ciphertext.isNotEmpty()) { "file tidak lengkap" }
            val key = deriveKey(password, salt, iterations)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
        } catch (e: Exception) {
            throw IllegalArgumentException("Password salah atau file rusak", e)
        }
    }

    private fun deriveKey(password: String, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS)
        try {
            val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return SecretKeySpec(bytes, "AES")
        } finally {
            spec.clearPassword()
        }
    }
}
