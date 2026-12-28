package com.monroeworld.dirduo.vault

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class VaultManager(private val context: Context) {
    private val prefs = context.getSharedPreferences("vault", Context.MODE_PRIVATE)
    val dir = File(Environment.getExternalStorageDirectory(), "DirDuo Vault")
    val open = MutableStateFlow<Vault?>(null)

    fun create(p: CharArray) { open.value = Vault.create(dir, p) }
    fun unlock(p: CharArray) { open.value = Vault.unlock(dir, p) }

    fun lock() {
        open.value = null
        // Files opened in another app were decrypted into the cache.
        File(context.cacheDir, "open").deleteRecursively()
    }

    val fingerprintReady get() = Build.VERSION.SDK_INT >= 28 && prefs.contains("sealed") && Vault.exists(dir)

    fun forgetFingerprint() {
        prefs.edit().clear().apply()
        runCatching { store().deleteEntry(ALIAS) }
    }

    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    /** This key only works right after a fingerprint match, and stops working if new fingerprints are added. */
    private fun newKey(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
        init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true).setInvalidatedByBiometricEnrollment(true).build())
    }.generateKey()

    fun enableFingerprint(activity: Activity, done: (String?) -> Unit) {
        val v = open.value ?: return
        val c = try { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, newKey()) } }
        catch (e: Exception) { return done("Set up a fingerprint in Android's settings first") }
        prompt(activity, c, "Use fingerprint for the vault", done) {
            val m = v.masterCopy()
            prefs.edit().putString("sealed", Base64.encodeToString(it.iv + it.doFinal(m), Base64.NO_WRAP)).apply()
            m.fill(0)
        }
    }

    fun unlockWithFingerprint(activity: Activity, done: (String?) -> Unit) {
        val b = Base64.decode(prefs.getString("sealed", ""), Base64.NO_WRAP)
        val c = try { Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, store().getKey(ALIAS, null) as SecretKey, GCMParameterSpec(128, b, 0, 12)) } }
        catch (e: KeyPermanentlyInvalidatedException) { forgetFingerprint(); return done("Fingerprints on this device changed. Use the password, then turn fingerprint back on.") }
        catch (e: Exception) { forgetFingerprint(); return done("Fingerprint unlock isn't available. Use the password.") }
        prompt(activity, c, "Unlock the vault", done) { open.value = Vault.fromMaster(dir, it.doFinal(b, 12, b.size - 12)) }
    }

    private fun prompt(activity: Activity, cipher: Cipher, title: String, done: (String?) -> Unit, use: (Cipher) -> Unit) {
        if (Build.VERSION.SDK_INT < 28) return done("Fingerprint unlock needs Android 9 or later")
        BiometricPrompt.Builder(activity).setTitle(title).setNegativeButton("Cancel", activity.mainExecutor) { _, _ -> done(null) }.build()
            .authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) =
                    try { use(r.cryptoObject!!.cipher!!); done(null) } catch (e: Exception) { done("That didn't work. Use the password.") }
                override fun onAuthenticationError(code: Int, m: CharSequence) = done(m.toString())
            })
    }

    private companion object { const val ALIAS = "dirduo-vault" }
}
