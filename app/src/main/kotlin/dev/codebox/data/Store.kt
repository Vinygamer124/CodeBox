package dev.codebox.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-256-GCM using a key that never leaves the Android Keystore. */
object Secure {
    private const val ALIAS = "codebox_token_key"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    fun encrypt(plain: String): String {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(c.iv + ct, Base64.NO_WRAP)
    }

    fun decrypt(data: String): String? = try {
        val b = Base64.decode(data, Base64.NO_WRAP)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
        String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}

class Store(ctx: Context) {
    private val sp = ctx.getSharedPreferences("codebox", Context.MODE_PRIVATE)

    var token: String?
        get() = sp.getString("token", null)?.let { Secure.decrypt(it) }
        set(v) {
            sp.edit().apply { if (v == null) remove("token") else putString("token", Secure.encrypt(v)) }.apply()
        }

    var login: String
        get() = sp.getString("login", "") ?: ""
        set(v) { sp.edit().putString("login", v).apply() }

    /** login -> {t: encrypted token, n: git name, e: git email} */
    private fun accountsJson() = org.json.JSONObject(sp.getString("accounts", "{}") ?: "{}")

    fun accounts(): List<String> =
        (accountsJson().keys().asSequence().toList() + listOf(login).filter { it.isNotBlank() && token != null })
            .distinct().sorted()

    /** Remembers the active account so it can be switched back to. */
    fun saveActive() {
        val raw = sp.getString("token", null) ?: return
        if (login.isBlank()) return
        val o = accountsJson().put(login, org.json.JSONObject().put("t", raw).put("n", gitName).put("e", gitEmail))
        sp.edit().putString("accounts", o.toString()).apply()
    }

    fun activate(name: String): Boolean {
        val a = accountsJson().optJSONObject(name) ?: return false
        sp.edit().putString("token", a.getString("t")).putString("login", name)
            .putString("gitName", a.optString("n")).putString("gitEmail", a.optString("e")).apply()
        return true
    }

    fun removeAccount(name: String) {
        val o = accountsJson()
        o.remove(name)
        sp.edit().putString("accounts", o.toString()).apply()
    }

    var gitName: String
        get() = sp.getString("gitName", "") ?: ""
        set(v) { sp.edit().putString("gitName", v).apply() }

    var gitEmail: String
        get() = sp.getString("gitEmail", "") ?: ""
        set(v) { sp.edit().putString("gitEmail", v).apply() }

    var lastRepo: String
        get() = sp.getString("lastRepo", "") ?: ""
        set(v) { sp.edit().putString("lastRepo", v).apply() }

    /** true = repositories live in shared storage (/sdcard/CodeBox/repos) so Termux can see them. */
    var shared: Boolean
        get() = sp.getBoolean("shared", false)
        set(v) { sp.edit().putBoolean("shared", v).apply() }

    /** JSON copy of the GitHub repository list, shown instantly at start-up while the fresh list loads. */
    var remoteCache: String
        get() = sp.getString("remoteCache", "") ?: ""
        set(v) { sp.edit().putString("remoteCache", v).apply() }

    var termuxMode: Boolean
        get() = sp.getBoolean("termuxMode", false)
        set(v) { sp.edit().putBoolean("termuxMode", v).apply() }

    /** true from app start until the first screen has been up for a few seconds - detects a crash loop. */
    var launching: Boolean
        get() = sp.getBoolean("launching", false)
        set(v) { sp.edit().putBoolean("launching", v).commit() } // commit(): must hit the disk before a crash
}
