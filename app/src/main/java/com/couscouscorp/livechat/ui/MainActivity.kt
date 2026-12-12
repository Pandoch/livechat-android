package com.couscouscorp.livechat.ui

import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.couscouscorp.livechat.databinding.ActivityMainBinding
import com.couscouscorp.livechat.discord.Diag
import com.couscouscorp.livechat.linking.Account
import com.couscouscorp.livechat.linking.LinkException
import com.couscouscorp.livechat.linking.LinkPayload
import com.couscouscorp.livechat.R
import com.couscouscorp.livechat.linking.SecretStore
import com.couscouscorp.livechat.overlay.OverlayController
import com.couscouscorp.livechat.overlay.Prefs
import com.couscouscorp.livechat.service.OverlayService

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private var active: Account? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        active = SecretStore.load(this).lastOrNull()

        b.pasteBtn.setOnClickListener { pasteFromClipboard() }
        b.linkBtn.setOnClickListener { tryLink(b.linkInput.text.toString()) }
        b.toggleBtn.setOnClickListener { toggleService() }
        b.testBtn.setOnClickListener { OverlayService.test(this) }
        b.discordBtn.setOnClickListener { openDiscord() }
        b.permBtn.setOnClickListener { requestOverlayPermission() }
        b.unlinkBtn.setOnClickListener { active?.let { unlink(it) } }
        b.posLeft.setOnClickListener { setAlign(Prefs.Align.LEFT) }
        b.posCenter.setOnClickListener { setAlign(Prefs.Align.CENTER) }
        b.posRight.setOnClickListener { setAlign(Prefs.Align.RIGHT) }

        OverlayService.onStateChanged = { runOnUiThread { refreshLiveUi() } }

        handleIncoming(intent)
        requestNotificationsIfNeeded()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    override fun onDestroy() {
        OverlayController.removeView(b.preview)
        if (OverlayService.onStateChanged != null) OverlayService.onStateChanged = null
        super.onDestroy()
    }

    // ───────────────────────── affichage ─────────────────────────

    private fun render() {
        if (active == null) {
            b.linkScroll.visibility = android.view.View.VISIBLE
            b.liveRoot.visibility = android.view.View.GONE
            OverlayController.removeView(b.preview)
        } else {
            b.linkScroll.visibility = android.view.View.GONE
            b.liveRoot.visibility = android.view.View.VISIBLE
            b.preview.previewMode = true
            OverlayController.addView(b.preview)
            ensureServiceIfPossible()
            updateAlignButtons()
            refreshLiveUi()
        }
    }

    private fun setAlign(a: Prefs.Align) {
        Prefs.setLandscapeAlign(this, a)
        updateAlignButtons()
        // L'overlay lit la préférence à la frame suivante : la position change aussitôt.
    }

    private fun updateAlignButtons() {
        val cur = Prefs.landscapeAlign(this)
        b.posLeft.setBackgroundResource(if (cur == Prefs.Align.LEFT) R.drawable.bg_button_brand else R.drawable.bg_input)
        b.posCenter.setBackgroundResource(if (cur == Prefs.Align.CENTER) R.drawable.bg_button_brand else R.drawable.bg_input)
        b.posRight.setBackgroundResource(if (cur == Prefs.Align.RIGHT) R.drawable.bg_button_brand else R.drawable.bg_input)
    }

    private fun refreshLiveUi() {
        val canOverlay = Settings.canDrawOverlays(this)
        b.permCard.visibility = if (canOverlay) android.view.View.GONE else android.view.View.VISIBLE

        val running = OverlayService.running
        b.statusText.text = if (!canOverlay) "Autorise l'affichage pour démarrer"
        else OverlayService.lastStatus
        b.toggleBtn.text = if (running) "Mettre en pause" else "Reprendre l'écoute"

        // pastille d'état
        val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (OverlayService.isLive) Color.rgb(0, 255, 70) else Color.GRAY)
        }
        b.liveDot.background = dot

        b.diagText.text = formatDiag(OverlayService.diag, OverlayService.lastShown)
    }

    private fun formatDiag(d: Diag, lastShown: String?): String {
        val sb = StringBuilder()
        sb.append("Salons dump : ${d.dumpChannels} · messages lus : ${d.messagesRead} · livechats : ${d.livechatsSeen} · affichés : ${d.shown}")
        if (d.notForMe + d.tooOld + d.noAttachment > 0)
            sb.append("\nIgnorés — pas pour toi : ${d.notForMe} · trop vieux : ${d.tooOld} · sans pièce jointe : ${d.noAttachment}")
        if (d.emptyContent > 0)
            sb.append("\n⚠️ ${d.emptyContent} message(s) illisible(s) : active « Message Content Intent » du bot sur le portail Discord.")
        lastShown?.let { sb.append("\nDernier livechat : $it") }
        return sb.toString()
    }

    // ───────────────────────── liage ─────────────────────────

    private fun handleIncoming(intent: Intent?) {
        intent ?: return
        val raw: String? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.dataString
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            else -> null
        }
        if (!raw.isNullOrBlank()) tryLink(raw)
    }

    private fun tryLink(raw: String) {
        val payload = LinkPayload.extract(raw)
        if (payload == null) {
            showLinkError("Ce n'est pas un lien Livechat. Fais /link dans Discord, puis colle le lien ici.")
            return
        }
        try {
            val data = LinkPayload.parse(payload)
            val account = SecretStore.upsert(this, data, "Mon Livechat")
            active = account
            b.linkError.visibility = android.view.View.GONE
            // (re)démarre le service pour le nouveau compte
            if (OverlayService.running) OverlayService.stop(this)
            render()
            Toast.makeText(this, "Livechat lié ✓", Toast.LENGTH_SHORT).show()
        } catch (e: LinkException) {
            showLinkError(e.message ?: "Lien invalide.")
        }
    }

    private fun showLinkError(msg: String) {
        b.linkError.text = msg
        b.linkError.visibility = android.view.View.VISIBLE
    }

    private fun unlink(account: Account) {
        SecretStore.remove(this, account)
        OverlayService.stop(this)
        active = SecretStore.load(this).lastOrNull()
        render()
    }

    // ───────────────────────── service + permissions ─────────────────────────

    private fun ensureServiceIfPossible() {
        if (active != null && Settings.canDrawOverlays(this) && !OverlayService.running) {
            OverlayService.start(this)
            requestBatteryExemption()
        }
    }

    private fun toggleService() {
        if (!Settings.canDrawOverlays(this)) { requestOverlayPermission(); return }
        if (OverlayService.running) OverlayService.stop(this) else OverlayService.start(this)
        b.statusText.postDelayed({ refreshLiveUi() }, 300)
    }

    private fun requestOverlayPermission() {
        if (Settings.canDrawOverlays(this)) { ensureServiceIfPossible(); return }
        val i = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
        runCatching { startActivity(i) }
    }

    private fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                runCatching { requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 42) }
            }
        }
    }

    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }
            }
        }
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val txt = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (!txt.isNullOrBlank()) b.linkInput.setText(txt)
    }

    private fun openDiscord() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("discord://")))
        } catch (e: ActivityNotFoundException) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://discord.com/app"))) }
        }
    }
}
