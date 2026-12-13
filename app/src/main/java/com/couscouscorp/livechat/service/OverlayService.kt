package com.couscouscorp.livechat.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Outline
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.couscouscorp.livechat.LivechatApp
import com.couscouscorp.livechat.discord.DiscordRest
import com.couscouscorp.livechat.discord.Diag
import com.couscouscorp.livechat.discord.MediaEvent
import com.couscouscorp.livechat.discord.MediaKind
import com.couscouscorp.livechat.discord.MediaPoller
import com.couscouscorp.livechat.discord.PollStatus
import com.couscouscorp.livechat.linking.SecretStore
import com.couscouscorp.livechat.overlay.LoadedMedia
import com.couscouscorp.livechat.overlay.OverlayController
import com.couscouscorp.livechat.overlay.OverlayView
import com.couscouscorp.livechat.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Service de premier plan : garde l'écoute de Discord active en arrière-plan et affiche les
 * livechats reçus dans une **fenêtre overlay par-dessus les autres apps** (click-through).
 * C'est l'équivalent Android le plus proche de l'overlay Windows.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var root: FrameLayout? = null
    private var overlayView: OverlayView? = null
    private var textureView: TextureView? = null
    private var player: ExoPlayer? = null

    private var mainParams: WindowManager.LayoutParams? = null
    private var windowActive = false
    private var wakeLock: PowerManager.WakeLock? = null

    private var poller: MediaPoller? = null
    private val scope = CoroutineScope(SupervisorJob())

    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_TEST = "test"

        // État observable par l'UI
        @Volatile var running = false
        @Volatile var lastStatus: String = "Non démarré"
        @Volatile var isLive = false
        @Volatile var diag = Diag()
        @Volatile var lastShown: String? = null
        var onStateChanged: (() -> Unit)? = null

        fun start(ctx: Context) {
            val i = Intent(ctx, OverlayService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i) else ctx.startService(i)
        }
        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, OverlayService::class.java).setAction(ACTION_STOP))
        }
        fun test(ctx: Context) {
            ctx.startService(Intent(ctx, OverlayService::class.java).setAction(ACTION_TEST))
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopEverything(); stopSelf(); return START_NOT_STICKY }
            ACTION_TEST -> { sendTest() }
            else -> ensureStarted()
        }
        return START_STICKY
    }

    private fun ensureStarted() {
        if (running) return
        val type = if (Build.VERSION.SDK_INT >= 34)
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        androidx.core.app.ServiceCompat.startForeground(
            this, LivechatApp.NOTIF_ID, buildNotification("En écoute des livechats…"), type
        )

        val account = SecretStore.load(this).lastOrNull()
        if (account == null) { lastStatus = "Non lié"; notifyState(); stopSelf(); return }

        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        buildOverlayWindow()

        // Garde le CPU actif pour continuer à recevoir même écran éteint / verrouillé.
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Livechat::poll")
            .apply { setReferenceCounted(false); runCatching { acquire() } }

        val rest = DiscordRest(account.botToken)
        OverlayController.attach(this, rest)
        overlayView?.let { OverlayController.addView(it) }
        OverlayController.onVideo = { media -> onVideo(media) }
        OverlayController.onFrameTick = { syncOverlay() }
        OverlayController.onMediaShown = { ev ->
            val t = android.text.format.DateFormat.format("HH:mm:ss", System.currentTimeMillis())
            lastShown = "${ev.sender} à $t"; notifyState()
        }
        OverlayController.start()

        poller = MediaPoller(scope, account) { ev -> OverlayController.enqueue(ev) }.apply {
            onStatus = { st ->
                when (st) {
                    is PollStatus.Connecting -> { lastStatus = "Connexion à Discord…"; isLive = false }
                    is PollStatus.Online -> { lastStatus = "En écoute · ${st.servers} serveur(s)"; isLive = true }
                    is PollStatus.Error -> { lastStatus = st.message; isLive = false }
                }
                updateNotification(lastStatus); notifyState()
            }
            onDiag = { d -> diag = d; notifyState() }
            start()
        }

        running = true
        notifyState()
    }

    // ───────────────────────── fenêtre overlay ─────────────────────────

    private val idleFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    /**
     * Pendant l'affichage, la fenêtre n'est PAS « click-through » : depuis Android 12, le système
     * rend automatiquement transparente à 20 % toute fenêtre overlay qui laisse passer les touches.
     * Elle est donc réduite à la seule zone du livechat (opaque) ; le reste de l'écran reste utilisable.
     */
    private val activeFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

    private fun buildOverlayWindow() {
        if (root != null) return
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, idleFlags, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START; alpha = 1f }

        val container = FrameLayout(this)
        val tv = TextureView(this).apply {
            visibility = View.GONE
            isOpaque = true
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, videoRadius)
                }
            }
        }
        val ov = OverlayView(this)
        container.addView(tv, FrameLayout.LayoutParams(1, 1))
        container.addView(ov, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // Tap sur la croix → fermeture (les autres taps sur le livechat sont simplement absorbés).
        container.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_UP) {
                val cr = ov.closeButtonRect()
                if (cr != null) {
                    val pad = 12 * resources.displayMetrics.density
                    val hit = RectF(cr.left - pad, cr.top - pad, cr.right + pad, cr.bottom + pad)
                    if (hit.contains(e.x + ov.originX, e.y + ov.originY)) OverlayController.requestDismiss()
                }
            }
            true
        }

        wm.addView(container, lp)
        root = container; overlayView = ov; textureView = tv; mainParams = lp
    }

    private var cachedScreen: Pair<Int, Int>? = null

    /** Taille réelle de l'écran (orientation courante), mise en cache et rafraîchie à la rotation. */
    private fun screenSize(): Pair<Int, Int> {
        cachedScreen?.let { return it }
        val m = android.util.DisplayMetrics()
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        @Suppress("DEPRECATION")
        dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealMetrics(m)
        return (m.widthPixels to m.heightPixels).also { cachedScreen = it }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        cachedScreen = null
    }

    private var videoRadius = 0f

    private fun onVideo(media: LoadedMedia?) {
        val tv = textureView ?: return
        if (media == null || media.kind != MediaKind.VIDEO) {
            runCatching { player?.stop(); player?.release() }; player = null
            tv.visibility = View.GONE
            return
        }
        val file = media.videoFile ?: return
        runCatching { player?.release() }
        player = ExoPlayer.Builder(this).build().apply {
            setVideoTextureView(tv)
            setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            repeatMode = Player.REPEAT_MODE_OFF   // fige la dernière frame si la durée dépasse la vidéo
            volume = 1f
            prepare()
            playWhenReady = true
        }
        tv.visibility = View.VISIBLE
    }

    /** Chaque frame : ajuste la fenêtre à la zone du livechat et aligne la vidéo dessus. */
    private fun syncOverlay() {
        val ov = overlayView ?: return
        val lp = mainParams ?: return
        val host = root ?: return
        val (sw, sh) = screenSize()
        ov.refW = sw; ov.refH = sh

        val bounds = ov.contentBounds()
        if (bounds == null) {
            if (windowActive) {
                lp.flags = idleFlags; lp.alpha = 1f
                lp.x = 0; lp.y = 0
                lp.width = WindowManager.LayoutParams.MATCH_PARENT
                lp.height = WindowManager.LayoutParams.MATCH_PARENT
                ov.originX = 0f; ov.originY = 0f
                runCatching { wm.updateViewLayout(host, lp) }
                windowActive = false
            }
            return
        }

        val nx = bounds.left.toInt(); val ny = bounds.top.toInt()
        val nw = kotlin.math.ceil(bounds.right).toInt() - nx
        val nh = kotlin.math.ceil(bounds.bottom).toInt() - ny
        if (!windowActive || lp.x != nx || lp.y != ny || lp.width != nw || lp.height != nh) {
            lp.flags = activeFlags; lp.alpha = 1f
            lp.x = nx; lp.y = ny; lp.width = nw; lp.height = nh
            runCatching { wm.updateViewLayout(host, lp) }
            windowActive = true
        }
        ov.originX = nx.toFloat(); ov.originY = ny.toFloat()

        // Vidéo (position relative à la fenêtre)
        val tv = textureView
        if (tv != null && tv.visibility == View.VISIBLE) {
            val rect = ov.currentMediaRect()
            if (rect != null) {
                videoRadius = ov.currentCornerRadius()
                val vlp = tv.layoutParams as FrameLayout.LayoutParams
                val w = rect.width().toInt().coerceAtLeast(1)
                val h = rect.height().toInt().coerceAtLeast(1)
                if (vlp.width != w || vlp.height != h) { vlp.width = w; vlp.height = h; tv.layoutParams = vlp }
                tv.x = rect.left - nx; tv.y = rect.top - ny
                tv.alpha = ov.currentAnim().opacity
                tv.invalidateOutline()
            }
        }
    }

    private fun sendTest() {
        val ev = MediaEvent(
            id = "test-${System.currentTimeMillis()}",
            sender = "Test Livechat", avatarUrl = "", text = "ÇA MARCHE !",
            mimeType = "image/png", fullscreen = false, noPseudo = false,
            duration = 6.0, cutShort = false,
            mainUrl = "test://logo", mainFileName = "test.png",
            backgroundUrl = null, backgroundFileName = null
        )
        OverlayController.enqueue(ev)
    }

    // ───────────────────────── notification ─────────────────────────

    private fun buildNotification(text: String): Notification {
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, LivechatApp.CHANNEL_ID)
            .setContentTitle("Livechat")
            .setContentText(text)
            .setSmallIcon(applicationInfo.icon)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateNotification(text: String) {
        runCatching {
            (getSystemService(NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .notify(LivechatApp.NOTIF_ID, buildNotification(text))
        }
    }

    private fun notifyState() {
        OverlayService.running = running
        onStateChanged?.invoke()
    }

    private fun stopEverything() {
        running = false
        isLive = false
        lastStatus = "Arrêté"
        poller?.stop(); poller = null
        OverlayController.stop()
        overlayView?.let { OverlayController.removeView(it) }
        OverlayController.onVideo = null
        OverlayController.onFrameTick = null
        OverlayController.onMediaShown = null
        runCatching { player?.release() }; player = null
        root?.let { runCatching { wm.removeView(it) } }
        mainParams = null; windowActive = false
        root = null; overlayView = null; textureView = null
        runCatching { wakeLock?.release() }; wakeLock = null
        runCatching { scope.cancel() }
        notifyState()
    }

    override fun onDestroy() {
        stopEverything()
        super.onDestroy()
    }
}
