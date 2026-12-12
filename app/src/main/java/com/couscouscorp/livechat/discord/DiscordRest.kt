package com.couscouscorp.livechat.discord

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Petit client REST Discord (suffisant pour lire les salons dump sans gateway).
 * Équivalent de DiscordRest.cs / .swift : un bot peut lire par REST même sans être « hôte ».
 */
class DiscordRest(private val token: String) {
    private val base = "https://discord.com/api/v10"

    class RestException(val code: Int, msg: String) : Exception(msg)

    /** GET sur un chemin de l'API ; renvoie le JSON décodé (JSONObject/JSONArray) ou lève. */
    suspend fun get(path: String): Any = withContext(Dispatchers.IO) {
        getInternal(path, 0)
    }

    private fun getInternal(path: String, attempt: Int): Any {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 20_000
            setRequestProperty("Authorization", "Bot $token")
            setRequestProperty("User-Agent", "DiscordBot (https://github.com/Pandoch/livechat-android, 1.0)")
        }
        try {
            val code = conn.responseCode
            if (code == 429 && attempt < 3) {
                val retry = conn.getHeaderField("Retry-After")?.toDoubleOrNull() ?: 1.0
                Thread.sleep(((retry + 0.1) * 1000).toLong())
                return getInternal(path, attempt + 1)
            }
            if (code == 401 || code == 403) throw RestException(code, "unauthorized")
            if (code !in 200..299) throw RestException(code, "HTTP $code")
            val body = conn.inputStream.readAllText()
            return JSONTokener(body).nextValue()
        } finally {
            conn.disconnect()
        }
    }

    /** Vérifie que le token est valide et renvoie l'identité du bot (GET /users/@me). */
    suspend fun me(): JSONObject = get("/users/@me") as JSONObject

    /** Télécharge le contenu brut d'une URL (pièce jointe du salon dump). */
    suspend fun download(url: String): ByteArray = withContext(Dispatchers.IO) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 20_000
            readTimeout = 30_000
            instanceFollowRedirects = true
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw RestException(code, "HTTP $code")
            conn.inputStream.readAllBytes2()
        } finally {
            conn.disconnect()
        }
    }

    private fun java.io.InputStream.readAllText(): String = readAllBytes2().toString(Charsets.UTF_8)

    private fun java.io.InputStream.readAllBytes2(): ByteArray {
        val buf = ByteArrayOutputStream()
        val tmp = ByteArray(16 * 1024)
        while (true) {
            val n = read(tmp)
            if (n < 0) break
            buf.write(tmp, 0, n)
        }
        return buf.toByteArray()
    }
}
