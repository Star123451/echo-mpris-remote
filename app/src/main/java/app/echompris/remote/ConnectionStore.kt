package app.echompris.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class Connection(val url: HttpUrl, val token: String) {
    companion object {
        fun parse(urlText: String, tokenText: String): Connection {
            val url = urlText.trim().toHttpUrlOrNull()
            require(url != null && url.isHttps && url.host.endsWith(".ts.net") &&
                url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" &&
                url.query == null && url.fragment == null
            ) { "Enter the Tailscale HTTPS URL, including its port if shown." }
            val token = tokenText.trim()
            require(token.matches(Regex("[A-Za-z0-9_-]{26,128}"))) {
                "Enter the pairing token from your Linux desktop."
            }
            return Connection(url, token)
        }
    }
}

internal class ConnectionStore(context: Context) {
    private val prefs = context.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    private val alias = "echo.music.remote.pairing"

    fun load(): Connection? {
        val url = prefs.getString("url", null) ?: return null
        val iv = prefs.getString("iv", null) ?: return null
        val secret = prefs.getString("token", null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.updateAAD(url.toByteArray(Charsets.UTF_8))
            Connection.parse(url, String(cipher.doFinal(Base64.decode(secret, Base64.NO_WRAP)), Charsets.UTF_8))
        }.getOrNull()
    }

    fun save(connection: Connection) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val url = connection.url.toString()
        cipher.updateAAD(url.toByteArray(Charsets.UTF_8))
        val secret = cipher.doFinal(connection.token.toByteArray(Charsets.UTF_8))
        prefs.edit()
            .putString("url", url)
            .putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("token", Base64.encodeToString(secret, Base64.NO_WRAP))
            .apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }
}
