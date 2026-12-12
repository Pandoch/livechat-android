package com.couscouscorp.livechat.overlay

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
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
 * Dessine l'overlay au plus près de OverlayWindow.xaml / FrameComposer.swift.
 * Utilisé à la fois dans la fenêtre overlay (par-dessus les autres apps) et dans l'aperçu de l'app.
 *
 * En mode fenêtre, pour une VIDÉO, la zone média est laissée transparente : la vidéo est affichée
 * par une TextureView placée dessous par le service. En mode aperçu, on peint un fond + ▶.
 */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var previewMode: Boolean = false
    private var state: FrameState? = null

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun update(s: FrameState?) {
        state = s
        invalidate()
    }

    /** Rectangle média courant (en px, dans le repère de la vue), pour positionner la TextureView vidéo. */
    fun currentMediaRect(): RectF? {
        val st = state ?: return null
        val canvasW = width.toFloat(); val canvasH = height.toFloat()
        if (canvasW <= 0 || canvasH <= 0) return null
        val hasCaption = !st.media.event.fullscreen && st.media.event.text.isNotBlank()
        return computeLayout(st.media.naturalW, st.media.naturalH, canvasW, canvasH,
            st.media.event.fullscreen, hasCaption, st.media.kind == MediaKind.AUDIO).rect
    }

    fun currentCornerRadius(): Float {
        val st = state ?: return 0f
        val canvasW = width.toFloat(); val canvasH = height.toFloat()
        val hasCaption = !st.media.event.fullscreen && st.media.event.text.isNotBlank()
        return computeLayout(st.media.naturalW, st.media.naturalH, canvasW, canvasH,
            st.media.event.fullscreen, hasCaption, st.media.kind == MediaKind.AUDIO).radius
    }

    fun currentAnim(): Anim {
        val st = state ?: return Anim(0f, 1f, 0f)
        return animation(st.elapsed, st.duration, st.media.event.fullscreen, st.media.kind == MediaKind.VIDEO)
    }

    override fun onDraw(canvas: Canvas) {
        val st = state ?: return
        val ev = st.media.event
        val canvasW = width.toFloat(); val canvasH = height.toFloat()
        if (canvasW <= 0 || canvasH <= 0) return
        val fullscreen = ev.fullscreen
        val isVideoWindow = st.media.kind == MediaKind.VIDEO && !previewMode

        // Fond (plein écran noir ; aperçu : fond sombre ; fenêtre : transparent)
        if (fullscreen && !previewMode) {
            // en fenêtre, le noir plein écran est géré par la TextureView/fond ; on garde transparent
        } else if (previewMode) {
            canvas.drawColor(OverlayTheme.canvasBg)
        }

        val anim = animation(st.elapsed, st.duration, fullscreen, st.media.kind == MediaKind.VIDEO)
        val alpha255 = (anim.opacity * 255).toInt().coerceIn(0, 255)

        canvas.save()
        // scale + translation autour du centre
        canvas.translate(canvasW / 2f, canvasH / 2f)
        canvas.scale(anim.scale, anim.scale)
        canvas.translate(-canvasW / 2f, -canvasH / 2f + anim.translateY)

        val hasCaption = !fullscreen && ev.text.isNotBlank()
        val showHeader = !ev.noPseudo && !fullscreen
        val layout = computeLayout(st.media.naturalW, st.media.naturalH, canvasW, canvasH,
            fullscreen, hasCaption, st.media.kind == MediaKind.AUDIO)
        val media = layout.rect
        val radius = if (fullscreen) 0f else layout.radius

        // Ombre portée (mode normal)
        if (!fullscreen) {
            p.reset(); p.isAntiAlias = true
            p.color = Color.argb((0.5 * alpha255).toInt(), 0, 0, 0)
            p.setShadowLayer(canvasW * 0.03f, 0f, canvasH * 0.008f, Color.argb((0.5 * alpha255).toInt(), 0, 0, 0))
            canvas.drawRoundRect(RectF(media.left, media.top + 6, media.right, media.bottom + 6), radius, radius, p)
            p.clearShadowLayer()
        }

        // Cadre média (fond + clip arrondi). Pour la vidéo en fenêtre : on perce un trou transparent.
        val clip = Path().apply { addRoundRect(media, radius, radius, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)

        if (isVideoWindow) {
            // Rien dessiné dans la zone média : elle reste transparente, la TextureView
            // (placée dessous par le service) montre la vidéo au travers.
        } else {
            p.reset(); p.isAntiAlias = true
            p.color = withAlpha(OverlayTheme.frameBg, alpha255)
            canvas.drawRect(media, p)

            when (st.media.kind) {
                MediaKind.AUDIO -> drawAudioPanel(canvas, media, st.elapsed, alpha255)
                MediaKind.GIF -> st.media.gif?.let { g ->
                    val r = aspectFit(g.intrinsicWidth.toFloat(), g.intrinsicHeight.toFloat(), media)
                    g.alpha = alpha255
                    g.setBounds(r.left.toInt(), r.top.toInt(), r.right.toInt(), r.bottom.toInt())
                    g.draw(canvas)
                }
                MediaKind.VIDEO -> { // aperçu : indicateur ▶
                    drawPlayGlyph(canvas, media, alpha255)
                }
                MediaKind.IMAGE -> st.media.still?.let { drawBitmapFit(canvas, it, media, alpha255) }
            }
        }
        canvas.restore()

        // Barre de progression verte en bas du média
        val frac = if (st.duration > 0) (st.elapsed / st.duration).coerceIn(0.0, 1.0) else 0.0
        if (frac > 0) {
            val h = max(3f, canvasW * 0.007f)
            canvas.save()
            canvas.clipPath(clip)
            p.reset(); p.isAntiAlias = true
            p.color = withAlpha(OverlayTheme.green, (0.9 * alpha255).toInt())
            canvas.drawRect(media.left, media.bottom - h, media.left + media.width() * frac.toFloat(), media.bottom, p)
            canvas.restore()
        }

        // En-tête : pastille avatar (anneau vert) + pseudo, à cheval sur le bord haut
        if (showHeader) drawHeader(canvas, ev.sender, st.media.avatar, media, canvasW, alpha255)

        // Légende « meme » blanche contourée, chevauche le bas du média
        if (hasCaption) drawCaption(canvas, ev.text, media, canvasW, alpha255)

        canvas.restore()
    }

    // ───────────────────────── mise en page ─────────────────────────

    class Layout(val rect: RectF, val radius: Float)

    private fun computeLayout(natW0: Float, natH0: Float, canvasW: Float, canvasH: Float,
                              fullscreen: Boolean, hasCaption: Boolean, isAudio: Boolean): Layout {
        val natW = max(1f, natW0); val natH = max(1f, natH0)
        if (fullscreen) {
            val s = min(canvasW / natW, canvasH / natH)
            val w = natW * s; val h = natH * s
            return Layout(RectF((canvasW - w) / 2, (canvasH - h) / 2, (canvasW - w) / 2 + w, (canvasH - h) / 2 + h), 0f)
        }
        val side = canvasW * 0.045f
        val top = canvasH * 0.10f
        val bottom = if (hasCaption) canvasH * 0.16f else canvasH * 0.055f
        val maxW = canvasW - 2 * side
        val maxH = canvasH - top - bottom
        val maxUpscale = if (isAudio) 1.0f else 2.0f
        val scale = min(min(maxW / natW, maxH / natH), maxUpscale)
        var w = (natW * scale)
        var h = (natH * scale)
        if (w < canvasW * 0.3f) { val k = (canvasW * 0.3f) / w; w = canvasW * 0.3f; h = min(maxH, h * k) }
        val x = (canvasW - w) / 2
        val radius = max(14f, min(w, h) * 0.055f)
        return Layout(RectF(x, top, x + w, top + h), radius)
    }

    // ───────────────────────── éléments ─────────────────────────

    private fun aspectFit(w: Float, h: Float, rect: RectF): RectF {
        val s = min(rect.width() / w, rect.height() / h)
        val dw = w * s; val dh = h * s
        return RectF(rect.centerX() - dw / 2, rect.centerY() - dh / 2, rect.centerX() + dw / 2, rect.centerY() + dh / 2)
    }

    private fun drawBitmapFit(canvas: Canvas, bmp: Bitmap, rect: RectF, alpha255: Int) {
        val r = aspectFit(bmp.width.toFloat(), bmp.height.toFloat(), rect)
        p.reset(); p.isAntiAlias = true; p.isFilterBitmap = true; p.alpha = alpha255
        canvas.drawBitmap(bmp, null, r, p)
    }

    private fun drawPlayGlyph(canvas: Canvas, rect: RectF, alpha255: Int) {
        p.reset(); p.isAntiAlias = true
        p.color = withAlpha(Color.WHITE, (0.85 * alpha255).toInt())
        val cx = rect.centerX(); val cy = rect.centerY(); val s = min(rect.width(), rect.height()) * 0.12f
        val tri = Path().apply {
            moveTo(cx - s * 0.5f, cy - s); lineTo(cx - s * 0.5f, cy + s); lineTo(cx + s, cy); close()
        }
        canvas.drawPath(tri, p)
    }

    private fun drawHeader(canvas: Canvas, sender: String, avatar: Bitmap?, media: RectF, canvasW: Float, alpha255: Int) {
        val avatarSize = canvasW * 0.11f
        val pad = avatarSize * 0.09f
        val senderSize = avatarSize * 0.42f
        textPaint.reset(); textPaint.isAntiAlias = true
        textPaint.typeface = OverlayTheme.senderTypeface
        textPaint.textSize = senderSize
        textPaint.color = withAlpha(Color.WHITE, alpha255)
        val maxNameW = min(canvasW * 0.55f, 420f)
        val nameW = min(textPaint.measureText(sender), maxNameW)

        val pillH = avatarSize + pad * 2
        val pillW = pad + avatarSize + avatarSize * 0.22f + nameW + avatarSize * 0.38f
        val pillX = media.left + canvasW * 0.014f
        val pillY = media.top - pillH * 0.55f
        val pill = RectF(pillX, pillY, pillX + pillW, pillY + pillH)

        // Pastille
        p.reset(); p.isAntiAlias = true
        p.color = withAlpha(OverlayTheme.pillBg, alpha255); p.style = Paint.Style.FILL
        canvas.drawRoundRect(pill, pillH / 2, pillH / 2, p)
        p.color = withAlpha(OverlayTheme.pillBorder, alpha255); p.style = Paint.Style.STROKE; p.strokeWidth = 1f
        canvas.drawRoundRect(pill, pillH / 2, pillH / 2, p)

        // Avatar + anneau vert
        val av = RectF(pill.left + pad, pill.top + pad, pill.left + pad + avatarSize, pill.top + pad + avatarSize)
        p.reset(); p.isAntiAlias = true; p.color = withAlpha(OverlayTheme.avatarBg, alpha255); p.style = Paint.Style.FILL
        canvas.drawOval(av, p)
        if (avatar != null) {
            val shader = BitmapShader(avatar, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val s = max(av.width() / avatar.width, av.height() / avatar.height)
            val m = android.graphics.Matrix()
            m.setScale(s, s)
            m.postTranslate(av.centerX() - avatar.width * s / 2, av.centerY() - avatar.height * s / 2)
            shader.setLocalMatrix(m)
            p.reset(); p.isAntiAlias = true; p.alpha = alpha255; p.shader = shader
            canvas.drawOval(av, p)
            p.shader = null
        }
        val ring = OverlayTheme.greenRingWidthDp * resources.displayMetrics.density
        p.reset(); p.isAntiAlias = true; p.style = Paint.Style.STROKE; p.strokeWidth = ring
        p.color = withAlpha(OverlayTheme.green, alpha255)
        val inset = ring / 2
        canvas.drawOval(RectF(av.left + inset, av.top + inset, av.right - inset, av.bottom - inset), p)

        // Pseudo
        val fm = textPaint.fontMetrics
        val baseline = pill.centerY() - (fm.ascent + fm.descent) / 2
        val savedCount = canvas.save()
        canvas.clipRect(av.right + avatarSize * 0.22f, pill.top, av.right + avatarSize * 0.22f + nameW + 4, pill.bottom)
        canvas.drawText(sender, av.right + avatarSize * 0.22f, baseline, textPaint)
        canvas.restoreToCount(savedCount)
    }

    private fun drawCaption(canvas: Canvas, text: String, media: RectF, canvasW: Float, alpha255: Int) {
        val fontSize = canvasW * 0.072f
        textPaint.reset(); textPaint.isAntiAlias = true
        textPaint.typeface = OverlayTheme.captionTypeface
        textPaint.textSize = fontSize
        textPaint.textAlign = Paint.Align.CENTER
        val maxW = min(media.width() - 24f, min(canvasW - 40f, canvasW * 0.92f))

        val upper = text.uppercase()
        val lines = wrap(upper, textPaint, maxW, 3)
        val lineH = fontSize * 1.08f
        val totalH = lineH * lines.size
        val startY = media.bottom - fontSize * 0.75f + lineH * 0.8f
        val cx = media.centerX()

        strokePaint.reset(); strokePaint.isAntiAlias = true
        strokePaint.typeface = OverlayTheme.captionTypeface
        strokePaint.textSize = fontSize
        strokePaint.textAlign = Paint.Align.CENTER
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = fontSize * 0.16f
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.color = withAlpha(Color.BLACK, alpha255)

        textPaint.style = Paint.Style.FILL
        textPaint.color = withAlpha(Color.WHITE, alpha255)

        for (i in lines.indices) {
            val y = startY + i * lineH
            canvas.drawText(lines[i], cx, y, strokePaint)
            canvas.drawText(lines[i], cx, y, textPaint)
        }
    }

    private fun wrap(text: String, paint: Paint, maxW: Float, maxLines: Int): List<String> {
        val words = text.split(" ")
        val lines = mutableListOf<String>()
        var cur = StringBuilder()
        for (w in words) {
            val trial = if (cur.isEmpty()) w else "$cur $w"
            if (paint.measureText(trial) <= maxW || cur.isEmpty()) {
                cur = StringBuilder(trial)
            } else {
                lines.add(cur.toString()); cur = StringBuilder(w)
                if (lines.size == maxLines - 1) break
            }
        }
        if (cur.isNotEmpty() && lines.size < maxLines) lines.add(cur.toString())
        // Si dépassement, tronquer la dernière ligne avec …
        if (lines.size == maxLines) {
            var last = lines[maxLines - 1]
            while (paint.measureText("$last…") > maxW && last.length > 1) last = last.dropLast(1)
            if (last != lines[maxLines - 1]) lines[maxLines - 1] = "$last…"
        }
        return lines
    }

    private fun drawAudioPanel(canvas: Canvas, rect: RectF, elapsed: Double, alpha255: Int) {
        p.reset(); p.isAntiAlias = true
        p.shader = LinearGradient(rect.left, rect.top, rect.right, rect.bottom,
            intArrayOf(OverlayTheme.audioTop, OverlayTheme.audioMid, OverlayTheme.audioBottom),
            floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        p.alpha = alpha255
        canvas.drawRect(rect, p)
        p.shader = null

        val barCount = 9
        val barW = rect.width() * 0.018f
        val gap = barW * 0.9f
        val totalW = barCount * barW + (barCount - 1) * gap
        val maxBarH = rect.height() * 0.4f
        var x = rect.centerX() - totalW / 2
        val baseY = rect.centerY() + maxBarH / 2
        p.reset(); p.isAntiAlias = true; p.color = withAlpha(OverlayTheme.green, alpha255)
        for (i in 0 until barCount) {
            val t = elapsed + i * 0.7
            val level = 0.2 + 0.8 * (0.5 + 0.5 * sin(t * 3.0))
            val h = maxBarH * level.toFloat()
            canvas.drawRoundRect(RectF(x, baseY - h, x + barW, baseY), barW / 2, barW / 2, p)
            x += barW + gap
        }
        p.reset(); p.isAntiAlias = true; p.color = withAlpha(Color.WHITE, (0.9 * alpha255).toInt())
        val noteY = rect.top + rect.height() * 0.28f
        canvas.drawOval(RectF(rect.centerX() - rect.width() * 0.03f, noteY,
            rect.centerX() + rect.width() * 0.03f, noteY + rect.width() * 0.045f), p)
    }

    // ───────────────────────── animations ─────────────────────────

    class Anim(val opacity: Float, val scale: Float, val translateY: Float)

    private fun animation(elapsed: Double, duration: Double, fullscreen: Boolean, isVideo: Boolean): Anim {
        val inDur = 0.32
        val exitDur = 0.22
        val noScale = fullscreen || isVideo    // vidéo : fondu seul (reste aligné avec la TextureView)
        if (elapsed < inDur) {
            val t = (elapsed / inDur).toFloat()
            val opacity = min(1.0, elapsed / 0.20).toFloat()
            if (noScale) return Anim(opacity, 1f, 0f)
            val b = backOut(t)
            return Anim(opacity, 0.88f + 0.12f * b, 24f * (1 - b))
        }
        if (elapsed > duration) {
            val t = min(1.0, (elapsed - duration) / exitDur).toFloat()
            val e = t * t * t
            return Anim(1 - e, if (noScale) 1f else (1 - 0.05f * e), 0f)
        }
        return Anim(1f, 1f, 0f)
    }

    private fun backOut(t: Float): Float {
        val s = 1.5f
        val p = t - 1
        return 1 + p * p * ((s + 1) * p + s)
    }

    private fun withAlpha(color: Int, a255: Int): Int {
        val a = (Color.alpha(color) * a255 / 255).coerceIn(0, 255)
        return Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
    }

    companion object {
        const val EXIT_DURATION = 0.22
        const val IN_DURATION = 0.32
    }
}
