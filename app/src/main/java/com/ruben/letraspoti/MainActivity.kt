package com.ruben.letraspoti

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread

class MainActivity : Activity() {

    private val ui = Handler(Looper.getMainLooper())

    private lateinit var titleView: TextView
    private lateinit var artistView: TextView
    private lateinit var statusView: TextView
    private lateinit var offsetView: TextView
    private lateinit var scroll: ScrollView
    private lateinit var linesBox: LinearLayout
    private lateinit var permissionBox: LinearLayout
    private lateinit var tvButton: Button

    private var shownRevision = -1
    private var lines: List<LyricLine> = emptyList()
    private var lineViews: List<TextView> = emptyList()
    private var currentIndex = -1

    private val playerListener: () -> Unit = { ui.post { render() } }

    private val ticker = object : Runnable {
        override fun run() {
            if (!Player.running && hasAccess()) Player.start(this@MainActivity)
            updateHighlight()
            ui.postDelayed(this, 100)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        if (hasAccess()) {
            permissionBox.visibility = View.GONE
            scroll.visibility = View.VISIBLE
            NotificationListenerService.requestRebind(ComponentName(this, MediaListener::class.java))
            Player.start(this)
            Player.addListener(playerListener)
            Player.refresh()
            render()
            ui.post(ticker)
        } else {
            permissionBox.visibility = View.VISIBLE
            scroll.visibility = View.GONE
        }
    }

    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(ticker)
        Player.removeListener(playerListener)
    }

    private fun hasAccess(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: return false
        return enabled.contains(packageName)
    }

    private fun render() {
        if (Player.revision == shownRevision) return
        shownRevision = Player.revision
        titleView.text = Player.title
        artistView.text = Player.artist
        statusView.text = Player.status.orEmpty()
        statusView.visibility = if (Player.status == null) View.GONE else View.VISIBLE
        val l = Player.lyrics
        setLines(l?.synced.orEmpty(), if (l?.synced == null) l?.plain else null)
    }

    private fun setLines(newLines: List<LyricLine>, plain: String?) {
        lines = newLines
        currentIndex = -1
        linesBox.removeAllViews()
        if (plain != null) {
            linesBox.setPadding(0, dp(16), 0, dp(80))
            linesBox.addView(lineView(plain, 0).apply { setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricSize() * 0.75f); setLineSpacing(0f, 1.2f) })
            lineViews = emptyList()
            scroll.scrollTo(0, 0)
            return
        }
        linesBox.setPadding(0, dp(200), 0, dp(400))
        lineViews = newLines.mapIndexed { i, l ->
            lineView(l.text.ifBlank { "♪" }, i).also { linesBox.addView(it) }
        }
        scroll.scrollTo(0, 0)
        updateHighlight()
    }

    private fun lineView(text: String, index: Int) = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricSize())
        typeface = Typeface.DEFAULT_BOLD
        setTextColor(DIM)
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(8), dp(10), dp(8), dp(10))
        setOnClickListener { lines.getOrNull(index)?.let { Player.seek(it.timeMs) } }
    }

    private fun lyricSize(): Float {
        val sw = resources.configuration.smallestScreenWidthDp
        return if (sw >= 600) 38f else 26f
    }

    private fun updateHighlight() {
        if (lines.isEmpty()) return
        val pos = Player.position() + Player.offsetMs
        var idx = -1
        for (i in lines.indices) if (lines[i].timeMs <= pos) idx = i else break
        if (idx == currentIndex) return
        lineViews.getOrNull(currentIndex)?.setTextColor(DIM)
        currentIndex = idx
        val v = lineViews.getOrNull(idx) ?: return
        v.setTextColor(Color.WHITE)
        v.post {
            val target = v.top + linesBox.top - scroll.height / 3
            scroll.smoothScrollTo(0, target.coerceAtLeast(0))
        }
    }

    private fun changeOffset(delta: Long) {
        Player.setOffset(this, Player.offsetMs + delta)
        offsetView.text = offsetLabel()
        lineViews.forEach { it.setTextColor(DIM) }
        currentIndex = -1
        updateHighlight()
    }

    private fun offsetLabel() = "Desfase %+.1fs".format(Player.offsetMs / 1000f)

    private fun sendToTv() {
        val url = TvServer.address()
        if (url == null) {
            Toast.makeText(this, "Conéctate al Wi-Fi de casa", Toast.LENGTH_LONG).show()
            return
        }
        TvServer.ensure(this)
        val prefs = getSharedPreferences("prefs", MODE_PRIVATE)
        tvButton.isEnabled = false
        tvButton.text = "Buscando tele…"
        thread {
            val ip = LgTv.discover(this) ?: prefs.getString("tv_ip", null)
            if (ip == null) {
                ui.post { tvButton.isEnabled = true; tvButton.text = "Mandar a TV"; askTvIp(url) }
                return@thread
            }
            ui.post { tvButton.text = "Acepta el aviso en la tele…" }
            val err = LgTv.open(this, ip, url)
            if (err == null) prefs.edit().putString("tv_ip", ip).apply()
            ui.post {
                tvButton.isEnabled = true
                tvButton.text = "Mandar a TV"
                Toast.makeText(this, err ?: "Abierto en la tele", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun askTvIp(url: String) {
        val input = EditText(this).apply { hint = "192.168.1.xx" }
        AlertDialog.Builder(this)
            .setTitle("No encuentro la tele")
            .setMessage("Escribe la IP de la LG, o abre $url en su navegador.")
            .setView(input)
            .setPositiveButton("Conectar") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isNotEmpty()) {
                    getSharedPreferences("prefs", MODE_PRIVATE).edit().putString("tv_ip", ip).apply()
                    sendToTv()
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(BG)
            setPadding(dp(24), dp(32), dp(24), dp(8))
            fitsSystemWindows = true
        }
        titleView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (resources.configuration.smallestScreenWidthDp >= 600) 28f else 22f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_HORIZONTAL
            maxLines = 2
        }
        artistView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#B3FFFFFF"))
            gravity = Gravity.CENTER_HORIZONTAL
        }
        statusView = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTextColor(Color.parseColor("#80FFFFFF"))
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(24), 0, 0)
        }
        linesBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(200), 0, dp(400))
        }
        scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(linesBox)
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        offsetView = TextView(this).apply {
            text = offsetLabel()
            setTextColor(Color.parseColor("#80FFFFFF"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnLongClickListener { changeOffset(-Player.offsetMs); true }
        }
        tvButton = smallButton("Mandar a TV") { sendToTv() }
        val gap = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) }
        bar.addView(offsetView)
        bar.addView(smallButton("−0.5s") { changeOffset(-500) }, gap)
        bar.addView(smallButton("+0.5s") { changeOffset(500) }, gap)
        val wide = resources.configuration.smallestScreenWidthDp >= 600
        if (wide) bar.addView(tvButton, gap)

        permissionBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(48), 0, 0)
            addView(TextView(context).apply {
                text = "Para leer lo que suena en Spotify, activa el acceso a notificaciones para LetraSpoti."
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                setTextColor(Color.WHITE)
            })
            addView(Button(context).apply {
                text = "Dar acceso"
                setOnClickListener { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            })
        }

        root.addView(titleView)
        root.addView(artistView)
        root.addView(statusView)
        root.addView(permissionBox)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        if (!wide) root.addView(tvButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
        root.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
        val maxW = dp(900)
        root.addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
            val side = ((r - l - maxW) / 2).coerceAtLeast(dp(28))
            if (v.paddingLeft != side) v.post { v.setPadding(side, v.paddingTop, side, v.paddingBottom) }
        }
        setContentView(root)
    }

    private fun smallButton(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private val BG = Color.parseColor("#121212")
        private val DIM = Color.parseColor("#55FFFFFF")
    }
}
