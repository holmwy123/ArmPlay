package com.armplay

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.IsoDep
import android.os.Bundle
import android.view.KeyEvent
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Join a party: hold your phone against the host's phone (NFC reader mode reads the card the host's Party screen is
 * playing), or paste the party link. Reader mode switches this phone's own card emulation off while it is on screen,
 * so the two phones don\u2019t fight over who is the card.
 */
class CouchJoinActivity : Activity(), NfcAdapter.ReaderCallback {
    private lateinit var info: TextView
    private var d = 1f
    private fun dp(v: Float) = (v * d).toInt()
    private fun bg(c: Int, stroke: Int = 0) = GradientDrawable().apply { setColor(c); cornerRadius = 14 * d; if (stroke != 0) setStroke(dp(1.5f), stroke) }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        CrashLog.install(this)
        d = resources.displayMetrics.density
        val col = LinearLayout(this); col.orientation = LinearLayout.VERTICAL; col.setBackgroundColor(0xFF0B0D12.toInt()); col.setPadding(dp(20f), dp(28f), dp(20f), dp(28f)); col.gravity = Gravity.CENTER_HORIZONTAL
        fun tv(s: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(this).apply { text = s; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER }
        fun btn(s: String, primary: Boolean, go: () -> Unit) = Button(this).apply { text = s; isAllCaps = false; textSize = 16f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
            background = if (primary) bg(0xFF3D7BFF.toInt()) else bg(0, 0x66FFFFFF); stateListAnimator = null; setOnClickListener { go() } }
        col.addView(tv("Join a party", 26f, bold = true))
        col.addView(tv("Open the Party screen on the host\u2019s phone, then hold the backs of the two phones together.", 15f, 0xB3FFFFFF.toInt()), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10f) })
        info = tv("", 15f, 0xFF9FD8FF.toInt()); info.background = bg(0x223D7BFF); info.setPadding(dp(14f), dp(12f), dp(14f), dp(12f))
        col.addView(info, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18f) })
        col.addView(btn("Type or paste the party code", false) { paste() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(18f) })
        col.addView(btn("Back", false) { finish() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8f) })
        setContentView(col)
    }

    override fun onResume() {
        super.onResume()
        val ad = NfcAdapter.getDefaultAdapter(this)
        if (ad == null) info.text = "This phone has no NFC. Paste the party link instead."
        else if (!ad.isEnabled) info.text = "NFC is off. Turn it on in the phone\u2019s settings, or paste the party link."
        else { info.text = "Ready: tap the host\u2019s phone now"; ad.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_SKIP_NDEF_CHECK, null) }
    }
    override fun onPause() { super.onPause(); try { NfcAdapter.getDefaultAdapter(this)?.disableReaderMode(this) } catch (_: Exception) {} }

    override fun onTagDiscovered(tag: Tag) {
        val iso = IsoDep.get(tag) ?: return
        try {
            iso.connect(); iso.timeout = 3000
            val r = iso.transceive(CouchNfcService.SELECT)
            if (r.size >= 2 && (r[r.size - 2].toInt() and 255) == 0x90 && (r[r.size - 1].toInt() and 255) == 0) {
                val j = JSONObject(String(r, 0, r.size - 2))
                val u = Uri.Builder().scheme("armplay").authority("couch").appendQueryParameter("h", j.getString("h")).appendQueryParameter("t", j.getString("t"))
                if (j.has("s")) { u.appendQueryParameter("s", j.getString("s")); u.appendQueryParameter("p", j.optString("p")) }
                runOnUiThread { startActivity(Intent(this, CouchGuestActivity::class.java).setData(u.build())); finish() }
            } else runOnUiThread { info.text = "That phone\u2019s Party screen isn\u2019t open. Open it and tap again" }
        } catch (e: Exception) { runOnUiThread { info.text = "Couldn\u2019t read it. Hold the phones still, back to back" } }
        finally { try { iso.close() } catch (_: Exception) {} }
    }

    private fun paste() {
        val e = EditText(this); e.hint = "Party code, e.g. 192.168.49.1 AB12CD34, or the link"; e.setSingleLine()
        AlertDialog.Builder(this).setTitle("Party link").setView(e).setPositiveButton("Join") { _, _ ->
            val u = try { Couch.parseCode(e.text.toString())?.let { Uri.parse(it) } } catch (_: Exception) { null }
            if (u == null || u.getQueryParameter("session") == null && u.getQueryParameter("t") == null) info.text = "That isn\u2019t a party link"
            else { startActivity(Intent(this, CouchGuestActivity::class.java).setData(u)); finish() }
        }.setNegativeButton("Cancel", null).show()
    }
    override fun onKeyDown(k: Int, e: KeyEvent): Boolean { if (k == KeyEvent.KEYCODE_BUTTON_B || k == KeyEvent.KEYCODE_ESCAPE) { finish(); return true }; return super.onKeyDown(k, e) }
}
