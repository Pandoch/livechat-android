package com.couscouscorp.livechat.overlay

import android.content.Context
import android.media.MediaPlayer
import android.view.Choreographer
import com.couscouscorp.livechat.discord.DiscordRest
import com.couscouscorp.livechat.discord.MediaEvent
import com.couscouscorp.livechat.discord.MediaKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.ArrayDeque

/**
 * Moteur d'affichage : file d'attente des médias, minutage des animations (entrée/sortie),
 * lecture audio/vidéo. Singleton partagé par le service (fenêtre overlay) et l'app (aperçu).
 *
 * Reproduit DisplayQueue.cs / PipEngine.swift : un seul média à la fois, chacun affiché pour sa
 * durée puis animé en sortie, avant de passer au suivant.
 */
object OverlayController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var appContext: Context? = null
    private var rest: DiscordRest? = null

    private val views = mutableListOf<OverlayView>()
    var onVideo: ((LoadedMedia?) -> Unit)? = null        // service : (dé)montage de la TextureView+ExoPlayer
    var onPlaying: ((Boolean) -> Unit)? = null
    var onFrameTick: (() -> Unit)? = null                // service : repositionne la vidéo chaque frame
    var onMediaShown: ((MediaEvent) -> Unit)? = null

    private val queue = ArrayDeque<MediaEvent>()
    private var current: LoadedMedia? = null
    private var startNs: Long = 0
    private var loading = false
    private var running = false

    private var audioPlayer: MediaPlayer? = null
    private var bgPlayer: MediaPlayer? = null

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            tick()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun attach(context: Context, discord: DiscordRest) {
        appContext = context.applicationContext
        rest = discord
    }

    fun addView(v: OverlayView) { if (!views.contains(v)) views.add(v); v.update(frameState()) }
    fun removeView(v: OverlayView) { views.remove(v) }

    fun start() {
        if (running) return
        running = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        finishCurrent()
        queue.clear()
    }

    fun enqueue(event: MediaEvent) {
        queue.add(event)
        if (!running) start()
    }

    fun hasActiveMedia(): Boolean = current != null

    /** Fermeture manuelle (croix) : saute directement en animation de sortie. */
    fun requestDismiss() {
        val cur = current ?: return
        val dur = durationFor(cur)
        val elapsed = (System.nanoTime() - startNs) / 1_000_000_000.0
        if (elapsed < dur) startNs = System.nanoTime() - (dur * 1_000_000_000L).toLong()
    }

    // ───────────────────────── boucle ─────────────────────────

    private fun tick() {
        val cur = current
        if (cur != null) {
            val elapsed = (System.nanoTime() - startNs) / 1_000_000_000.0
            val st = FrameState(cur, elapsed, durationFor(cur))
            pushState(st)
            onFrameTick?.invoke()
            if (elapsed > durationFor(cur) + OverlayView.EXIT_DURATION) {
                finishCurrent()
            }
        } else {
            pushState(null)
            onFrameTick?.invoke()   // laisse le service masquer la croix quand plus rien n'est affiché
            if (!loading && queue.isNotEmpty()) loadNext()
        }
    }

    private fun durationFor(m: LoadedMedia): Double = m.event.duration

    private fun loadNext() {
        val ctx = appContext ?: return
        val r = rest ?: return
        val event = queue.poll() ?: return
        loading = true
        scope.launch {
            val media = runCatching { MediaLoader.load(ctx, event, r) }.getOrNull()
            loading = false
            if (media == null) return@launch
            beginPlayback(media)
        }
    }

    private fun beginPlayback(media: LoadedMedia) {
        finishCurrent()
        current = media
        startNs = System.nanoTime()

        // Vidéo : confiée au service (TextureView + ExoPlayer)
        if (media.kind == MediaKind.VIDEO) onVideo?.invoke(media)

        // Audio principal
        media.audioFile?.let { f ->
            runCatching {
                audioPlayer = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    isLooping = !media.event.cutShort
                    setOnPreparedListener { it.start() }
                    prepareAsync()
                }
            }
        }
        // Musique de fond
        media.bgAudioFile?.let { f ->
            runCatching {
                bgPlayer = MediaPlayer().apply {
                    setDataSource(f.absolutePath)
                    isLooping = !media.event.cutShort
                    val level = if (media.kind == MediaKind.VIDEO) 0.55f else 1.0f
                    setVolume(level, level)
                    setOnPreparedListener { it.start() }
                    prepareAsync()
                }
            }
        }

        onPlaying?.invoke(true)
        onMediaShown?.invoke(media.event)
    }

    private fun finishCurrent() {
        val m = current ?: return
        current = null
        if (m.kind == MediaKind.VIDEO) onVideo?.invoke(null)
        runCatching { audioPlayer?.stop(); audioPlayer?.release() }; audioPlayer = null
        runCatching { bgPlayer?.stop(); bgPlayer?.release() }; bgPlayer = null
        m.teardown()
        onPlaying?.invoke(false)
    }

    private fun frameState(): FrameState? {
        val cur = current ?: return null
        val elapsed = (System.nanoTime() - startNs) / 1_000_000_000.0
        return FrameState(cur, elapsed, durationFor(cur))
    }

    private fun pushState(st: FrameState?) {
        for (v in views) v.update(st)
    }
}
