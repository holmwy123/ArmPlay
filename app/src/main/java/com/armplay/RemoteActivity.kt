package com.armplay

import android.app.Activity
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The phone when ArmPlay is running on a TV or second screen: your games to pick from, a Settings button and quick controls.
 * Everything you choose here happens on the big screen (the full ArmPlay and the game are there); the Switch button hands the
 * controller to the other screen.
 */
class RemoteActivity : Activity() {
    companion object { @Volatile var instance: RemoteActivity? = null }

    private val ui = Handler(Looper.getMainLooper())
    private var all: List<Game> = emptyList()
    private var shown: List<Game> = emptyList()
    private var selId: String? = null
    private var query = ""
    private var controllerOnTv = true
    private lateinit var grid: GridView
    private lateinit var playing: LinearLayout
    private lateinit var playingName: TextView
    private lateinit var switchBtn: Button
    private lateinit var pickName: TextView
    private lateinit var playBtn: Button
    private lateinit var optBtn: Button
    private var prevArt: (() -> Unit)? = null
    private val bg = Color.parseColor("#0B0D12")
    private val panel = Color.parseColor("#1B1F29")
    private val accent = Color.parseColor("#7C5CFF")

    private fun dp(v: Float) = (v * resources.displayMetrics.density).toInt()
    private fun tv(): MainActivity? = MainActivity.instance

    private fun pill(label: String, strong: Boolean = false, onClick: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(Color.WHITE); textSize = 14f; typeface = Typeface.create(Typeface.SANS_SERIF, 600, false)
        background = GradientDrawable().apply { cornerRadius = dp(20f).toFloat(); setColor(if (strong) accent else panel) }
        minHeight = 0; minimumHeight = 0; setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this); Art.init(this)
        instance = this
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.let { it.hide(WindowInsets.Type.systemBars()); it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(dp(14f), dp(26f), dp(14f), dp(10f)) }

        // top: where to go on the big screen
        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(pill("Home") { tv()?.view?.remoteHome() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6f) })
        top.addView(pill("Library") { tv()?.view?.remoteLibrary() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6f) })
        top.addView(pill("Settings") { tv()?.view?.remoteSettings() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(6f) })
        switchBtn = pill("", true) { switchControl() }
        top.addView(switchBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.6f))
        root.addView(top)

        // the game that is playing on the big screen, with quick controls
        playing = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; visibility = View.GONE; setPadding(dp(12f), dp(10f), dp(12f), dp(10f))
            background = GradientDrawable().apply { cornerRadius = dp(14f).toFloat(); setColor(panel) }
        }
        playingName = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; typeface = Typeface.create(Typeface.SANS_SERIF, 700, false) }
        playing.addView(playingName)
        val quick = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun qb(label: String, f: () -> Unit) = pill(label) { f() }.also { quick.addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { topMargin = dp(8f); rightMargin = dp(5f) }) }
        qb("Quick menu") { HomeButtonService.instance?.quick?.show() }
        qb("Screenshot") { HomeButtonService.instance?.screenshotNow() }
        qb("Vol −") { (getSystemService(AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI) }
        qb("Vol +") { (getSystemService(AUDIO_SERVICE) as AudioManager).adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI) }
        qb("Close game") { val a = tv(); val g = a?.view?.gameById(Prefs.playing); if (a != null && g != null) a.closeGame(g) }
        playing.addView(quick)
        root.addView(playing, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })

        // search
        val search = EditText(this).apply {
            hint = "Search your games"; setHintTextColor(0x88FFFFFF.toInt()); setTextColor(Color.WHITE); textSize = 15f; isSingleLine = true
            background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat(); setColor(panel) }
            setPadding(dp(16f), dp(9f), dp(16f), dp(9f))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { query = s?.toString().orEmpty().trim(); refilter() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })

        // the games
        grid = GridView(this).apply {
            numColumns = GridView.AUTO_FIT; columnWidth = dp(104f); stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(8f); verticalSpacing = dp(10f); selector = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
            adapter = cells
            setOnItemClickListener { _, _, i, _ -> tapGame(shown.getOrNull(i) ?: return@setOnItemClickListener) }
            setOnItemLongClickListener { _, _, i, _ -> shown.getOrNull(i)?.let { selId = it.id; tv()?.view?.remoteOptions(it); cells.notifyDataSetChanged() }; true }
        }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(10f) })

        // bottom: the game you picked
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), dp(8f), dp(8f), dp(8f))
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(panel) }
        }
        pickName = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f; maxLines = 2; typeface = Typeface.create(Typeface.SANS_SERIF, 600, false); text = "Tap a game to show it on the big screen" }
        bottom.addView(pickName, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        optBtn = pill("Options") { currentPick()?.let { tv()?.view?.remoteOptions(it) } }
        bottom.addView(optBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6f) })
        playBtn = pill("Play", true) { currentPick()?.let { tv()?.view?.remotePlay(it) } }
        bottom.addView(playBtn)
        root.addView(bottom, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10f) })
        setContentView(root)

        prevArt = Art.onArt
        Art.onArt = { prevArt?.invoke(); cells.notifyDataSetChanged() }
        try { getSystemService(DisplayManager::class.java).registerDisplayListener(dl, ui) } catch (_: Exception) {}
        refresh()
    }

    private val dl = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) { ui.post { checkScreens() } }
        override fun onDisplayChanged(id: Int) {}
    }
    /** the second screen went away: ArmPlay comes back to this phone by itself, so this remote has nothing to remote */
    private fun checkScreens() { if (Screens.other(this, display?.displayId ?: 0) == null) finish() }

    private fun currentPick(): Game? = all.firstOrNull { it.id == selId }
    private fun tapGame(g: Game) {
        if (selId == g.id) { tv()?.view?.remotePlay(g) }           // tap the picked game again: play it
        else { selId = g.id; tv()?.view?.remoteSelect(g) }
        cells.notifyDataSetChanged(); updatePick()
    }
    private fun updatePick() {
        val g = currentPick()
        pickName.text = g?.name ?: "Tap a game to show it on the big screen"
        playBtn.isEnabled = g != null; optBtn.isEnabled = g != null
        playBtn.alpha = if (g != null) 1f else 0.4f; optBtn.alpha = if (g != null) 1f else 0.4f
    }

    private fun refilter() {
        shown = if (query.isEmpty()) all else all.filter { it.name.contains(query, true) }
        cells.notifyDataSetChanged()
    }
    /** the list of games and what is playing, kept up to date while this is open */
    private val tick = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 2500) }
    }
    private fun refresh() {
        val a = tv()
        if (a == null) { pickName.text = "ArmPlay isn’t open on the big screen"; return }
        val fresh = a.view.remoteGames()
        if (fresh.size != all.size || fresh.firstOrNull()?.id != all.firstOrNull()?.id) { all = fresh; refilter() } else all = fresh
        val pid = Prefs.playing
        val g = if (pid.isNotEmpty()) all.firstOrNull { it.id == pid } else null
        playing.visibility = if (g != null) View.VISIBLE else View.GONE
        if (g != null) playingName.text = "Playing on the big screen: ${g.name}"
        switchBtn.text = if (controllerOnTv) "Controller: big screen → phone" else "Controller: phone → big screen"
        updatePick()
    }

    /** the controller follows the screen that was last opened, so bringing the other screen’s app forward hands it over */
    private fun switchControl() {
        val a = tv() ?: return
        val tvId = a.myDisplayId(); val phoneId = display?.displayId ?: Display.DEFAULT_DISPLAY
        val target = if (controllerOnTv) phoneId else tvId
        try {
            val i: Intent = if (controllerOnTv) Intent(this, RemoteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                else {
                    val pkg = Prefs.p.getString("playingPkg", "") ?: ""
                    val game = if (Prefs.playing.isNotEmpty() && pkg.isNotEmpty()) packageManager.getLaunchIntentForPackage(pkg) else null
                    (game?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                        ?: Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
            startActivity(i, ActivityOptions.makeBasic().setLaunchDisplayId(target).toBundle())
            controllerOnTv = !controllerOnTv
        } catch (_: Exception) {}
        refresh()
    }

    private val cells = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(i: Int) = shown[i]
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val g = shown[i]
            val v = (old as? LinearLayout) ?: LinearLayout(this@RemoteActivity).apply {
                orientation = LinearLayout.VERTICAL; setPadding(dp(4f), dp(4f), dp(4f), dp(5f))
                val f = FrameLayout(this@RemoteActivity)
                f.addView(ImageView(this@RemoteActivity).apply { scaleType = ImageView.ScaleType.CENTER_CROP; id = 1 }, FrameLayout.LayoutParams(-1, -1))
                addView(f, LinearLayout.LayoutParams(-1, dp(if (Prefs.cardShape == 1) 96f else 140f)))
                addView(TextView(this@RemoteActivity).apply { id = 2; setTextColor(Color.WHITE); textSize = 11.5f; maxLines = 2; setPadding(dp(2f), dp(4f), dp(2f), 0) })
            }
            val img = v.findViewById<ImageView>(1); val name = v.findViewById<TextView>(2)
            val bm = Art.cover(g)
            if (bm != null) img.setImageBitmap(bm) else { img.setImageDrawable(null); img.setBackgroundColor(Color.parseColor("#232836")) }
            name.text = g.name
            v.background = GradientDrawable().apply { cornerRadius = dp(10f).toFloat(); setColor(if (g.id == selId) Color.parseColor("#33FFFFFF") else Color.TRANSPARENT); if (g.id == selId) setStroke(dp(2f), accent) }
            return v
        }
    }

    override fun onResume() { super.onResume(); ui.removeCallbacks(tick); ui.post(tick); checkScreens() }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }
    override fun onDestroy() {
        try { getSystemService(DisplayManager::class.java).unregisterDisplayListener(dl) } catch (_: Exception) {}
        Art.onArt = prevArt
        if (instance === this) instance = null
        tv()?.remoteClosed()
        super.onDestroy()
    }
}
