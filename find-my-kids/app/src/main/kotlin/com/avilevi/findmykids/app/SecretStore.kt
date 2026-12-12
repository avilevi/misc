package com.avilevi.findmykids.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The account's tokens, sealed with an Android Keystore key. SharedPreferences holds
 * only IV+ciphertext; the key never leaves the keystore.
 */
class SecretStore(context: Context) {

    private val prefs = context.getSharedPreferences("fmk_secrets", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    fun saveSession(session: FmkApi.Session) {
        val json = JSONObject().apply {
            put("legacy", session.legacy ?: "")
            put("access", session.access ?: "")
            put("refresh", session.refresh ?: "")
            put("expiresAt", session.expiresAt)
            put("email", session.email ?: "")
            put("deviceUid", session.deviceUid ?: "")
        }.toString()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        val sealed = cipher.doFinal(json.toByteArray(Charsets.UTF_8))
        val packed = ByteArray(iv.size + sealed.size)
        iv.copyInto(packed)
        sealed.copyInto(packed, iv.size)
        prefs.edit().putString("session", Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    fun loadSession(): FmkApi.Session = runCatching {
        val packed = Base64.decode(prefs.getString("session", null) ?: return FmkApi.Session(), Base64.NO_WRAP)
        val iv = packed.copyOfRange(0, 12)
        val sealed = packed.copyOfRange(12, packed.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
        val json = JSONObject(String(cipher.doFinal(sealed), Charsets.UTF_8))
        FmkApi.Session(
            legacy = json.optString("legacy").ifEmpty { null },
            access = json.optString("access").ifEmpty { null },
            refresh = json.optString("refresh").ifEmpty { null },
            expiresAt = json.optLong("expiresAt"),
            email = json.optString("email").ifEmpty { null },
            deviceUid = json.optString("deviceUid").ifEmpty { null },
        )
    }.getOrDefault(FmkApi.Session())

    fun clear() {
        prefs.edit().remove("session").apply()
        runCatching {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(ALIAS)
        }
    }

    private companion object {
        const val ALIAS = "fmk-session"
    }
}
