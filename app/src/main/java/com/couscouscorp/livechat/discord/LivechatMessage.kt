package com.couscouscorp.livechat.discord

/** Type de média, déterminé à partir du mimetype et de l'extension (même logique que le PC). */
enum class MediaKind { IMAGE, GIF, VIDEO, AUDIO }

/**
 * Message "[LIVECHAT]" posté dans le salon #livechat-dump.
 * FORMAT STRICTEMENT IDENTIQUE à la version PC / iOS (port de LivechatMessage.cs) :
 *
 *   [LIVECHAT]
 *   targets:everyone
 *   sender:Pseudo
 *   avatar:https://cdn…
 *   texte:Légende
 *   mimetype:video/mp4
 *   has_bg:0|1
 *   fullscreen:0|1
 *   nopseudo:0|1
 *   duration:10.00
 *   cut_short:0|1
 */
data class LivechatMessage(
    val targets: List<String> = listOf("everyone"),
    val sender: String = "Inconnu",
    val avatarUrl: String = "",
    val text: String = "",
    val mimeType: String = "application/octet-stream",
    val hasBackgroundAudio: Boolean = false,
    val fullscreen: Boolean = false,
    val noPseudo: Boolean = false,
    val duration: Double = DEFAULT_DURATION,
    val cutShort: Boolean = false
) {
    /** Ce message est-il destiné à cet utilisateur ? (everyone ou mon User ID) */
    fun isFor(userId: String): Boolean =
        targets.any { it.equals("everyone", ignoreCase = true) || it == userId }

    companion object {
        const val PREFIX = "[LIVECHAT]"
        const val DEFAULT_DURATION = 10.0
        const val MIN_DURATION = 1.0
        const val MAX_DURATION = 40.0

        fun clampDuration(value: Double?): Double {
            val v = value ?: return DEFAULT_DURATION
            if (v.isNaN()) return DEFAULT_DURATION
            return v.coerceIn(MIN_DURATION, MAX_DURATION)
        }

        fun parse(content: String?): LivechatMessage? {
            if (content == null || !content.startsWith(PREFIX)) return null

            val targets = mutableListOf<String>()
            var sender = "Inconnu"; var avatar = ""; var text = ""; var mime = "application/octet-stream"
            var hasBg = false; var fs = false; var nop = false; var cut = false
            var dur = DEFAULT_DURATION

            for (rawLine in content.split("\n")) {
                val line = rawLine.trim()
                val colon = line.indexOf(':')
                if (colon <= 0) continue
                val key = line.substring(0, colon)
                val value = line.substring(colon + 1).trim()
                when (key) {
                    "targets" -> targets.addAll(value.split(",").map { it.trim() }.filter { it.isNotEmpty() })
                    "sender" -> sender = value
                    "avatar" -> avatar = value
                    "texte" -> text = value
                    "mimetype" -> mime = value
                    "has_bg" -> hasBg = value == "1"
                    "fullscreen" -> fs = isTrue(value)
                    "nopseudo" -> nop = isTrue(value)
                    "cut_short" -> cut = isTrue(value)
                    "duration" -> value.toDoubleOrNull()?.let { dur = it }
                }
            }

            // Les flags peuvent aussi être tapés dans le texte (!fullscreen, !nopseudo, !duree=N, !couper).
            val flags = DisplayFlags.extract(text)
            return LivechatMessage(
                targets = if (targets.isEmpty()) listOf("everyone") else targets,
                sender = sender.trim().ifEmpty { "Inconnu" },
                avatarUrl = avatar,
                text = flags.cleanText,
                mimeType = mime,
                hasBackgroundAudio = hasBg,
                fullscreen = fs || flags.fullscreen,
                noPseudo = nop || flags.noPseudo,
                duration = clampDuration(flags.duration ?: dur),
                cutShort = cut || flags.cutShort
            )
        }

        /** Détermine le type de média (même table que le PC). */
        fun detectKind(mimeType: String?, fileName: String?): MediaKind {
            val mime = (mimeType ?: "").lowercase()
            val ext = (fileName ?: "").substringAfterLast('.', "").lowercase()
            if (mime.contains("audio") || ext in listOf("mp3", "wav", "ogg", "flac", "m4a", "aac", "opus", "wma")) return MediaKind.AUDIO
            if (mime.contains("gif") || ext == "gif") return MediaKind.GIF
            if (mime.contains("video") || ext in listOf("mp4", "avi", "mov", "mkv", "webm", "m4v", "wmv")) return MediaKind.VIDEO
            return MediaKind.IMAGE
        }

        private fun isTrue(v: String) = v == "1" || v == "true" || v == "yes"
    }
}

/** Flags d'affichage tapés dans le texte : !fullscreen, !nopseudo, !duree=N, !couper. */
data class DisplayFlags(
    val cleanText: String,
    val fullscreen: Boolean,
    val noPseudo: Boolean,
    val duration: Double?,
    val cutShort: Boolean
) {
    companion object {
        fun extract(text: String?): DisplayFlags {
            var fs = false; var nop = false; var cut = false
            var dur: Double? = null
            val kept = mutableListOf<String>()
            for (tok in (text ?: "").split(" ").filter { it.isNotEmpty() }) {
                val low = tok.lowercase().trim(',', '.', ';')
                when (low) {
                    "!fullscreen", "fullscreen" -> { fs = true; continue }
                    "!nopseudo", "nopseudo" -> { nop = true; continue }
                    "!couper", "couper", "!couper_court", "couper_court" -> { cut = true; continue }
                }
                val eq = low.indexOf('=')
                if (eq >= 0) {
                    val name = low.substring(0, eq).replace("!", "")
                    if (name == "duree" || name == "duration") {
                        low.substring(eq + 1).toDoubleOrNull()?.let { dur = it }
                        continue
                    }
                }
                kept.add(tok)
            }
            return DisplayFlags(kept.joinToString(" ").trim(), fs, nop, dur, cut)
        }
    }
}

/** Outils Discord : horodatage d'un snowflake. */
object Snowflake {
    private const val DISCORD_EPOCH_MS = 1_420_070_400_000L
    fun toEpochMs(id: Long): Long = (id ushr 22) + DISCORD_EPOCH_MS
}
