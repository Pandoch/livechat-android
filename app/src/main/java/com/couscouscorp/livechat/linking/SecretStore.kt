package com.couscouscorp.livechat.linking

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Validation/normalisation du token + stockage CHIFFRÉ des comptes.
 *
 * Remplace le Keychain iOS / DPAPI Windows : la liste des comptes (donc le token du bot) est
 * chiffrée par une clé AES-256 générée dans l'**Android Keystore** (liée à l'appareil, non
 * exportable), puis rangée dans des SharedPreferences. Le token n'est jamais écrit en clair.
 */
object SecretStore {

    // ───────── token (port 1:1 de SecretStore.cs / .swift) ─────────

    /** Nettoie un token collé (guillemets, préfixe "Bot ", espaces). */
    fun normalizeToken(raw: String): String {
        var t = raw.trim().trim('"', '\'').trim()
        if (t.lowercase().startsWith("bot ")) t = t.substring(4).trim()
        return t
    }

    /** Un token valide : >= 50 caractères et exactement 2 points. */
    fun looksLikeToken(token: String): Boolean {
        val t = normalizeToken(token)
        return t.length >= 50 && t.count { it == '.' } == 2
    }

    // ───────── comptes (chiffrés via Keystore) ─────────

    private const val PREFS = "livechat.secure"
    private const val PREF_KEY = "accounts.v1"
    private const val KS_ALIAS = "livechat.accounts.key"
    private const val ANDROID_KS = "AndroidKeyStore"

    fun load(ctx: Context): List<Account> {
        val raw = decrypt(ctx, ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_KEY, null) ?: return emptyList())
            ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val g = o.optJSONArray("guildIds") ?: JSONArray()
                Account(
                    userId = o.optString("userId"),
                    botToken = o.optString("botToken"),
                    guildIds = (0 until g.length()).map { g.getString(it) },
                    label = o.optString("label", "Mon Livechat")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun save(ctx: Context, accounts: List<Account>) {
        val arr = JSONArray()
        for (a in accounts) {
            arr.put(JSONObject().apply {
                put("userId", a.userId)
                put("botToken", a.botToken)
                put("guildIds", JSONArray(a.guildIds))
                put("label", a.label)
            })
        }
        val enc = encrypt(ctx, arr.toString()) ?: return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_KEY, enc).apply()
    }

    /** Ajoute (ou remplace) un compte à partir d'un lien déchiffré. */
    fun upsert(ctx: Context, link: LinkData, label: String): Account {
        val accounts = load(ctx).toMutableList()
        val account = Account(link.userId, link.botToken, link.guildIds, label)
        accounts.removeAll { it.userId == account.userId && it.botToken == account.botToken }
        accounts.add(account)
        save(ctx, accounts)
        return account
    }

    fun remove(ctx: Context, account: Account) {
        val accounts = load(ctx).toMutableList()
        accounts.removeAll { it == account }
        save(ctx, accounts)
    }

    // ───────── chiffrement bas niveau (Keystore AES-GCM) ─────────

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KS).apply { load(null) }
        (ks.getEntry(KS_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KS)
        gen.init(
            KeyGenParameterSpec.Builder(KS_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }

    private fun encrypt(ctx: Context, plain: String): String? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, secretKey())
        val iv = c.iv
        val ct = c.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(iv.size + ct.size)
        System.arraycopy(iv, 0, out, 0, iv.size)
        System.arraycopy(ct, 0, out, iv.size, ct.size)
        Base64.encodeToString(out, Base64.NO_WRAP)
    } catch (e: Exception) {
        null
    }

    private fun decrypt(ctx: Context, b64: String): String? = try {
        val all = Base64.decode(b64, Base64.NO_WRAP)
        val iv = all.copyOfRange(0, 12)
        val ct = all.copyOfRange(12, all.size)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
        String(c.doFinal(ct), Charsets.UTF_8)
    } catch (e: Exception) {
        null
    }
}
