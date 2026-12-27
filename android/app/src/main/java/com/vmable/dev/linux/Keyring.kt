package com.vmable.dev.linux

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The password of Ubuntu's keyring, where Chrome and others keep theirs. On a PC the login opens it. Nobody logs in here, so
 * each program would ask for a password of its own. Instead there is a random one that nobody needs to know: it is kept
 * encrypted with a key that never leaves the device's key store, and goes to Ubuntu when the desktop starts
 * (vmable-session).
 */
object Keyring {
    private const val STORE = "AndroidKeyStore"
    private const val KEY = "ubuntu-keyring"
    private const val CIPHER = "AES/GCM/NoPadding"

    @Synchronized fun password(context: Context): String {
        val prefs = context.getSharedPreferences("ubuntu", Context.MODE_PRIVATE)
        prefs.getString("keyring", null)?.let { return open(it) }
        val fresh = ByteArray(32).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        prefs.edit().putString("keyring", seal(fresh)).apply()
        return fresh
    }

    private fun key(): SecretKey {
        KeyStore.getInstance(STORE).apply { load(null) }.getKey(KEY, null)?.let { return it as SecretKey }
        val spec = KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setKeySize(256).build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    /** "IV:text", both in Base64. */
    private fun seal(text: String): String {
        val c = Cipher.getInstance(CIPHER).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return listOf(c.iv, c.doFinal(text.toByteArray())).joinToString(":") { Base64.encodeToString(it, Base64.NO_WRAP) }
    }

    private fun open(sealed: String): String {
        val (iv, text) = sealed.split(':').map { Base64.decode(it, Base64.NO_WRAP) }
        return String(Cipher.getInstance(CIPHER).apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }.doFinal(text))
    }
}
