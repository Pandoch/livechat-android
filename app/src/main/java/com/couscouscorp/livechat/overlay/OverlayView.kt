package com.couscouscorp.livechat.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.couscouscorp.livechat.discord.MediaKind
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** État d'une frame à dessiner. */
class FrameState(
    val media: LoadedMedia,
    val elapsed: Double,
    val duration: Double
)

/**
 * Dessine l'overlay au plus près de overlay.html / OverlayWindow (WPF).
 * Toutes les mesures sont celles du PC (en px CSS) converties en dp, pour un rendu identique.
 *
 * En mode fenêtre, pour une VIDÉO, la zone média est laissée transparente : la vidéo est
 * affichée par une TextureView placée dessous par le service.
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var previewMode: Boolean = false
    private var state: FrameState? = null

    /**
     * Repère de mise en page : taille de l'ÉCRAN (la fenêtre overlay ne couvre que la zone du
     * livechat) et position de la fenêtre dans l'écran. 0 = utiliser la taille de la vue (aperçu).
     */
    var refW = 0
    var refH = 0
    var originX = 0f
    var originY = 0f
    private val cwF get() = (if (refW > 0) refW else width).toFloat()
    private val chF get() = (if (refH > 0) refH else height).toFloat()

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private val d get() = resources.displayMetrics.density
    private fun dp(v: Float) = v * d

    // Constantes de overlay.html
    private val SidePad get() = dp(16f)
    private val TopPad get() = dp(40f)
    private val BottomPlain get() = dp(24f)
    private val BottomCapMin get() = dp(110f)
    private val Corner get() = dp(18f)
    private val MaxBoxW get() = dp(900f)
    private val AudioW get() = dp(520f)
    private val AudioH get() = dp(220f)
    private val radiusDp get() = dp(22f)
    private val avatarD get() = dp(66f)
    private val ringW get() = dp(3.5f)
    private val closeD get() = dp(44f)

    fun update(s: FrameState?) {
        state = s
        invalidate()
    }

    private fun alignNow(): Prefs.Align =
        if (cwF > chF) Prefs.landscapeAlign(context) else Prefs.Align.CENTER

    /**
     * Zone (repère écran) occupée par le livechat : média + avatar/pseudo + croix + légende + ombre.
     * Le service y ajuste la fenêtre overlay : le reste de l'écran reste utilisable.
     */
    fun contentBounds(): RectF? {
        val st = state ?: return null
        val l = computeLayout() ?: return null
        val ev = st.media.event
        if (ev.fullscreen) return RectF(0f, 0f, cwF, chF)
        val r = l.rect
        val m = dp(28f)
        var left = r.left - m
        var right = r.right + m
        if (!ev.noPseudo) {
            configText(textPaint, OverlayTheme.senderTypeface, dp(27f), Paint.Align.LEFT)
            val nameW = min(textPaint.measureText(ev.sender), maxNameW())
            right = max(right, r.left + dp(8f) + avatarD + dp(10f) + nameW + m)
        }
        if (ev.text.isNotBlank()) {
            configText(textPaint, OverlayTheme.captionTypeface, dp(42f), Paint.Align.CENTER)
            val lines = wrap(ev.text.uppercase(), textPaint, captionMaxW(r), 3)
            val widest = lines.maxOfOrNull { textPaint.measureText(it) } ?: 0f
            left = min(left, r.centerX() - widest / 2 - m)
            right = max(right, r.centerX() + widest / 2 + m)
        }
        val top = r.top - avatarD / 2 - m
        val bottom = r.bottom + max(l.bottom, dp(24f)) + m
        return RectF(max(0f, left), max(0f, top), min(cwF, right), min(chF, bottom))
    }

    private fun maxNameW() = min(cwF * 0.5f, dp(460f))
    private fun captionMaxW(media: RectF) =
        min(max(media.width() - dp(24f), min(cwF - dp(40f), dp(720f))), cwF - 2 * SidePad)

    fun currentMediaRect(): RectF? = computeLayout()?.rect
    fun currentCornerRadius(): Float = computeLayout()?.radius ?: 0f

    /** Rectangle (repère vue) de la croix de fermeture, pour la petite fenêtre tactile du service. */
    fun closeButtonRect(): RectF? {
        val l = computeLayout() ?: return null
        val cx = l.rect.right - dp(8f) - closeD / 2
        val cy = l.rect.top
        return RectF(cx - closeD / 2, cy - closeD / 2, cx + closeD / 2, cy + closeD / 2)
    }

    fun currentAnim(): Anim {
        val st = state ?: return Anim(0f, 1f, 0f)
        return animation(st.elapsed, st.duration, st.media.event.fullscreen, st.media.kind == MediaKind.VIDEO)
    }

    // ───────────────────────── mise en page ─────────────────────────

    class Layout(val rect: RectF, val radius: Float, val bottom: Float)

    private fun computeLayout(): Layout? {
        val st = state ?: return null
        val cw = cwF; val ch = chF
        if (cw <= 0 || ch <= 0) return null
        val ev = st.media.event
        val natW = max(1f, st.media.naturalW); val natH = max(1f, st.media.naturalH)

        if (ev.fullscreen) {
            val s = min(cw / natW, ch / natH)
            val w = natW * s; val h = natH * s
            return Layout(RectF((cw - w) / 2, (ch - h) / 2, (cw - w) / 2 + w, (ch - h) / 2 + h), 0f, 0f)
        }

        val boxW = min(MaxBoxW, max(dp(400f), cw - dp(80f)))
        val boxH = min(ch * 0.84f, max(dp(400f), ch - dp(80f)))
        val hasCaption = ev.text.isNotBlank()
        val isAudio = st.media.kind == MediaKind.AUDIO

        var bottom = if (hasCaption) BottomCapMin else BottomPlain
        if (hasCaption) {
            val lines = captionLines(ev.text, min(boxW - dp(40f), min(dp(720f), boxW - 2 * SidePad)))
            val lineH = dp(42f) * 1.12f
            bottom = max(bottom, lines * lineH + dp(14f))
            bottom = min(bottom, max(BottomCapMin, (boxH - TopPad) * 0.45f))
        }

        val maxW = max(dp(40f), boxW - 2 * SidePad)
        val maxH = max(dp(40f), boxH - TopPad - bottom)
        val maxUpscale = if (isAudio) 1f else 2f
        var scale = min(min(maxW / natW, maxH / natH), maxUpscale)
        var w = natW * scale; var h = natH * scale
        if (w < dp(220f)) { val k = dp(220f) / w; w = dp(220f); h = min(maxH, h * k) }

        val cardH = TopPad + h + bottom
        val frameTop = max(TopPad, (ch - cardH) / 2 + TopPad)
        val frameLeft = when (alignNow()) {
            Prefs.Align.LEFT -> Corner + SidePad
            Prefs.Align.RIGHT -> cw - Corner - SidePad - w
            Prefs.Align.CENTER -> (cw - w) / 2
        }
        return Layout(RectF(frameLeft, frameTop, frameLeft + w, frameTop + h), radiusDp, bottom)
    }

    override fun onDraw(canvas: Canvas) {
        val st = state ?: return
        val ev = st.media.event
        if (cwF <= 0 || chF <= 0) return
        val layout = computeLayout() ?: return
        val media = layout.rect
        val fullscreen = ev.fullscreen
        val isVideoWindow = st.media.kind == MediaKind.VIDEO && !previewMode

        if (previewMode) canvas.drawColor(OverlayTheme.canvasBg)

        val anim = animation(st.elapsed, st.duration, fullscreen, st.media.kind == MediaKind.VIDEO)
        val a = (anim.opacity * 255).toInt().coerceIn(0, 255)

        canvas.save()
        canvas.translate(-originX, -originY)              // repère écran → repère fenêtre
        canvas.translate(media.centerX(), media.centerY())  // rebond autour du média
        canvas.scale(anim.scale, anim.scale)
        canvas.translate(-media.centerX(), -media.centerY() + anim.translateY)

        val radius = if (fullscreen) 0f else layout.radius

        // Ombre portée (décalée de 6 px, floutée) — jamais par-dessus une vidéo
        if (!fullscreen && !isVideoWindow) {
            p.reset(); p.isAntiAlias = true
            p.color = Color.argb((0.5 * a).toInt(), 0, 0, 0)
            p.setShadowLayer(dp(26f), 0f, dp(6f), Color.argb((0.5 * a).toInt(), 0, 0, 0))
            canvas.drawRoundRect(RectF(media.left, media.top + dp(6f), media.right, media.bottom + dp(6f)), radius, radius, p)
            p.clearShadowLayer()
        }

        // Cadre + média (clip arrondi)
        val clip = Path().apply { addRoundRect(media, radius, radius, Path.Direction.CW) }
        canvas.save(); canvas.clipPath(clip)
        if (isVideoWindow) {
            // trou transparent : la TextureView montre la vidéo dessous
        } else {
            p.reset(); p.isAntiAlias = true
            p.color = withAlpha(if (fullscreen) Color.BLACK else OverlayTheme.frameBg, a)
            canvas.drawRect(media, p)
            when (st.media.kind) {
                MediaKind.AUDIO -> drawAudioPanel(canvas, media, st.elapsed, a)
                MediaKind.GIF -> st.media.gif?.let { g ->
                    val r = aspectFit(g.intrinsicWidth.toFloat(), g.intrinsicHeight.toFloat(), media)
                    g.alpha = a; g.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt()); g.draw(canvas)
                }
                MediaKind.VIDEO -> drawPlayGlyph(canvas, media, a)
                MediaKind.IMAGE -> st.media.still?.let { drawBitmapFit(canvas, it, media, a) }
            }
        }
        canvas.restore()

        // Barre de progression verte
        val frac = if (st.duration > 0) (st.elapsed / st.duration).coerceIn(0.0, 1.0) else 0.0
        if (frac > 0 && !ev.cutShort) {
            val hbar = dp(4f)
            canvas.save(); canvas.clipPath(clip)
            p.reset(); p.isAntiAlias = true; p.color = withAlpha(OverlayTheme.green, (0.9 * a).toInt())
            canvas.drawRect(media.left, media.bottom - hbar, media.left + media.width() * frac.toFloat(), media.bottom, p)
            canvas.restore()
        }

        // En-tête : avatar (anneau vert) + pseudo contouré, SANS pastille
        if (!ev.noPseudo && !fullscreen) drawHeader(canvas, ev.sender, st.media.avatar, media, a)

        // Croix de fermeture (toujours présente, symétrique à l'avatar)
        drawClose(canvas, media, a)

        // Légende « meme » blanche contourée
        if (!fullscreen && ev.text.isNotBlank()) drawCaption(canvas, ev.text, media, a)

        canvas.restore()
    }

    // ───────────────────────── éléments ─────────────────────────

    private fun aspectFit(w: Float, h: Float, rect: RectF): RectF {
        val s = min(rect.width() / w, rect.height() / h)
        val dw = w * s; val dh = h * s
        return RectF(rect.centerX() - dw / 2, rect.centerY() - dh / 2, rect.centerX() + dw / 2, rect.centerY() + dh / 2)
    }

    private fun drawBitmapFit(canvas: Canvas, bmp: Bitmap, rect: RectF, a: Int) {
        val r = aspectFit(bmp.width.toFloat(), bmp.height.toFloat(), rect)
        p.reset(); p.isAntiAlias = true; p.isFilterBitmap = true; p.alpha = a
        canvas.drawBitmap(bmp, null, r, p)
    }

    private fun drawPlayGlyph(canvas: Canvas, rect: RectF, a: Int) {
        p.reset(); p.isAntiAlias = true; p.color = withAlpha(Color.WHITE, (0.85 * a).toInt())
        val cx = rect.centerX(); val cy = rect.centerY(); val s = min(rect.width(), rect.height()) * 0.12f
        canvas.drawPath(Path().apply { moveTo(cx - s * 0.5f, cy - s); lineTo(cx - s * 0.5f, cy + s); lineTo(cx + s, cy); close() }, p)
    }

    private fun drawHeader(canvas: Canvas, sender: String, avatar: Bitmap?, media: RectF, a: Int) {
        val lineY = media.top                       // avatar centré sur le bord haut du média
        val avLeft = media.left + dp(8f)
        val av = RectF(avLeft, lineY - avatarD / 2, avLeft + avatarD, lineY + avatarD / 2)

        // Ombre douce du disque
        p.reset(); p.isAntiAlias = true
        p.color = withAlpha(OverlayTheme.avatarBg, a)
        p.setShadowLayer(dp(7f), 0f, 0f, Color.argb((0.7 * a).toInt(), 0, 0, 0))
        canvas.drawOval(av, p); p.clearShadowLayer()

        if (avatar != null) {
            val inner = RectF(av.left + dp(4f), av.top + dp(4f), av.right - dp(4f), av.bottom - dp(4f))
            val shader = BitmapShader(avatar, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val s = max(inner.width() / avatar.width, inner.height() / avatar.height)
            shader.setLocalMatrix(android.graphics.Matrix().apply {
                setScale(s, s); postTranslate(inner.centerX() - avatar.width * s / 2, inner.centerY() - avatar.height * s / 2)
            })
            p.reset(); p.isAntiAlias = true; p.alpha = a; p.shader = shader
            canvas.drawOval(inner, p); p.shader = null
        }
        // Anneau vert (inset)
        p.reset(); p.isAntiAlias = true; p.style = Paint.Style.STROKE; p.strokeWidth = ringW
        p.color = withAlpha(OverlayTheme.green, a)
        canvas.drawOval(RectF(av.left + ringW / 2, av.top + ringW / 2, av.right - ringW / 2, av.bottom - ringW / 2), p)

        // Pseudo : blanc, contour noir 7 dp, sans fond, aligné sur la même ligne
        val size = dp(27f)
        configText(textPaint, OverlayTheme.senderTypeface, size, Paint.Align.LEFT)
        configStroke(strokePaint, OverlayTheme.senderTypeface, size, Paint.Align.LEFT, dp(7f))
        val name = ellipsize(sender, textPaint, maxNameW())
        val x = av.right + dp(10f)
        val fm = textPaint.fontMetrics
        val baseline = lineY - (fm.ascent + fm.descent) / 2 - dp(2f)
        strokePaint.color = withAlpha(Color.BLACK, a)
        textPaint.color = withAlpha(Color.WHITE, a)
        canvas.drawText(name, x, baseline, strokePaint)
        canvas.drawText(name, x, baseline, textPaint)
    }

    private fun drawClose(canvas: Canvas, media: RectF, a: Int) {
        val cx = media.right - dp(8f) - closeD / 2
        val cy = media.top
        val r = closeD / 2
        // disque sombre
        p.reset(); p.isAntiAlias = true
        p.color = Color.argb((0.82 * a).toInt(), 0x12, 0x14, 0x18)
        p.setShadowLayer(dp(6f), 0f, 0f, Color.argb((0.6 * a).toInt(), 0, 0, 0))
        canvas.drawCircle(cx, cy, r, p); p.clearShadowLayer()
        // croix blanche contourée
        val k = closeD * 0.26f
        strokePaint.reset(); strokePaint.isAntiAlias = true; strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.color = withAlpha(Color.BLACK, a); strokePaint.strokeWidth = dp(5.5f)
        canvas.drawLine(cx - k, cy - k, cx + k, cy + k, strokePaint)
        canvas.drawLine(cx + k, cy - k, cx - k, cy + k, strokePaint)
        p.reset(); p.isAntiAlias = true; p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND
        p.color = withAlpha(Color.WHITE, a); p.strokeWidth = dp(3f)
        canvas.drawLine(cx - k, cy - k, cx + k, cy + k, p)
        canvas.drawLine(cx + k, cy - k, cx - k, cy + k, p)
    }

    private fun drawCaption(canvas: Canvas, text: String, media: RectF, a: Int) {
        val size = dp(42f)
        configText(textPaint, OverlayTheme.captionTypeface, size, Paint.Align.CENTER)
        configStroke(strokePaint, OverlayTheme.captionTypeface, size, Paint.Align.CENTER, dp(9f))
        val lines = wrap(text.uppercase(), textPaint, captionMaxW(media), 3)
        val lineH = size * 1.12f
        val startY = media.bottom - dp(26f) + lineH * 0.8f
        val cx = media.centerX()
        strokePaint.color = withAlpha(Color.BLACK, a)
        textPaint.color = withAlpha(Color.WHITE, a)
        for (i in lines.indices) {
            val y = startY + i * lineH
            canvas.drawText(lines[i], cx, y, strokePaint)
            canvas.drawText(lines[i], cx, y, textPaint)
        }
    }

    private fun drawAudioPanel(canvas: Canvas, rect: RectF, elapsed: Double, a: Int) {
        p.reset(); p.isAntiAlias = true
        p.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(OverlayTheme.audioTop, OverlayTheme.audioMid, OverlayTheme.audioBottom),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        p.alpha = a; canvas.drawRect(rect, p); p.shader = null
        val bars = 9; val bw = rect.width() * 0.018f; val gap = bw * 0.9f
        val total = bars * bw + (bars - 1) * gap; val maxH = rect.height() * 0.4f
        var x = rect.centerX() - total / 2; val baseY = rect.centerY() + maxH / 2
        p.reset(); p.isAntiAlias = true; p.color = withAlpha(OverlayTheme.green, a)
        for (i in 0 until bars) {
            val level = 0.2 + 0.8 * (0.5 + 0.5 * sin((elapsed + i * 0.7) * 3.0))
            val h = maxH * level.toFloat()
            canvas.drawRoundRect(RectF(x, baseY - h, x + bw, baseY), bw / 2, bw / 2, p)
            x += bw + gap
        }
    }

    // ───────────────────────── texte ─────────────────────────

    private fun configText(pt: Paint, tf: android.graphics.Typeface, size: Float, al: Paint.Align) {
        pt.reset(); pt.isAntiAlias = true; pt.typeface = tf; pt.textSize = size; pt.textAlign = al; pt.style = Paint.Style.FILL
    }
    private fun configStroke(pt: Paint, tf: android.graphics.Typeface, size: Float, al: Paint.Align, w: Float) {
        pt.reset(); pt.isAntiAlias = true; pt.typeface = tf; pt.textSize = size; pt.textAlign = al
        pt.style = Paint.Style.STROKE; pt.strokeWidth = w; pt.strokeJoin = Paint.Join.ROUND
    }

    private fun ellipsize(text: String, paint: Paint, maxW: Float): String {
        if (paint.measureText(text) <= maxW) return text
        var t = text
        while (t.isNotEmpty() && paint.measureText("$t…") > maxW) t = t.dropLast(1)
        return "$t…"
    }

    private fun captionLines(text: String, maxW: Float): Int {
        val pt = Paint(Paint.ANTI_ALIAS_FLAG)
        configText(pt, OverlayTheme.captionTypeface, dp(42f), Paint.Align.CENTER)
        return wrap(text.uppercase(), pt, maxW, 3).size.coerceAtLeast(1)
    }

    private fun wrap(text: String, paint: Paint, maxW: Float, maxLines: Int): List<String> {
        val words = text.split(" ")
        val lines = mutableListOf<String>()
        var cur = StringBuilder()
        for (w in words) {
            val trial = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(trial) <= maxW || cur.isEmpty()) cur = StringBuilder(trial)
            else { lines.add(cur.toString()); cur = StringBuilder(w); if (lines.size == maxLines - 1) break }
        }
        if (cur.isNotEmpty() && lines.size < maxLines) lines.add(cur.toString())
        if (lines.size == maxLines) {
            var last = lines[maxLines - 1]
            while (paint.measureText("$last…") > maxW && last.length > 1) last = last.dropLast(1)
            if (last != lines[maxLines - 1]) lines[maxLines - 1] = "$last…"
        }
        return lines
    }

    // ───────────────────────── animations ─────────────────────────

    class Anim(val opacity: Float, val scale: Float, val translateY: Float)

    private fun animation(elapsed: Double, duration: Double, fullscreen: Boolean, isVideo: Boolean): Anim {
        val inDur = 0.32; val exitDur = 0.22
        val noScale = fullscreen || isVideo
        if (elapsed < inDur) {
            val t = (elapsed / inDur).toFloat()
            val opacity = min(1.0, elapsed / 0.20).toFloat()
            if (noScale) return Anim(opacity, 1f, 0f)
            val b = backOut(t)
            return Anim(opacity, 0.88f + 0.12f * b, dp(24f) * (1 - b))
        }
        if (elapsed > duration) {
            val t = min(1.0, (elapsed - duration) / exitDur).toFloat()
            val e = t * t * t
            return Anim(1 - e, if (noScale) 1f else (1 - 0.05f * e), 0f)
        }
        return Anim(1f, 1f, 0f)
    }

    private fun backOut(t: Float): Float { val s = 1.5f; val p = t - 1; return 1 + p * p * ((s + 1) * p + s) }

    private fun withAlpha(color: Int, a255: Int): Int {
        val a = (Color.alpha(color) * a255 / 255).coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        const val EXIT_DURATION = 0.22
        const val IN_DURATION = 0.32
    }
}
