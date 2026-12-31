package com.raj.shadowplayer

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.Size
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/** The library: scans the phone for videos (all formats Android knows), lists them, opens the player. */
class MainActivity : AppCompatActivity() {

    private val pool = Executors.newFixedThreadPool(3)
    private val thumbs = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8L).toInt().coerceAtLeast(1024 * 1024)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val prefs by lazy { getSharedPreferences("shadowplayer", Context.MODE_PRIVATE) }

    private var all: List<VideoItem> = emptyList()
    private var openFolder: String? = null
    private var foldersMode = false
    private var query = ""
    private var sortMode = 0          // 0 newest, 1 name, 2 size, 3 length
    private var scanning = false
    private var filterMode = 0        // 0 all videos, 1 recently played, 2 favorites, 3 new (never watched)
    private var favs: Set<String> = emptySet()

    private lateinit var titleView: TextView
    private lateinit var searchBox: EditText
    private lateinit var list: RecyclerView
    private lateinit var emptyBox: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var emptyBtn: Button
    private lateinit var foldersBtn: ImageView
    private val chips = ArrayList<LinearLayout>()
    private var columns = 2
    private val adapter: LobbyAdapter = LobbyAdapter(object : LobbyAdapter.Host {
        override fun isFavorite(v: VideoItem) = favs.contains(v.key)
        override fun toggleFavorite(v: VideoItem) = flipFavorite(v)
        override fun watched(v: VideoItem) = Library.watched(this@MainActivity, v.key, v.durationMs)
        override fun positionMs(v: VideoItem) = prefs.getLong("pos_" + v.key, 0L)
        override fun loadThumb(v: VideoItem, iv: ImageView, width: Int, height: Int) = this@MainActivity.loadThumb(v, iv, width, height)
        override fun play(v: VideoItem, from: List<VideoItem>?) = playSingle(v, from)
        override fun openFolder(name: String) { openFolder = name; rebuild(); list.scrollToPosition(0) }
        override fun menu(v: VideoItem, anchor: View) = showVideoMenu(v, anchor)
    })

    private val askNotifDl = registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ -> }

    private val askPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
        if (hasPerm()) scan() else showEmpty("File access is needed to list your videos.", true)
    }

    private fun neededPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_VIDEO) else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)

    private fun hasPerm(): Boolean = neededPerms().all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun brand(): CharSequence = android.text.SpannableString("ox play").apply {
        setSpan(StackedOx(), 0, 2, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    /** Draws "ox" standing upright: a red o on top of a blue x. */
    private class StackedOx : android.text.style.ReplacementSpan() {
        private fun letters(paint: android.graphics.Paint) = android.graphics.Paint(paint).apply { textSize = paint.textSize * 0.92f }

        override fun getSize(paint: android.graphics.Paint, text: CharSequence?, start: Int, end: Int, fm: android.graphics.Paint.FontMetricsInt?): Int {
            if (fm != null) paint.getFontMetricsInt(fm)
            val p = letters(paint)
            return kotlin.math.ceil(maxOf(p.measureText("o"), p.measureText("x"))).toInt()
        }

        override fun draw(canvas: android.graphics.Canvas, text: CharSequence?, start: Int, end: Int, x: Float,
                          top: Int, y: Int, bottom: Int, paint: android.graphics.Paint) {
            val p = letters(paint)
            p.textAlign = android.graphics.Paint.Align.CENTER
            val mid = x + maxOf(p.measureText("o"), p.measureText("x")) / 2f
            p.color = Color.parseColor("#FF3B4E")
            canvas.drawText("o", mid, y - paint.textSize * 0.36f, p)
            p.color = Color.parseColor("#2F7BFF")
            canvas.drawText("x", mid, y + paint.textSize * 0.17f, p)
        }
    }

    private val askDelete = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == RESULT_OK) {
            // Android 10 only grants access here, so the delete has to run again
            if (android.os.Build.VERSION.SDK_INT == 29) pendingDelete?.let { removeFile(it) } else afterDelete()
        }
        pendingDelete = null
    }
    private var pendingDelete: VideoItem? = null

    private fun deleteVideo(v: VideoItem) {
        pendingDelete = v
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            // Android shows its own "delete this video?" box
            try {
                val pi = android.provider.MediaStore.createDeleteRequest(contentResolver, listOf(v.uri))
                askDelete.launch(androidx.activity.result.IntentSenderRequest.Builder(pi.intentSender).build())
            } catch (e: Exception) {
                Toast.makeText(this, "Could not delete this video", Toast.LENGTH_SHORT).show()
            }
        } else {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Delete this video?").setMessage(v.name)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete") { _, _ -> removeFile(v) }.show()
        }
    }

    private fun removeFile(v: VideoItem) {
        try {
            if (contentResolver.delete(v.uri, null, null) > 0) afterDelete()
        } catch (e: SecurityException) {
            val r = e as? android.app.RecoverableSecurityException
            if (r != null) askDelete.launch(androidx.activity.result.IntentSenderRequest.Builder(r.userAction.actionIntent.intentSender).build())
            else Toast.makeText(this, "Could not delete this video", Toast.LENGTH_SHORT).show()
        }
    }

    private fun afterDelete() {
        Toast.makeText(this, "Video deleted", Toast.LENGTH_SHORT).show()
        scan()
    }

    // full screen lobby: the status bar (time, battery) stays hidden; swipe down to peek
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(androidx.core.view.WindowInsetsCompat.Type.statusBars() or androidx.core.view.WindowInsetsCompat.Type.captionBar())
        }
    }

    /** Small "press in, bounce back" feedback for anything tappable. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun springy(v: View) {
        v.setOnTouchListener { b, e ->
            if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN)
                b.animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
            else if (e.actionMasked == android.view.MotionEvent.ACTION_UP || e.actionMasked == android.view.MotionEvent.ACTION_CANCEL)
                b.animate().scaleX(1f).scaleY(1f).setDuration(280)
                    .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            false
        }
    }

    private fun iconBtn(iconRes: Int, desc: String, onClick: (View) -> Unit): ImageView {
        val t = ImageView(this)
        t.setImageResource(iconRes)
        t.setColorFilter(Color.WHITE)
        t.scaleType = ImageView.ScaleType.CENTER_INSIDE
        t.setPadding(dp(11), dp(11), dp(11), dp(11))
        t.contentDescription = desc
        val ta = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        t.background = ta.getDrawable(0)
        ta.recycle()
        t.setOnClickListener { onClick(it) }
        return t
    }

    private fun makeChip(iconRes: Int, label: String, mode: Int): LinearLayout {
        val c = LinearLayout(this)
        c.orientation = LinearLayout.HORIZONTAL
        c.gravity = Gravity.CENTER_VERTICAL
        c.setPadding(dp(12), 0, dp(14), 0)
        val ic = ImageView(this)
        ic.setImageResource(iconRes)
        ic.tag = "ic"
        c.addView(ic, LinearLayout.LayoutParams(dp(18), dp(18)))
        val tv = TextView(this)
        tv.text = label
        tv.tag = "tx"
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
        tv.setPadding(dp(6), 0, 0, 0)
        c.addView(tv)
        c.contentDescription = label
        c.setOnClickListener { setFilter(mode) }
        return c
    }

    private fun styleChips() {
        for ((i, c) in chips.withIndex()) {
            val on = i == filterMode
            val bg = GradientDrawable()
            bg.cornerRadius = dp(20).toFloat()
            if (on) {
                bg.setColor(ContextCompat.getColor(this, R.color.accent))
            } else {
                bg.setColor(ContextCompat.getColor(this, R.color.surface))
                bg.setStroke(dp(1), ContextCompat.getColor(this, R.color.border))
            }
            c.background = bg
            val fg = if (on) Color.parseColor("#FFFFFF") else ContextCompat.getColor(this, R.color.text)
            (c.findViewWithTag<ImageView>("ic")).setColorFilter(if (i == 2 && !on) Color.parseColor("#FF3B4E") else fg)
            (c.findViewWithTag<TextView>("tx")).setTextColor(fg)
        }
    }

    private fun setFilter(mode: Int) {
        filterMode = mode
        openFolder = null
        rebuild()
        list.scrollToPosition(0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sortMode = prefs.getInt("lib_sort", 0)
        foldersMode = prefs.getBoolean("lib_folders", false)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.parseColor("#0E1B45"), Color.parseColor("#050813"), Color.parseColor("#03040A")))

        val bar = LinearLayout(this)
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.setPadding(dp(16), dp(8), dp(8), dp(8))
        titleView = TextView(this)
        titleView.text = brand()
        titleView.setTextColor(Color.WHITE)
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 21f)
        titleView.setTypeface(titleView.typeface, android.graphics.Typeface.BOLD)
        titleView.maxLines = 1
        titleView.ellipsize = TextUtils.TruncateAt.END
        androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(titleView, 12, 22, 1, TypedValue.COMPLEX_UNIT_SP)
        titleView.gravity = Gravity.CENTER_VERTICAL
        bar.addView(titleView, LinearLayout.LayoutParams(0, dp(40), 1f))
        bar.addView(iconBtn(R.drawable.ic_youtube, "Play a YouTube link") { showYoutubeDialog() }, LinearLayout.LayoutParams(dp(44), dp(48)))
        bar.addView(iconBtn(R.drawable.ic_search, "Search") { toggleSearch() }, LinearLayout.LayoutParams(dp(44), dp(48)))
        foldersBtn = iconBtn(R.drawable.ic_folder, "Folders / all videos") { toggleFolders() }
        bar.addView(foldersBtn, LinearLayout.LayoutParams(dp(44), dp(48)))
        bar.addView(iconBtn(R.drawable.ic_sort, "Sort") { showSortMenu(it) }, LinearLayout.LayoutParams(dp(44), dp(48)))
        bar.addView(iconBtn(R.drawable.ic_more_vert, "More") { showMoreMenu(it) }, LinearLayout.LayoutParams(dp(44), dp(48)))
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        searchBox = EditText(this)
        searchBox.hint = "Search videos"
        searchBox.setHintTextColor(Color.argb(120, 255, 255, 255))
        searchBox.setTextColor(Color.WHITE)
        searchBox.setSingleLine(true)
        searchBox.visibility = View.GONE
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                rebuild()
            }
        })
        val sl = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        sl.setMargins(dp(16), 0, dp(16), dp(4))
        root.addView(searchBox, sl)

        // filter chips: All / Recent / Favorites
        chips.add(makeChip(R.drawable.ic_video_all, "All", 0))
        chips.add(makeChip(R.drawable.ic_history, "Recent", 1))
        chips.add(makeChip(R.drawable.ic_heart_filled, "Favorites", 2))
        chips.add(makeChip(R.drawable.ic_new, "New", 3))
        val chipRow = LinearLayout(this)
        chipRow.orientation = LinearLayout.HORIZONTAL
        chipRow.setPadding(dp(16), dp(2), dp(16), dp(8))
        for (c in chips) {
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36))
            lp.setMargins(0, 0, dp(8), 0)
            chipRow.addView(c, lp)
        }
        val chipScroll = HorizontalScrollView(this)
        chipScroll.isHorizontalScrollBarEnabled = false
        chipScroll.addView(chipRow)
        root.addView(chipScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        styleChips()
        for (i in 1 until bar.childCount) {
            bar.getChildAt(i).background = android.graphics.drawable.InsetDrawable(GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0x14FFFFFF) }, dp(4))
            bar.getChildAt(i).setPadding(dp(11), dp(12), dp(11), dp(12))
            springy(bar.getChildAt(i))
        }
        chips.forEach { springy(it) }

        val body = FrameLayout(this)
        list = RecyclerView(this)
        // two thumbnails per line on a phone, 2 to 4 on a tablet
        val widthDp = resources.configuration.screenWidthDp
        columns = if (widthDp < 600) 2 else (widthDp / 300).coerceIn(2, 4)
        val grid = GridLayoutManager(this, columns)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int = adapter.spanOf(position, columns)
        }
        list.layoutManager = grid
        list.adapter = adapter
        list.clipToPadding = false
        list.setPadding(dp(8), dp(4), dp(8), dp(24))
        body.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        emptyBox = LinearLayout(this)
        emptyBox.orientation = LinearLayout.VERTICAL
        emptyBox.gravity = Gravity.CENTER
        emptyBox.setPadding(dp(32), dp(32), dp(32), dp(32))
        emptyText = TextView(this)
        emptyText.setTextColor(Color.argb(200, 255, 255, 255))
        emptyText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        emptyText.gravity = Gravity.CENTER
        emptyBtn = Button(this)
        emptyBtn.text = "Allow file access"
        emptyBtn.isAllCaps = false
        emptyBtn.setOnClickListener { askPerm.launch(neededPerms()) }
        emptyBox.addView(emptyText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        emptyBox.addView(emptyBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        emptyBox.visibility = View.GONE
        body.addView(emptyBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        // draw up to the very top edge (no black strip); keep clear of the camera hole, navigation bar and keyboard
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.displayCutout() or
                androidx.core.view.WindowInsetsCompat.Type.navigationBars() or androidx.core.view.WindowInsetsCompat.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (searchBox.visibility == View.VISIBLE) {
                    toggleSearch()
                } else if (filterMode != 0) {
                    setFilter(0)
                } else if (openFolder != null && foldersMode) {
                    openFolder = null
                    rebuild()
                } else {
                    finish()
                }
            }
        })

        if (hasPerm()) scan() else askPerm.launch(neededPerms())
        if (savedInstanceState == null) handleIncoming(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncoming(intent)
    }

    // ------------------------------------------------------------------ YouTube links

    /** A YouTube link shared to ShadowPlayer (Share menu) or opened with it. */
    private fun handleIncoming(i: Intent?) {
        if (i == null) return
        val text: String = when (i.action) {
            Intent.ACTION_SEND -> i.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> i.dataString
            else -> null
        } ?: return
        val id = YouTube.extractId(text)
        if (id != null) {
            playYoutube(id, null)
        } else if (i.action == Intent.ACTION_SEND) {
            Toast.makeText(this, "No YouTube link found in the shared text", Toast.LENGTH_LONG).show()
        }
    }

    private fun playYoutube(id: String, title: String?) {
        val item = VideoItem("yt_$id", Uri.parse(YouTube.pageUrl(id)), title ?: "YouTube video", 0L, 0L, "YouTube", System.currentTimeMillis(), null)
        Playlist.items = listOf(item)
        Playlist.index = 0
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun clipboardLink(): String {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: ""
            if (YouTube.extractId(t) != null) t else ""
        } catch (e: Exception) {
            ""
        }
    }

    // ===== YT_DIALOG_BEGIN: "Play a YouTube link" window (thumbnails, Recent + Favourites) =====

    /** A rounded 16:9 thumbnail with a YouTube-icon placeholder (shown until/unless the picture loads) and a small play disc. */
    private fun ytThumb(id: String, discDp: Int): FrameLayout {
        val box = FrameLayout(this)
        val bg = GradientDrawable()
        bg.setColor(Color.parseColor("#0C1226"))
        bg.cornerRadius = dp(10).toFloat()
        box.background = bg
        box.clipToOutline = true
        val ph = ImageView(this)
        ph.setImageResource(R.drawable.ic_youtube)
        ph.setColorFilter(Color.argb(90, 255, 255, 255))
        box.addView(ph, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        val img = ImageView(this)
        img.scaleType = ImageView.ScaleType.CENTER_CROP
        box.addView(img, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        YtThumbs.load(this, id, img)
        val scrim = View(this)
        scrim.setBackgroundColor(Color.argb(60, 0, 0, 0))
        box.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val disc = FrameLayout(this)
        val dbg = GradientDrawable()
        dbg.shape = GradientDrawable.OVAL
        dbg.setColor(ContextCompat.getColor(this, R.color.accent))
        disc.background = dbg
        val pi = ImageView(this)
        pi.setImageResource(R.drawable.ic_play)
        pi.setColorFilter(Color.parseColor("#FFFFFF"))
        disc.addView(pi, FrameLayout.LayoutParams(dp(discDp * 2 / 3), dp(discDp * 2 / 3), Gravity.CENTER))
        box.addView(disc, FrameLayout.LayoutParams(dp(discDp), dp(discDp), Gravity.CENTER))
        return box
    }

    /** Pick a picture size, then press Download. Does not change the streaming quality. */
    private fun pickDownloadQuality(id: String, title: String, onStarted: () -> Unit) {
        if (DownloadService.isBusy(id)) {
            Toast.makeText(this, "Already downloading this video", Toast.LENGTH_SHORT).show()
            return
        }
        val heights = intArrayOf(144, 240, 360, 480, 720, 1080)
        var chosen = heights.indexOf(YouTube.maxHeight(this)).coerceAtLeast(0)
        val labels = heights.map { it.toString() + "p" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(if (Offline.get(this, id) != null) "Download again (replaces the saved copy)" else "Download quality")
            .setSingleChoiceItems(labels, chosen) { _, i -> chosen = i }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Download") { _, _ ->
                if (Build.VERSION.SDK_INT >= 33 &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    askNotifDl.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                try {
                    DownloadService.start(this, id, title, heights[chosen])
                    Toast.makeText(this, "Saving " + labels[chosen] + " for offline play...", Toast.LENGTH_LONG).show()
                    onStarted()
                } catch (e: Exception) {
                    Toast.makeText(this, "Could not start the download", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    private fun showYoutubeDialog() {
        val act = this
        val textC = ContextCompat.getColor(act, R.color.text)
        val subC = ContextCompat.getColor(act, R.color.sub)
        val accent = ContextCompat.getColor(act, R.color.accent)
        val surf = ContextCompat.getColor(act, R.color.surface)
        val surf2 = ContextCompat.getColor(act, R.color.surface2)
        val borderC = ContextCompat.getColor(act, R.color.border)
        val pink = Color.parseColor("#FF3B4E")
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        fun shape(fill: Int, stroke: Int?, radiusDp: Int): GradientDrawable {
            val g = GradientDrawable()
            g.setColor(fill)
            g.cornerRadius = dp(radiusDp).toFloat()
            if (stroke != null) g.setStroke(dp(1), stroke)
            return g
        }
        fun heartIcon(h: ImageView, on: Boolean) {
            h.setImageResource(if (on) R.drawable.ic_heart_filled else R.drawable.ic_heart)
            h.setColorFilter(if (on) pink else Color.argb(170, 255, 255, 255))
        }
        fun knownTitle(id: String): String? =
            (YouTube.history(act) + YouTube.favorites(act)).firstOrNull { it.id == id }?.title

        val col = LinearLayout(act)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(dp(18), dp(18), dp(18), dp(6))

        // header: YouTube icon + title
        val header = LinearLayout(act)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val hIc = ImageView(act)
        hIc.setImageResource(R.drawable.ic_youtube)
        hIc.setColorFilter(Color.parseColor("#FF3B30"))
        header.addView(hIc, LinearLayout.LayoutParams(dp(30), dp(30)))
        val hTx = TextView(act)
        hTx.text = "Play a YouTube link"
        hTx.setTextColor(textC)
        hTx.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        hTx.setTypeface(hTx.typeface, android.graphics.Typeface.BOLD)
        hTx.setPadding(dp(10), 0, 0, 0)
        header.addView(hTx)
        col.addView(header, LinearLayout.LayoutParams(MATCH, WRAP))

        // link field with a clear button
        val input = EditText(act)
        input.hint = "Paste a YouTube link"
        input.setSingleLine(true)
        input.inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
        input.background = null
        input.setTextColor(textC)
        input.setHintTextColor(subC)
        input.setPadding(dp(4), dp(12), dp(4), dp(12))
        input.setText(clipboardLink())
        input.setSelection(input.text.length)
        val inputRow = LinearLayout(act)
        inputRow.orientation = LinearLayout.HORIZONTAL
        inputRow.gravity = Gravity.CENTER_VERTICAL
        inputRow.setPadding(dp(12), 0, dp(6), 0)
        inputRow.background = shape(surf2, borderC, 14)
        inputRow.addView(input, LinearLayout.LayoutParams(0, WRAP, 1f))
        val clearBtn = ImageView(act)
        clearBtn.setImageResource(R.drawable.ic_close)
        clearBtn.setColorFilter(subC)
        clearBtn.setPadding(dp(8), dp(8), dp(8), dp(8))
        clearBtn.contentDescription = "Clear"
        clearBtn.setOnClickListener { input.setText("") }
        inputRow.addView(clearBtn, LinearLayout.LayoutParams(dp(36), dp(36)))
        val inLp = LinearLayout.LayoutParams(MATCH, WRAP)
        inLp.setMargins(0, dp(14), 0, 0)
        col.addView(inputRow, inLp)

        // preview of the pasted link (thumbnail + title + heart)
        val preview = LinearLayout(act)
        preview.orientation = LinearLayout.HORIZONTAL
        preview.gravity = Gravity.CENTER_VERTICAL
        preview.setPadding(dp(8), dp(8), dp(4), dp(8))
        preview.background = shape(Color.parseColor("#1A2347"), borderC, 14)
        preview.visibility = View.GONE
        val prevThumb = FrameLayout(act)
        preview.addView(prevThumb, LinearLayout.LayoutParams(dp(96), dp(54)))
        val prevTitle = TextView(act)
        prevTitle.setTextColor(textC)
        prevTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        prevTitle.maxLines = 2
        prevTitle.ellipsize = TextUtils.TruncateAt.END
        val ptLp = LinearLayout.LayoutParams(0, WRAP, 1f)
        ptLp.setMargins(dp(12), 0, dp(4), 0)
        preview.addView(prevTitle, ptLp)
        val prevHeart = ImageView(act)
        prevHeart.setPadding(dp(10), dp(10), dp(10), dp(10))
        prevHeart.contentDescription = "Add to favourites"
        preview.addView(prevHeart, LinearLayout.LayoutParams(dp(44), dp(44)))
        val pvLp = LinearLayout.LayoutParams(MATCH, WRAP)
        pvLp.setMargins(0, dp(10), 0, 0)
        col.addView(preview, pvLp)

        // picture quality pill (same behaviour as before)
        val heights = intArrayOf(144, 240, 360, 480, 720, 1080)
        val qBtn = TextView(act)
        qBtn.gravity = Gravity.CENTER
        qBtn.setTextColor(textC)
        qBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        qBtn.setPadding(dp(12), dp(12), dp(12), dp(12))
        qBtn.background = shape(surf2, borderC, 14)
        var onQualityChanged: () -> Unit = {}
        fun qText() { qBtn.text = "Picture quality: up to " + YouTube.maxHeight(act) + "p   (tap to change)" }
        qText()
        qBtn.setOnClickListener {
            val cur = YouTube.maxHeight(act)
            val next = heights[(heights.indexOf(cur) + 1).let { if (it <= 0) 0 else it % heights.size }]
            YouTube.setMaxHeight(act, next)
            qText()
            onQualityChanged()
        }
        val qLp = LinearLayout.LayoutParams(MATCH, WRAP)
        qLp.setMargins(0, dp(10), 0, 0)
        col.addView(qBtn, qLp)

        var dialogRef: AlertDialog? = null
        // offline: save the video (at the quality above) + its subtitles, and the list of saved videos
        val dlBtn = TextView(act)
        dlBtn.gravity = Gravity.CENTER
        dlBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        dlBtn.setTypeface(dlBtn.typeface, android.graphics.Typeface.BOLD)
        dlBtn.setPadding(dp(12), dp(12), dp(12), dp(12))
        dlBtn.setTextColor(Color.parseColor("#FFFFFF"))
        dlBtn.background = shape(accent, null, 14)
        val offBtn = TextView(act)
        offBtn.gravity = Gravity.CENTER
        offBtn.setTextColor(textC)
        offBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        offBtn.setPadding(dp(12), dp(12), dp(12), dp(12))
        offBtn.background = shape(surf2, borderC, 14)
        fun offText() {
            val n = Offline.list(act).size
            offBtn.text = if (n == 0) "Offline videos (none saved)" else "Offline videos ($n saved, " + fmtSize(Offline.totalBytes(act)) + ")"
        }
        offText()
        fun dlText(id: String?) {
            val saved = id != null && Offline.get(act, id) != null
            dlBtn.text = when {
                id == null -> "Download offline (choose quality)"
                saved -> "Saved offline \u2713  (tap to download again)"
                DownloadService.isBusy(id) -> "Downloading... (see the notification)"
                else -> "Download offline (choose quality)"
            }
        }
        dlText(null)
        onQualityChanged = { dlText(YouTube.extractId(input.text.toString())) }
        dlBtn.setOnClickListener {
            val id = YouTube.extractId(input.text.toString())
            if (id == null) {
                Toast.makeText(act, "Paste a YouTube link first", Toast.LENGTH_SHORT).show()
            } else {
                pickDownloadQuality(id, knownTitle(id) ?: "YouTube video") { dlText(id) }
            }
        }
        offBtn.setOnClickListener {
            showOfflineDialog({ e ->
                dialogRef?.dismiss()
                playYoutube(e.id, e.title)
            }) { offText(); dlText(YouTube.extractId(input.text.toString())) }
        }
        val dlLp = LinearLayout.LayoutParams(MATCH, WRAP)
        dlLp.setMargins(0, dp(10), 0, 0)
        col.addView(dlBtn, dlLp)
        val offLp = LinearLayout.LayoutParams(MATCH, WRAP)
        offLp.setMargins(0, dp(10), 0, 0)
        col.addView(offBtn, offLp)
        val autoBox = android.widget.CheckBox(act)
        autoBox.text = "Auto-save watched videos for offline"
        autoBox.setTextColor(textC)
        autoBox.isChecked = YouTube.autoSave(act)
        autoBox.setOnCheckedChangeListener { _, on -> YouTube.setAutoSave(act, on) }
        col.addView(autoBox, LinearLayout.LayoutParams(MATCH, WRAP))

        // tabs: Recent / Favourites
        var tab = if (YouTube.history(act).isNotEmpty() || YouTube.favorites(act).isEmpty()) 0 else 1
        val tabsRow = LinearLayout(act)
        tabsRow.orientation = LinearLayout.HORIZONTAL
        val tabViews = ArrayList<LinearLayout>()
        val listBox = LinearLayout(act)
        listBox.orientation = LinearLayout.VERTICAL
        val tip = TextView(act)
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        tip.setTextColor(subC)
        tip.alpha = 0.8f
        tip.setPadding(0, dp(4), 0, 0)

        var prevId: String? = null
        lateinit var renderList: () -> Unit

        fun styleTabs() {
            for ((i, t) in tabViews.withIndex()) {
                val on = i == tab
                t.background = if (on) shape(accent, null, 20) else shape(surf2, borderC, 20)
                val fg = if (on) Color.parseColor("#FFFFFF") else textC
                (t.findViewWithTag<ImageView>("ic")).setColorFilter(if (i == 1 && !on) pink else fg)
                (t.findViewWithTag<TextView>("tx")).setTextColor(fg)
            }
        }
        fun tabChip(iconRes: Int, label: String, idx: Int): LinearLayout {
            val c = LinearLayout(act)
            c.orientation = LinearLayout.HORIZONTAL
            c.gravity = Gravity.CENTER_VERTICAL
            c.setPadding(dp(12), 0, dp(14), 0)
            val ic = ImageView(act)
            ic.setImageResource(iconRes)
            ic.tag = "ic"
            c.addView(ic, LinearLayout.LayoutParams(dp(16), dp(16)))
            val tv = TextView(act)
            tv.text = label
            tv.tag = "tx"
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            tv.setTypeface(tv.typeface, android.graphics.Typeface.BOLD)
            tv.setPadding(dp(6), 0, 0, 0)
            c.addView(tv)
            c.setOnClickListener { tab = idx; renderList() }
            return c
        }
        tabViews.add(tabChip(R.drawable.ic_history, "Recent", 0))
        tabViews.add(tabChip(R.drawable.ic_heart_filled, "Favourites", 1))
        for (t in tabViews) {
            val lp = LinearLayout.LayoutParams(WRAP, dp(34))
            lp.setMargins(0, 0, dp(8), 0)
            tabsRow.addView(t, lp)
        }
        val tabLp = LinearLayout.LayoutParams(MATCH, WRAP)
        tabLp.setMargins(0, dp(16), 0, dp(6))
        col.addView(tabsRow, tabLp)
        col.addView(listBox, LinearLayout.LayoutParams(MATCH, WRAP))
        col.addView(tip)

        renderList = {
            val hist = YouTube.history(act).take(12)
            val favList = YouTube.favorites(act)
            val show = if (tab == 0) hist else favList
            val favIds = favList.map { it.id }.toSet()
            tabsRow.visibility = if (hist.isEmpty() && favList.isEmpty()) View.GONE else View.VISIBLE
            styleTabs()
            listBox.removeAllViews()
            if (show.isEmpty()) {
                val e = TextView(act)
                e.text = if (tab == 0) "No recent links yet." else "No favourites yet. Tap the heart on any video to add it."
                e.setTextColor(subC)
                e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                e.setPadding(dp(2), dp(10), dp(2), dp(10))
                if (tabsRow.visibility == View.VISIBLE) listBox.addView(e)
            }
            for (h in show) {
                val row = LinearLayout(act)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(dp(4), dp(6), dp(2), dp(6))
                val ta = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                row.background = ta.getDrawable(0)
                ta.recycle()
                row.addView(ytThumb(h.id, 26), LinearLayout.LayoutParams(dp(96), dp(54)))
                val txt = LinearLayout(act)
                txt.orientation = LinearLayout.VERTICAL
                val t1 = TextView(act)
                t1.text = h.title
                t1.setTextColor(textC)
                t1.maxLines = 2
                t1.ellipsize = TextUtils.TruncateAt.END
                t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                txt.addView(t1)
                if (h.uploader.isNotEmpty()) {
                    val t2 = TextView(act)
                    t2.text = h.uploader
                    t2.setTextColor(subC)
                    t2.maxLines = 1
                    t2.ellipsize = TextUtils.TruncateAt.END
                    t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    t2.setPadding(0, dp(2), 0, 0)
                    txt.addView(t2)
                }
                val tl = LinearLayout.LayoutParams(0, WRAP, 1f)
                tl.setMargins(dp(12), 0, dp(4), 0)
                row.addView(txt, tl)
                val heart = ImageView(act)
                heart.setPadding(dp(10), dp(10), dp(10), dp(10))
                heart.contentDescription = "Favourite"
                heartIcon(heart, favIds.contains(h.id))
                heart.setOnClickListener {
                    if (YouTube.isFavorite(act, h.id)) {
                        YouTube.removeFavorite(act, h.id)
                        Toast.makeText(act, "Removed from favourites", Toast.LENGTH_SHORT).show()
                    } else {
                        YouTube.addFavorite(act, h.id, h.title, h.uploader)
                        Toast.makeText(act, "Added to favourites", Toast.LENGTH_SHORT).show()
                    }
                    if (prevId == h.id) heartIcon(prevHeart, YouTube.isFavorite(act, h.id))
                    renderList()
                }
                val dl = ImageView(act)
                dl.setPadding(dp(10), dp(10), dp(10), dp(10))
                val isSaved = Offline.get(act, h.id) != null
                dl.setImageResource(if (isSaved) R.drawable.ic_download_done else R.drawable.ic_download)
                dl.setColorFilter(if (isSaved) accent else Color.argb(170, 255, 255, 255))
                dl.contentDescription = if (isSaved) "Saved offline" else "Download"
                dl.setOnClickListener { pickDownloadQuality(h.id, h.title) {} }
                row.addView(dl, LinearLayout.LayoutParams(dp(44), dp(44)))
                row.addView(heart, LinearLayout.LayoutParams(dp(44), dp(44)))
                row.setOnClickListener {
                    dialogRef?.dismiss()
                    playYoutube(h.id, h.title)
                }
                row.setOnLongClickListener {
                    if (tab == 0) {
                        YouTube.removeHistory(act, h.id)
                        Toast.makeText(act, "Removed from the list", Toast.LENGTH_SHORT).show()
                    } else {
                        YouTube.removeFavorite(act, h.id)
                        Toast.makeText(act, "Removed from favourites", Toast.LENGTH_SHORT).show()
                    }
                    if (prevId == h.id) heartIcon(prevHeart, YouTube.isFavorite(act, h.id))
                    renderList()
                    true
                }
                listBox.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            }
            tip.text = if (show.isEmpty()) "" else "Tap the heart to favourite. Hold a title to remove it."
        }

        fun updatePreview() {
            clearBtn.visibility = if (input.text.isNotEmpty()) View.VISIBLE else View.INVISIBLE
            val id = YouTube.extractId(input.text.toString())
            dlText(id)
            if (id == null) {
                prevId = null
                preview.visibility = View.GONE
                return
            }
            if (id == prevId) return
            prevId = id
            prevThumb.removeAllViews()
            prevThumb.addView(ytThumb(id, 28), FrameLayout.LayoutParams(MATCH, MATCH))
            prevTitle.text = knownTitle(id) ?: "YouTube video"
            heartIcon(prevHeart, YouTube.isFavorite(act, id))
            preview.visibility = View.VISIBLE
        }
        prevHeart.setOnClickListener {
            val id = prevId ?: return@setOnClickListener
            if (YouTube.isFavorite(act, id)) {
                YouTube.removeFavorite(act, id)
                Toast.makeText(act, "Removed from favourites", Toast.LENGTH_SHORT).show()
            } else {
                YouTube.addFavorite(act, id, knownTitle(id) ?: "YouTube video", "")
                Toast.makeText(act, "Added to favourites", Toast.LENGTH_SHORT).show()
            }
            heartIcon(prevHeart, YouTube.isFavorite(act, id))
            renderList()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { updatePreview() }
        })
        updatePreview()
        renderList()

        val scroll = ScrollView(act)
        scroll.addView(col)
        val dlg = AlertDialog.Builder(act)
            .setView(scroll)
            .setPositiveButton("Play", null)
            .setNegativeButton("Cancel", null)
            .create()
        dialogRef = dlg
        dlg.setOnShowListener {
            try { dlg.window?.setBackgroundDrawable(shape(surf, borderC, 22)) } catch (e: Exception) { }
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(accent)
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(accent)
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val id = YouTube.extractId(input.text.toString())
                if (id == null) {
                    Toast.makeText(act, "That is not a YouTube link", Toast.LENGTH_SHORT).show()
                } else {
                    dlg.dismiss()
                    playYoutube(id, knownTitle(id))
                }
            }
        }
        dlg.show()
    }

    /** The videos saved for offline play: tap = play, bin = delete one, "Delete all" clears everything (video + subtitles). */
    private fun showOfflineDialog(onPlay: (Offline.Entry) -> Unit, onChanged: () -> Unit) {
        val act = this
        val textC = ContextCompat.getColor(act, R.color.text)
        val subC = ContextCompat.getColor(act, R.color.sub)
        val surf = ContextCompat.getColor(act, R.color.surface)
        val borderC = ContextCompat.getColor(act, R.color.border)
        val accent = ContextCompat.getColor(act, R.color.accent)
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        val listBox = LinearLayout(act)
        listBox.orientation = LinearLayout.VERTICAL
        listBox.setPadding(dp(14), dp(10), dp(10), dp(6))
        val scroll = ScrollView(act)
        scroll.addView(listBox)
        val dlg = AlertDialog.Builder(act)
            .setTitle("Offline videos")
            .setView(scroll)
            .setNeutralButton("Delete all", null)
            .setNegativeButton("Close", null)
            .create()

        fun render() {
            listBox.removeAllViews()
            val items = Offline.list(act)
            dlg.setTitle(if (items.isEmpty()) "Offline videos" else "Offline videos  \u2022  " + fmtSize(Offline.totalBytes(act)))
            if (items.isEmpty()) {
                val e = TextView(act)
                e.text = "Nothing saved yet. Paste a YouTube link, choose the quality (144p saves the most space) and tap Download offline."
                e.setTextColor(subC)
                e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                e.setPadding(dp(4), dp(10), dp(4), dp(10))
                listBox.addView(e)
                return
            }
            for (en in items) {
                val row = LinearLayout(act)
                row.orientation = LinearLayout.HORIZONTAL
                row.gravity = Gravity.CENTER_VERTICAL
                row.setPadding(dp(2), dp(8), dp(2), dp(8))
                val txt = LinearLayout(act)
                txt.orientation = LinearLayout.VERTICAL
                val t1 = TextView(act)
                t1.text = en.title
                t1.setTextColor(textC)
                t1.maxLines = 2
                t1.ellipsize = TextUtils.TruncateAt.END
                t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                txt.addView(t1)
                val t2 = TextView(act)
                t2.text = (if (en.height > 0) en.height.toString() + "p" else "video") + "  \u2022  " + fmtSize(en.bytes) +
                    "  \u2022  " + (if (en.hasSubs) "with subtitles" else "no subtitles")
                t2.setTextColor(subC)
                t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                t2.setPadding(0, dp(2), 0, 0)
                txt.addView(t2)
                row.addView(txt, LinearLayout.LayoutParams(0, WRAP, 1f))
                val bin = ImageView(act)
                bin.setImageResource(R.drawable.ic_delete)
                bin.setColorFilter(Color.parseColor("#FF3B4E"))
                bin.setPadding(dp(10), dp(10), dp(10), dp(10))
                bin.contentDescription = "Delete this offline video"
                bin.setOnClickListener {
                    AlertDialog.Builder(act)
                        .setTitle("Delete offline video?")
                        .setMessage(en.title + "\n\nThe saved video and its subtitle file are removed from this phone (" + fmtSize(en.bytes) + ").")
                        .setPositiveButton("Delete") { _, _ ->
                            Offline.delete(act, en.id)
                            Toast.makeText(act, "Deleted", Toast.LENGTH_SHORT).show()
                            render()
                            onChanged()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                row.addView(bin, LinearLayout.LayoutParams(dp(44), dp(44)))
                val ta = obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
                row.background = ta.getDrawable(0)
                ta.recycle()
                row.setOnClickListener {
                    dlg.dismiss()
                    onPlay(en)
                }
                listBox.addView(row, LinearLayout.LayoutParams(MATCH, WRAP))
            }
        }
        render()
        dlg.setOnShowListener {
            try {
                val g = GradientDrawable()
                g.setColor(surf)
                g.cornerRadius = dp(22).toFloat()
                g.setStroke(dp(1), borderC)
                dlg.window?.setBackgroundDrawable(g)
            } catch (e: Exception) { }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setTextColor(Color.parseColor("#FF3B4E"))
            dlg.getButton(AlertDialog.BUTTON_NEGATIVE).setTextColor(accent)
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val n = Offline.list(act).size
                if (n == 0) {
                    Toast.makeText(act, "No offline videos to delete", Toast.LENGTH_SHORT).show()
                } else {
                    AlertDialog.Builder(act)
                        .setTitle("Delete all offline videos?")
                        .setMessage("This removes " + n + " saved video" + (if (n == 1) "" else "s") + " and their subtitle files (" + fmtSize(Offline.totalBytes(act)) + "). Your stars and bookmarks stay.")
                        .setPositiveButton("Delete all") { _, _ ->
                            Offline.deleteAll(act)
                            Toast.makeText(act, "All offline videos deleted", Toast.LENGTH_SHORT).show()
                            render()
                            onChanged()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
        }
        dlg.show()
    }

    // ===== YT_DIALOG_END =====

    override fun onResume() {
        super.onResume()
        if (hasPerm() && all.isNotEmpty() && !scanning) scan()   // picks up new videos and refreshes "resume" times
        if (all.isNotEmpty()) rebuild()                           // refreshes the rows and progress bars right away
    }

    override fun onDestroy() {
        super.onDestroy()
        pool.shutdownNow()
    }

    // ------------------------------------------------------------------ scanning

    private fun scan() {
        if (scanning) return
        scanning = true
        if (all.isEmpty()) showEmpty("Looking for videos\u2026", false)
        Thread {
            val found = ArrayList<VideoItem>()
            try {
                val base = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val proj = arrayOf(
                    MediaStore.Video.Media._ID,
                    MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.DURATION,
                    MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
                    MediaStore.Video.Media.DATA
                )
                contentResolver.query(base, proj, null, null, MediaStore.Video.Media.DATE_ADDED + " DESC")?.use { c ->
                    val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                    val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                    val iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
                    val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                    val iDate = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
                    val iBucket = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
                    val iData = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATA)
                    while (c.moveToNext()) {
                        val id = c.getLong(iId)
                        found.add(
                            VideoItem(
                                "v$id",
                                ContentUris.withAppendedId(base, id),
                                c.getString(iName) ?: "video",
                                c.getLong(iDur),
                                c.getLong(iSize),
                                c.getString(iBucket) ?: "Other",
                                c.getLong(iDate),
                                c.getString(iData)
                            )
                        )
                    }
                }
            } catch (e: Exception) {
                // an empty list is shown below
            }
            runOnUiThread {
                scanning = false
                if (!isFinishing) {
                    all = found
                    rebuild()
                }
            }
        }.start()
    }

    // ------------------------------------------------------------------ list

    private fun showEmpty(msg: String, askButton: Boolean) {
        emptyText.text = msg
        emptyBtn.visibility = if (askButton) View.VISIBLE else View.GONE
        emptyBox.visibility = View.VISIBLE
        list.visibility = View.GONE
    }

    private fun sorted(src: List<VideoItem>): List<VideoItem> = when (sortMode) {
        1 -> src.sortedBy { it.name.lowercase() }
        2 -> src.sortedByDescending { it.size }
        3 -> src.sortedByDescending { it.durationMs }
        else -> src.sortedByDescending { it.dateAdded }
    }

    private fun rebuild() {
        val q = query.trim().lowercase()
        favs = Library.favorites(this)
        val src = all.filter { q.isEmpty() || it.name.lowercase().contains(q) }
        val out = ArrayList<LobbyItem>()
        fun grid(videos: List<VideoItem>) { for (v in videos) out.add(LobbyItem.Card(v)) }
        titleView.text = brand()
        if (filterMode == 1) {
            grid(recent(src))
        } else if (filterMode == 2) {
            grid(sorted(src.filter { favs.contains(it.key) }))
        } else if (filterMode == 3) {
            grid(unwatched(src))
        } else if (foldersMode && openFolder == null && q.isEmpty()) {
            val groups = src.groupBy { it.folder }
            for (e in groups.entries.sortedBy { it.key.lowercase() }) out.add(LobbyItem.Folder(e.key, e.value.size))
        } else if (foldersMode && openFolder != null) {
            titleView.text = openFolder
            grid(sorted(src.filter { it.folder == openFolder }))
        } else if (q.isNotEmpty()) {
            grid(sorted(src))
        } else {
            // the Netflix style home: last video big, then the rows, then everything as a grid
            val recents = recent(src)
            recents.firstOrNull()?.let { out.add(LobbyItem.Hero(it)) }
            val fresh = unwatched(src).take(20)
            if (fresh.isNotEmpty()) out.add(LobbyItem.Shelf("New - not watched yet", fresh, false))
            val older = recents.drop(1).take(20)
            if (older.isNotEmpty()) out.add(LobbyItem.Shelf("Recently watched", older, true))
            val often = src.map { it to Library.playCount(this, it.key) }.filter { it.second >= 2 }
                .sortedByDescending { it.second }.take(20).map { it.first }
            if (often.isNotEmpty()) out.add(LobbyItem.Shelf("Watched often", often, false))
            val liked = sorted(src.filter { favs.contains(it.key) })
            if (liked.isNotEmpty()) out.add(LobbyItem.Shelf("My favorites", liked, false))
            if (src.isNotEmpty()) out.add(LobbyItem.Header("All videos"))
            grid(sorted(src))
        }
        adapter.saveShelves(list)
        adapter.items = out
        adapter.plainGrid = filterMode != 1        // the Recent tab keeps the watched bar, like the Recently watched row
        foldersBtn.alpha = if (foldersMode && filterMode == 0) 1f else 0.6f
        styleChips()
        adapter.notifyDataSetChanged()
        if (out.isEmpty()) {
            if (!hasPerm()) showEmpty("File access is needed to list your videos.", true)
            else if (all.isEmpty()) showEmpty("No videos found on this phone.", false)
            else if (q.isNotEmpty()) showEmpty("Nothing matches your search.", false)
            else if (filterMode == 1) showEmpty("Nothing played yet.\nVideos you watch show up here.", false)
            else if (filterMode == 3) showEmpty("No new videos.\nNewly added or synced videos show up here until you watch them.", false)
            else if (filterMode == 2) showEmpty("No favorites yet.\nUse the three dots on a video to add it.", false)
            else showEmpty("Nothing to show.", false)
        } else {
            emptyBox.visibility = View.GONE
            list.visibility = View.VISIBLE
        }
    }

    /** Never watched videos, the latest added first. */
    private fun unwatched(src: List<VideoItem>): List<VideoItem> =
        src.filter { Library.isNew(this, it.key, it.durationMs) }.sortedByDescending { it.dateAdded }

    private fun recent(src: List<VideoItem>): List<VideoItem> =
        src.map { it to Library.lastPlayed(this, it.key) }.filter { it.second > 0L }.sortedByDescending { it.second }.map { it.first }

    /** Plays [item]; next / previous follow [from], or the whole library when it was tapped in a row. */
    private fun playSingle(item: VideoItem, from: List<VideoItem>?) {
        val vids = ArrayList<VideoItem>(from ?: sorted(all))
        Playlist.items = vids
        Playlist.index = vids.indexOfFirst { it.key == item.key }.coerceAtLeast(0)
        startActivity(Intent(this, PlayerActivity::class.java))
    }

    private fun flipFavorite(v: VideoItem) {
        val now = Library.toggleFavorite(this, v.key)
        rebuild()
        Toast.makeText(this, if (now) "Added to favorites" else "Removed from favorites", Toast.LENGTH_SHORT).show()
    }

    private fun showVideoMenu(v: VideoItem, anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 0, 0, "Play")
        m.menu.add(0, 1, 1, if (favs.contains(v.key)) "Remove from favorites" else "Add to favorites")
        if (Library.lastPlayed(this, v.key) > 0L) m.menu.add(0, 2, 2, "Remove from recently watched")
        m.menu.add(0, 3, 3, "Delete video")
        m.setOnMenuItemClickListener {
            when (it.itemId) {
                0 -> playSingle(v, null)
                1 -> flipFavorite(v)
                2 -> { Library.forget(this, v.key); rebuild() }
                3 -> deleteVideo(v)
            }
            true
        }
        m.show()
    }

    private fun toggleSearch() {
        if (searchBox.visibility == View.VISIBLE) {
            searchBox.setText("")
            searchBox.visibility = View.GONE
            query = ""
            rebuild()
        } else {
            searchBox.visibility = View.VISIBLE
            searchBox.requestFocus()
        }
    }

    private fun toggleFolders() {
        foldersMode = !foldersMode
        filterMode = 0
        openFolder = null
        prefs.edit().putBoolean("lib_folders", foldersMode).apply()
        rebuild()
    }

    private fun showSortMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 0, 0, "Newest first")
        m.menu.add(0, 1, 1, "Name")
        m.menu.add(0, 2, 2, "Size")
        m.menu.add(0, 3, 3, "Length")
        m.setOnMenuItemClickListener {
            sortMode = it.itemId
            prefs.edit().putInt("lib_sort", sortMode).apply()
            rebuild()
            true
        }
        m.show()
    }

    private fun showMoreMenu(anchor: View) {
        val m = PopupMenu(this, anchor)
        m.menu.add(0, 0, 0, "Rescan videos")
        m.menu.add(0, 1, 1, "Find .srt files next to videos (all files access)")
        m.setOnMenuItemClickListener {
            if (it.itemId == 0) {
                if (hasPerm()) scan() else askPerm.launch(neededPerms())
            } else {
                askAllFilesAccess(this)
            }
            true
        }
        m.show()
    }

    // ------------------------------------------------------------------ thumbnails

    private fun loadThumb(item: VideoItem, iv: ImageView, width: Int, height: Int) {
        val key = item.key + "@" + width
        iv.tag = key
        val cached = thumbs.get(key)
        if (cached != null) {
            iv.setImageBitmap(cached)
            return
        }
        iv.setImageDrawable(null)
        try {
            pool.execute {
                val bmp: Bitmap? = try {
                    contentResolver.loadThumbnail(item.uri, Size(width, height), null)
                } catch (e: Exception) {
                    null
                }
                if (bmp != null) {
                    thumbs.put(key, bmp)
                    runOnUiThread { if (iv.tag == key) iv.setImageBitmap(bmp) }
                }
            }
        } catch (e: Exception) {
            // pool is shut down while leaving
        }
    }
}
