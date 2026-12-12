package com.couscouscorp.livechat.discord

import com.couscouscorp.livechat.linking.Account
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Média prêt à afficher, transmis à l'overlay (équivalent de MediaEvent côté PC/iOS). */
data class MediaEvent(
    val id: String,
    val sender: String,
    val avatarUrl: String,
    val text: String,
    val mimeType: String,
    val fullscreen: Boolean,
    val noPseudo: Boolean,
    val duration: Double,
    val cutShort: Boolean,
    val mainUrl: String,
    val mainFileName: String,
    val backgroundUrl: String?,
    val backgroundFileName: String?
) {
    val kind: MediaKind get() = LivechatMessage.detectKind(mimeType, mainFileName)
}

/** Un salon #livechat-dump trouvé sur un serveur. */
data class DumpChannel(val id: String, val guildId: String)

/** État de connexion rapporté à l'UI. */
sealed class PollStatus {
    object Connecting : PollStatus()
    data class Online(val servers: Int) : PollStatus()
    data class Error(val message: String) : PollStatus()
}

/** Compteurs de diagnostic (pour comprendre pourquoi rien n'arrive). */
data class Diag(
    var dumpChannels: Int = 0,
    var messagesRead: Int = 0,
    var livechatsSeen: Int = 0,
    var shown: Int = 0,
    var notForMe: Int = 0,
    var tooOld: Int = 0,
    var noAttachment: Int = 0,
    var emptyContent: Int = 0,
    var lastPollMs: Long = 0
)

/**
 * Lit en continu les salons #livechat-dump d'un compte (polling REST) et émet les médias
 * destinés à l'utilisateur. Reproduit les règles de MediaRouter.cs / MediaPoller.swift :
 *   - préfixe [LIVECHAT] + au moins une pièce jointe ;
 *   - jamais un message de plus de 5 minutes ;
 *   - cible = everyone ou mon User ID ;
 *   - jamais deux fois le même message.
 */
class MediaPoller(
    private val scope: CoroutineScope,
    private val account: Account,
    private val onMedia: (MediaEvent) -> Unit
) {
    private val rest = DiscordRest(account.botToken)
    private val pollIntervalMs = 3_000L
    private val maxAgeMs = 5 * 60 * 1000L

    var onStatus: ((PollStatus) -> Unit)? = null
    var onDiag: ((Diag) -> Unit)? = null
    private val diag = Diag()

    private var job: Job? = null
    private var channels: List<DumpChannel> = emptyList()
    private var channelsCachedAtMs = 0L
    private val lastId = HashMap<String, Long>()           // dernier message vu par salon
    private val routed = LinkedHashSet<Long>()             // dédup (ordre conservé)

    fun start() {
        stop()
        job = scope.launch { loop() }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun loop() {
        onStatus?.invoke(PollStatus.Connecting)
        try {
            rest.me()
        } catch (e: Exception) {
            onStatus?.invoke(PollStatus.Error("Token refusé par Discord. Relie ton Livechat (/link)."))
            return
        }

        while (scope.isActive) {
            try {
                val chans = discoverChannels()
                onStatus?.invoke(PollStatus.Online(chans.map { it.guildId }.toSet().size))
                diag.dumpChannels = chans.size
                for (ch in chans) {
                    if (!scope.isActive) return
                    poll(ch)
                }
            } catch (e: CancellationException) {
                return
            } catch (e: Exception) {
                onStatus?.invoke(PollStatus.Error("Connexion Discord interrompue, nouvel essai…"))
            }
            delay(pollIntervalMs)
        }
    }

    private suspend fun discoverChannels(): List<DumpChannel> {
        if (System.currentTimeMillis() - channelsCachedAtMs < 5 * 60 * 1000L && channels.isNotEmpty()) return channels

        var gids = account.guildIds
        if (gids.isEmpty()) {
            val arr = runCatching { rest.get("/users/@me/guilds") as? JSONArray }.getOrNull()
            if (arr != null) gids = (0 until arr.length()).mapNotNull { arr.getJSONObject(it).optString("id").ifEmpty { null } }
        }

        val found = mutableListOf<DumpChannel>()
        for (gid in gids) {
            val chans = runCatching { rest.get("/guilds/$gid/channels") as? JSONArray }.getOrNull() ?: continue
            for (i in 0 until chans.length()) {
                val c = chans.getJSONObject(i)
                if (c.optInt("type", -1) != 0) continue                     // salon texte
                if (c.optString("name").equals("livechat-dump", ignoreCase = true)) {
                    val id = c.optString("id")
                    if (id.isNotEmpty()) found.add(DumpChannel(id, gid))
                }
            }
        }
        found.sortBy { it.id.toLongOrNull() ?: 0L }
        channels = found
        channelsCachedAtMs = System.currentTimeMillis()
        return found
    }

    private suspend fun poll(ch: DumpChannel) {
        // Première visite : mémorise seulement le message le plus récent, sans rien afficher
        // (on ne rejoue pas l'historique — comme le viewer PC).
        val since = lastId[ch.id]
        if (since == null) {
            lastId[ch.id] = latestId(ch.id) ?: 0L
            return
        }

        val arr = runCatching { rest.get("/channels/${ch.id}/messages?limit=50&after=$since") as? JSONArray }.getOrNull() ?: return
        val messages = (0 until arr.length())
            .mapNotNull { parseMessage(arr.getJSONObject(it)) }
            .sortedBy { it.id }   // Discord renvoie du plus récent au plus ancien → chronologique

        diag.messagesRead += messages.size
        diag.emptyContent += messages.count { it.content.isEmpty() && it.attachments.isNotEmpty() }
        diag.lastPollMs = System.currentTimeMillis()
        for (msg in messages) {
            lastId[ch.id] = maxOf(lastId[ch.id] ?: 0L, msg.id)
            route(msg)
        }
        onDiag?.invoke(diag)
    }

    private suspend fun latestId(channelId: String): Long? {
        val arr = runCatching { rest.get("/channels/$channelId/messages?limit=1") as? JSONArray }.getOrNull() ?: return null
        if (arr.length() == 0) return null
        return arr.getJSONObject(0).optString("id").toLongOrNull()
    }

    private fun route(msg: DumpMessage) {
        val meta = LivechatMessage.parse(msg.content) ?: return
        diag.livechatsSeen++
        if (msg.attachments.isEmpty()) { diag.noAttachment++; return }
        if (System.currentTimeMillis() - Snowflake.toEpochMs(msg.id) > maxAgeMs) { diag.tooOld++; return }
        if (!meta.isFor(account.userId)) { diag.notForMe++; return }
        if (!markRouted(msg.id)) return
        diag.shown++

        val main = msg.attachments[0]
        val bg = if (meta.hasBackgroundAudio && msg.attachments.size > 1) msg.attachments[1] else null
        onMedia(
            MediaEvent(
                id = msg.id.toString(),
                sender = meta.sender,
                avatarUrl = meta.avatarUrl,
                text = meta.text,
                mimeType = meta.mimeType,
                fullscreen = meta.fullscreen,
                noPseudo = meta.noPseudo,
                duration = meta.duration,
                cutShort = meta.cutShort,
                mainUrl = main.first,
                mainFileName = main.second,
                backgroundUrl = bg?.first,
                backgroundFileName = bg?.second
            )
        )
    }

    private fun markRouted(id: Long): Boolean {
        if (routed.contains(id)) return false
        routed.add(id)
        if (routed.size > 500) routed.iterator().let { it.next(); it.remove() }
        return true
    }

    private data class DumpMessage(
        val id: Long,
        val authorId: String,
        val content: String,
        val attachments: List<Pair<String, String>>   // (url, fileName)
    )

    private fun parseMessage(m: JSONObject): DumpMessage? {
        val id = m.optString("id").toLongOrNull() ?: return null
        val content = m.optString("content", "")
        val authorId = m.optJSONObject("author")?.optString("id") ?: ""
        val atts = mutableListOf<Pair<String, String>>()
        m.optJSONArray("attachments")?.let { arr ->
            for (i in 0 until arr.length()) {
                val a = arr.getJSONObject(i)
                val url = a.optString("url", "")
                val name = a.optString("filename", "media.bin")
                if (url.isNotEmpty()) atts.add(url to name)
            }
        }
        return DumpMessage(id, authorId, content, atts)
    }
}
