package com.gnss.ntrip.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class SecretDecryptResult(
    val plaintext: String,
    val wasPlaintext: Boolean,
    val failed: Boolean = false
)

/**
 * Krypterar och dekrypterar känsliga inställningar (t.ex. lösenord) med AES-256-GCM
 * och en enhetsbunden nyckel i Android Keystore som inte kan exporteras från enheten.
 *
 * Lagringsformat: "enc:v1:<Base64(12-byte IV || chiffertext || 16-byte GCM-tag)>"
 */
object SecretBox {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "gnss_ntrip_secrets_aes_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128
    private const val IV_LENGTH_BYTES = 12
    const val PREFIX_V1 = "enc:v1:"

    private val keyLock = Any()

    fun isEncrypted(stored: String): Boolean = stored.startsWith(PREFIX_V1)

    /**
     * Krypterar en lösenordssträng med enhetens Android Keystore-nyckel.
     * Tom sträng sparas som tom sträng.
     */
    fun encrypt(plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        val key = getOrCreateKeystoreKey()
        return encryptWithKey(key, plaintext)
    }

    /**
     * Dekrypterar en lagrad sträng.
     * - Tom sträng -> tom sträng.
     * - Saknar "enc:v1:"-prefix -> äldre okrypterat lösenord (wasPlaintext = true) för automatisk migrering.
     * - Korrupt eller nyckel saknas -> failed = true och tom sträng (kraschar aldrig appen).
     */
    fun decrypt(stored: String): SecretDecryptResult {
        if (stored.isEmpty()) {
            return SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = false)
        }
        if (!isEncrypted(stored)) {
            return SecretDecryptResult(plaintext = stored, wasPlaintext = true, failed = false)
        }
        return try {
            val key = getExistingKeystoreKey()
                ?: return SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = true)
            decryptWithKey(key, stored)
        } catch (_: Exception) {
            SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = true)
        }
    }

    /**
     * Ren AES-256-GCM-kryptering med given SecretKey (används både av Keystore och JVM-enhetstester).
     * Låter Cipher/Keystore generera en ny slumpmässig 12-bytes IV vid varje anrop.
     */
    fun encryptWithKey(key: SecretKey, plaintext: String): String {
        if (plaintext.isEmpty()) return ""
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv != null && iv.size == IV_LENGTH_BYTES) {
            "Ogiltig GCM IV-längd: ${iv?.size}"
        }
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val combined = ByteArray(iv.size + ciphertext.size)
        System.arraycopy(iv, 0, combined, 0, iv.size)
        System.arraycopy(ciphertext, 0, combined, iv.size, ciphertext.size)
        return PREFIX_V1 + Base64.getEncoder().encodeToString(combined)
    }

    /**
     * Ren AES-256-GCM-dekryptering med given SecretKey.
     */
    fun decryptWithKey(key: SecretKey, stored: String): SecretDecryptResult {
        if (stored.isEmpty()) {
            return SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = false)
        }
        if (!isEncrypted(stored)) {
            return SecretDecryptResult(plaintext = stored, wasPlaintext = true, failed = false)
        }
        return try {
            val payload = Base64.getDecoder().decode(stored.removePrefix(PREFIX_V1))
            if (payload.size <= IV_LENGTH_BYTES + (GCM_TAG_BITS / 8)) {
                return SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = true)
            }
            val iv = payload.copyOfRange(0, IV_LENGTH_BYTES)
            val ciphertext = payload.copyOfRange(IV_LENGTH_BYTES, payload.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            val plainBytes = cipher.doFinal(ciphertext)
            SecretDecryptResult(
                plaintext = String(plainBytes, Charsets.UTF_8),
                wasPlaintext = false,
                failed = false
            )
        } catch (_: Exception) {
            SecretDecryptResult(plaintext = "", wasPlaintext = false, failed = true)
        }
    }

    private fun getExistingKeystoreKey(): SecretKey? {
        synchronized(keyLock) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val entry = keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry
            return entry?.secretKey
        }
    }

    private fun getOrCreateKeystoreKey(): SecretKey {
        synchronized(keyLock) {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            val existing = (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
            if (existing != null) {
                return existing
            }
            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
            keyGenerator.init(spec)
            return keyGenerator.generateKey()
        }
    }
}
