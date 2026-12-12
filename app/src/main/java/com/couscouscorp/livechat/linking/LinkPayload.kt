package com.couscouscorp.livechat.linking

import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Contenu d'un lien /link une fois déchiffré (équivalent de LinkData en C# / iOS). */
data class LinkData(
    val userId: String,
    val guildIds: List<String>,
    val botToken: String,
    val nonce: String,
    val expiresAt: Long,
    val version: Int
)

/** Erreur de lien, avec message lisible identique à la version PC / iOS. */
class LinkException(val kind: Kind) : Exception(kind.message) {
    enum class Kind(val message: String) {
        FORMAT("Format de lien invalide."),
        DECODE("Décodage du lien impossible."),
        TRUNCATED("Lien tronqué."),
        BAD_SIGNATURE("Signature invalide (lien modifié, falsifié ou d'une autre version)."),
        EXPIRED("Lien expiré (valable 10 minutes). Relance /link dans Discord."),
        MISSING_USER("User ID manquant ou invalide dans le lien."),
        MISSING_TOKEN("Token bot manquant ou invalide dans le lien."),
        NO_GUILD("Aucun serveur dans le lien."),
        BAD_JSON("Contenu du lien illisible."),
        LEGACY("Ce lien vient d'une trop vieille version. Relance /link après mise à jour de l'hôte.")
    }
}

/** Base64 « URL-safe » sans padding, exactement comme B64Url en C# / Python / iOS. */
object B64Url {
    fun decode(s: String): ByteArray? {
        var t = s.replace('-', '+').replace('_', '/')
        when (t.length % 4) {
            2 -> t += "=="
            3 -> t += "="
        }
        return try {
            android.util.Base64.decode(t, android.util.Base64.DEFAULT)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Déchiffrement d'un lien /link (v2, AES-256-GCM). Port 1:1 de LinkPayload.cs / LinkPayload.swift.
 *
 * La clé AES est dérivée (HKDF-SHA256) du même matériau réparti que dans les binaires PC et l'app iOS,
 * pour que l'app Android accepte EXACTEMENT les mêmes liens que le Launcher Windows.
 */
object LinkPayload {
    private const val V2_PREFIX = "L2"
    private val AAD = "LCv2".toByteArray(Charsets.UTF_8)

    private fun deriveKey(): ByteArray {
        val p1 = intArrayOf(0x2B, 0xE1, 0x77, 0x0C, 0x9A, 0x45, 0xD3, 0x18, 0x6E, 0xB2, 0x01, 0xF7, 0x3C, 0x88, 0x54, 0xA9)
        val p2 = intArrayOf(0x71, 0x0D, 0xC6, 0x3F, 0xE8, 0x92, 0x24, 0x5B, 0xAF, 0x13, 0x7D, 0xC0, 0x46, 0xF9, 0x8E, 0x22)
        val ikm = ByteArray(32)
        for (i in 0 until 16) {
            ikm[i] = (p1[i] xor p2[15 - i]).toByte()
            ikm[16 + i] = ((p2[i] + p1[i]) and 0xFF).toByte()   // addition qui déborde (byte)
        }
        return hkdfSha256(
            ikm = ikm,
            salt = "livechat-link-v2".toByteArray(Charsets.UTF_8),
            info = "aes-256-gcm".toByteArray(Charsets.UTF_8),
            length = 32
        )
    }

    /** HKDF-SHA256 (RFC 5869), extract + expand. */
    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray, length: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        // extract
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        // expand
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        val out = ByteArray(length)
        var t = ByteArray(0)
        var pos = 0
        var counter = 1
        while (pos < length) {
            mac.reset()
            mac.update(t)
            mac.update(info)
            mac.update(counter.toByte())
            t = mac.doFinal()
            val n = minOf(t.size, length - pos)
            System.arraycopy(t, 0, out, pos, n)
            pos += n
            counter++
        }
        return out
    }

    /** Extrait la partie utile : URL open.html#..., livechat://link/..., ou payload brut collé. */
    fun extract(raw: String): String? {
        var a = raw.trim().trim('"', '\'')
        a = try { java.net.URLDecoder.decode(a, "UTF-8") } catch (e: Exception) { a }
        val hash = a.indexOf('#')
        if (hash >= 0) a = a.substring(hash + 1)
        for (prefix in listOf("livechat://link/", "livechat:link/", "livechat://")) {
            if (a.lowercase().startsWith(prefix)) {
                a = a.substring(prefix.length)
                break
            }
        }
        a = a.trim('/')
        return if (a.contains(".") && a.length > 40) a else null
    }

    /** Vérifie et décode un lien. Lève LinkException avec un message lisible. */
    @Throws(LinkException::class)
    fun parse(payloadRaw: String): LinkData {
        val payload = payloadRaw.trim()
        val dot = payload.indexOf('.')
        if (dot <= 0 || dot >= payload.length - 1) throw LinkException(LinkException.Kind.FORMAT)
        val left = payload.substring(0, dot)
        val right = payload.substring(dot + 1)
        if (!left.startsWith(V2_PREFIX)) throw LinkException(LinkException.Kind.LEGACY)

        val data = parseV2(left.substring(V2_PREFIX.length), right)

        val now = System.currentTimeMillis() / 1000L
        if (data.expiresAt > 0 && now > data.expiresAt) throw LinkException(LinkException.Kind.EXPIRED)
        if (data.userId.isEmpty() || !data.userId.all { it.isDigit() }) throw LinkException(LinkException.Kind.MISSING_USER)
        if (!SecretStore.looksLikeToken(data.botToken)) throw LinkException(LinkException.Kind.MISSING_TOKEN)
        if (data.guildIds.isEmpty()) throw LinkException(LinkException.Kind.NO_GUILD)
        return data
    }

    private fun parseV2(bodyB64: String, tagB64: String): LinkData {
        val body = B64Url.decode(bodyB64) ?: throw LinkException(LinkException.Kind.DECODE)
        val tag = B64Url.decode(tagB64) ?: throw LinkException(LinkException.Kind.DECODE)
        if (body.size < 13 || tag.size != 16) throw LinkException(LinkException.Kind.TRUNCATED)

        val nonce = body.copyOfRange(0, 12)
        val cipher = body.copyOfRange(12, body.size)

        val plain: ByteArray = try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(deriveKey(), "AES"), GCMParameterSpec(128, nonce))
            c.updateAAD(AAD)
            c.doFinal(cipher + tag)   // Java attend ciphertext||tag
        } catch (e: Exception) {
            throw LinkException(LinkException.Kind.BAD_SIGNATURE)
        }

        val obj: JSONObject = try {
            JSONObject(String(plain, Charsets.UTF_8))
        } catch (e: Exception) {
            throw LinkException(LinkException.Kind.BAD_JSON)
        }
        val u = obj.optString("u", "")
        val guilds = mutableListOf<String>()
        obj.optJSONArray("g")?.let { arr ->
            for (i in 0 until arr.length()) {
                val g = arr.optString(i, "")
                if (isSnowflake(g)) guilds.add(g)
            }
        }
        val t = SecretStore.normalizeToken(obj.optString("t", ""))
        val n = obj.optString("n", "")
        val exp = obj.optLong("exp", 0L)
        return LinkData(userId = u, guildIds = guilds, botToken = t, nonce = n, expiresAt = exp, version = 2)
    }

    fun isSnowflake(s: String): Boolean = s.length in 15..21 && s.all { it.isDigit() }
}
