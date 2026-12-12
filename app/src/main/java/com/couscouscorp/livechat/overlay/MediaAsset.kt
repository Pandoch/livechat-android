package com.couscouscorp.livechat.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Size
import com.couscouscorp.livechat.discord.DiscordRest
import com.couscouscorp.livechat.discord.MediaEvent
import com.couscouscorp.livechat.discord.MediaKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pl.droidsonroids.gif.GifDrawable
import java.io.File
import java.util.UUID

/** Média téléchargé et préparé pour l'affichage (équivalent de LoadedMedia iOS). */
class LoadedMedia(val event: MediaEvent) {
    val kind: MediaKind = event.kind
    var naturalW: Float = 640f
    var naturalH: Float = 360f

    var still: Bitmap? = null            // image fixe
    var gif: GifDrawable? = null         // GIF animé (se dessine lui-même)
    var videoFile: File? = null          // vidéo (lue par ExoPlayer)
    var videoDurationSec: Double = 0.0
    var audioFile: File? = null          // fichier audio principal
    var bgAudioFile: File? = null        // musique de fond
    var avatar: Bitmap? = null

    fun teardown() {
        runCatching { gif?.recycle() }
        runCatching { still?.recycle() }
        runCatching { avatar?.recycle() }
        runCatching { videoFile?.delete() }
        runCatching { audioFile?.delete() }
        runCatching { bgAudioFile?.delete() }
    }
}

/** Télécharge et prépare le média d'un MediaEvent (équivalent de MediaPreparer.cs / MediaLoader.swift). */
object MediaLoader {

    suspend fun load(ctx: Context, event: MediaEvent, rest: DiscordRest): LoadedMedia? = withContext(Dispatchers.IO) {
        val media = LoadedMedia(event)

        // Média de test local (bouton « Tester l'affichage ») : aucun réseau.
        if (event.mainUrl.startsWith("test://")) {
            val logo = decodeAsset(ctx, "logo_test")
            media.still = logo
            media.avatar = logo
            media.naturalW = (logo?.width ?: 1024).toFloat()
            media.naturalH = (logo?.height ?: 1024).toFloat()
            return@withContext media
        }

        // Avatar (best-effort)
        if (event.avatarUrl.isNotEmpty()) {
            runCatching { rest.download(event.avatarUrl) }.getOrNull()?.let {
                media.avatar = BitmapFactory.decodeByteArray(it, 0, it.size)
            }
        }

        val data = runCatching { rest.download(event.mainUrl) }.getOrNull() ?: return@withContext null

        when (event.kind) {
            MediaKind.IMAGE -> {
                media.still = BitmapFactory.decodeByteArray(data, 0, data.size)
                media.still?.let { media.naturalW = it.width.toFloat(); media.naturalH = it.height.toFloat() }
            }
            MediaKind.GIF -> {
                runCatching { GifDrawable(data) }.getOrNull()?.let { g ->
                    media.gif = g
                    media.naturalW = g.intrinsicWidth.toFloat()
                    media.naturalH = g.intrinsicHeight.toFloat()
                } ?: run {
                    media.still = BitmapFactory.decodeByteArray(data, 0, data.size)
                    media.still?.let { media.naturalW = it.width.toFloat(); media.naturalH = it.height.toFloat() }
                }
            }
            MediaKind.VIDEO -> {
                val f = writeTemp(ctx, data, event.mainFileName, "mp4")
                media.videoFile = f
                readVideoSize(f)?.let { media.naturalW = it.width.toFloat(); media.naturalH = it.height.toFloat() }
                media.videoDurationSec = readVideoDuration(f)
            }
            MediaKind.AUDIO -> {
                media.audioFile = writeTemp(ctx, data, event.mainFileName, "mp3")
                media.naturalW = 520f
                media.naturalH = 220f   // taille du panneau audio
            }
        }

        // Musique de fond éventuelle
        if (event.backgroundUrl != null) {
            runCatching { rest.download(event.backgroundUrl) }.getOrNull()?.let {
                media.bgAudioFile = writeTemp(ctx, it, event.backgroundFileName ?: "bg.mp3", "mp3")
            }
        }

        media
    }

    private fun writeTemp(ctx: Context, data: ByteArray, fileName: String, fallbackExt: String): File {
        val ext = fileName.substringAfterLast('.', "").ifEmpty { fallbackExt }
        val f = File(ctx.cacheDir, "lc_${UUID.randomUUID()}.$ext")
        f.writeBytes(data)
        return f
    }

    // release() plutôt que use{} : MediaMetadataRetriever n'est AutoCloseable qu'à partir d'API 29.
    private fun readVideoSize(f: File): Size? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(f.absolutePath)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) Size(h, w) else Size(w, h)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun readVideoDuration(f: File): Double {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(f.absolutePath)
            (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000.0
        } catch (e: Exception) {
            0.0
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun decodeAsset(ctx: Context, name: String): Bitmap? = runCatching {
        val id = ctx.resources.getIdentifier("logo", "drawable", ctx.packageName)
        if (id != 0) BitmapFactory.decodeResource(ctx.resources, id) else null
    }.getOrNull()
}
