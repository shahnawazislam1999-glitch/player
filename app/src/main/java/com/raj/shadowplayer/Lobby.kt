package com.raj.shadowplayer

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** One line of the Netflix style lobby. */
sealed class LobbyItem {
    class Hero(val video: VideoItem) : LobbyItem()
    class Shelf(val title: String, val videos: List<VideoItem>, val big: Boolean) : LobbyItem()
    class Header(val title: String) : LobbyItem()
    class Card(val video: VideoItem) : LobbyItem()
    class Folder(val name: String, val count: Int) : LobbyItem()
}

/** A box that is always 16:9, optionally never taller than [maxHeightPx]. */
private class WideBox(c: Context, private val maxHeightPx: Int = 0) : FrameLayout(c) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        var h = w * 9 / 16
        if (maxHeightPx > 0) h = h.coerceAtMost(maxHeightPx)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }
}

/** Removes the clutter of downloaded file names (extension, web address, dots) for display only. */
fun prettyTitle(name: String): String {
    val t = name
        .replace(Regex("\\.(mkv|mp4|avi|mov|webm|m4v|3gp|ts|flv|wmv)$", RegexOption.IGNORE_CASE), "")
        .replace(Regex("www\\.[A-Za-z0-9-]+\\.[A-Za-z]{2,}", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("vegamovies\\.[A-Za-z]{2,}", RegexOption.IGNORE_CASE), " ")
        .replace('_', ' ')
        .replace(Regex("(?<!\\d)\\.|\\.(?!\\d)"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    return t.ifEmpty { name }
}

class LobbyAdapter(
    private val host: Host
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    interface Host {
        fun isFavorite(v: VideoItem): Boolean
        fun toggleFavorite(v: VideoItem)
        fun watched(v: VideoItem): Float
        fun positionMs(v: VideoItem): Long
        fun loadThumb(v: VideoItem, iv: ImageView, width: Int, height: Int)
        fun play(v: VideoItem, from: List<VideoItem>?)
        fun openFolder(name: String)
        fun menu(v: VideoItem, anchor: View)
    }

    var items: List<LobbyItem> = emptyList()
    /** Grid cards show a clean thumbnail (no heart, no watched bar). */
    var plainGrid = true
    private val shelfScroll = HashMap<String, android.os.Parcelable?>()

    override fun getItemCount(): Int = items.size

    override fun getItemViewType(position: Int): Int = when (items[position]) {
        is LobbyItem.Hero -> HERO
        is LobbyItem.Shelf -> SHELF
        is LobbyItem.Header -> HEADER
        is LobbyItem.Card -> CARD
        is LobbyItem.Folder -> FOLDER
    }

    /** Grid cards and folders take one column, everything else the whole width. */
    fun spanOf(position: Int, columns: Int): Int {
        val t = getItemViewType(position)
        return if (t == CARD || t == FOLDER) 1 else columns
    }

    private class CardViews(val root: LinearLayout, val thumb: ImageView, val duration: TextView, val track: View, val fill: View,
                            val heart: ImageView, val title: TextView, val meta: TextView, val more: ImageView)

    private class CardHolder(val v: CardViews) : RecyclerView.ViewHolder(v.root)
    private class HeroHolder(val root: View, val thumb: ImageView, val title: TextView, val meta: TextView, val track: View, val fill: View) :
        RecyclerView.ViewHolder(root)
    private class ShelfHolder(val root: View, val title: TextView, val row: RecyclerView, val adapter: ShelfAdapter) : RecyclerView.ViewHolder(root) {
        var key: String = ""
    }
    private class HeaderHolder(val tv: TextView) : RecyclerView.ViewHolder(tv)
    private class FolderHolder(val root: View, val name: TextView, val count: TextView) : RecyclerView.ViewHolder(root)

    private fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun text(c: Context, sp: Float, color: Int, lines: Int, bold: Boolean = false): TextView = TextView(c).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        maxLines = lines
        ellipsize = TextUtils.TruncateAt.END
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply { setColor(color); cornerRadius = radius.toFloat() }

    /** Small press-in, bounce-back feedback. */
    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun springy(v: View) {
        v.setOnTouchListener { b, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) b.animate().scaleX(0.96f).scaleY(0.96f).setDuration(90).start()
            else if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL)
                b.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
            false
        }
    }

    /** Red "how much I watched" bar. */
    private fun progressBar(c: Context, box: FrameLayout, side: Int, bottom: Int): Pair<View, View> {
        val track = FrameLayout(c)
        track.background = rounded(Color.argb(90, 255, 255, 255), c.dp(2))
        val fill = View(c)
        fill.background = rounded(ContextCompat.getColor(c, R.color.accent), c.dp(2))
        track.addView(fill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, c.dp(4), Gravity.BOTTOM)
        lp.setMargins(side, 0, side, bottom)
        box.addView(track, lp)
        return Pair(track, fill)
    }

    private fun setProgress(track: View, fill: View, fraction: Float) {
        track.visibility = if (fraction > 0.005f) View.VISIBLE else View.INVISIBLE
        fill.pivotX = 0f
        fill.scaleX = fraction.coerceIn(0f, 1f)
    }

    private fun makeCard(c: Context): CardViews {
        val root = LinearLayout(c)
        root.orientation = LinearLayout.VERTICAL

        val box = WideBox(c)
        box.background = rounded(ContextCompat.getColor(c, R.color.surface2), c.dp(10))
        box.clipToOutline = true
        val thumb = ImageView(c)
        thumb.scaleType = ImageView.ScaleType.CENTER_CROP
        box.addView(thumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val dur = text(c, 11f, Color.WHITE, 1)
        dur.setPadding(c.dp(5), c.dp(1), c.dp(5), c.dp(1))
        dur.background = rounded(Color.argb(180, 0, 0, 0), c.dp(4))
        val dlp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END)
        dlp.setMargins(0, 0, c.dp(6), c.dp(10))
        box.addView(dur, dlp)
        val bar = progressBar(c, box, c.dp(6), c.dp(4))
        val heart = ImageView(c)
        heart.setPadding(c.dp(7), c.dp(7), c.dp(7), c.dp(7))
        heart.background = android.graphics.drawable.InsetDrawable(
            GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x88000000.toInt()) }, c.dp(3))
        box.addView(heart, FrameLayout.LayoutParams(c.dp(36), c.dp(36), Gravity.TOP or Gravity.END))
        root.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val line = LinearLayout(c)
        line.orientation = LinearLayout.HORIZONTAL
        val col = LinearLayout(c)
        col.orientation = LinearLayout.VERTICAL
        col.setPadding(c.dp(2), c.dp(6), 0, 0)
        val title = text(c, 13f, ContextCompat.getColor(c, R.color.text), 2, true)
        title.minLines = 2
        val meta = text(c, 11.5f, ContextCompat.getColor(c, R.color.sub), 1)
        col.addView(title)
        col.addView(meta)
        line.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val more = ImageView(c)
        more.setImageResource(R.drawable.ic_more_vert)
        more.setColorFilter(ContextCompat.getColor(c, R.color.sub))
        more.setPadding(c.dp(5), c.dp(8), c.dp(5), c.dp(8))
        more.contentDescription = "More options"
        line.addView(more, LinearLayout.LayoutParams(c.dp(30), c.dp(38)))
        root.addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        springy(root)
        return CardViews(root, thumb, dur, bar.first, bar.second, heart, title, meta, more)
    }

    private fun bindHeart(iv: ImageView, on: Boolean) {
        iv.setImageResource(if (on) R.drawable.ic_heart_filled else R.drawable.ic_heart)
        iv.setColorFilter(if (on) Color.parseColor("#FF3B4E") else Color.WHITE)
        iv.contentDescription = if (on) "Remove from favorites" else "Add to favorites"
    }

    private fun bindCard(h: CardViews, v: VideoItem, from: List<VideoItem>?, plain: Boolean) {
        h.title.text = prettyTitle(v.name)
        h.duration.visibility = if (v.durationMs > 0L) View.VISIBLE else View.GONE
        h.duration.text = fmtDuration(v.durationMs)
        val f = host.watched(v)
        setProgress(h.track, h.fill, f)
        val state = when {
            f >= 0.95f -> "Watched"
            f > 0.005f -> (f * 100).toInt().coerceAtLeast(1).toString() + "% watched"
            else -> "New"
        }
        h.meta.text = state + "  \u2022  " + fmtSize(v.size)
        // "plain" rows keep only the duration on the picture; favorite is still in the three-dot menu
        if (plain) h.track.visibility = View.GONE
        h.heart.visibility = if (plain) View.GONE else View.VISIBLE
        bindHeart(h.heart, host.isFavorite(v))
        h.heart.setOnClickListener { host.toggleFavorite(v) }
        h.more.setOnClickListener { host.menu(v, it) }
        h.root.setOnClickListener { host.play(v, from) }
        h.root.setOnLongClickListener { host.menu(v, h.more); true }
        host.loadThumb(v, h.thumb, 720, 405)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val c = parent.context
        fun full(top: Int, bottom: Int, side: Int) = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(c.dp(side), c.dp(top), c.dp(side), c.dp(bottom)) }
        return when (viewType) {
            HERO -> {
                val box = WideBox(c, c.dp(340))
                box.layoutParams = full(2, 6, 6)
                box.background = rounded(ContextCompat.getColor(c, R.color.surface2), c.dp(20))
                box.clipToOutline = true
                val thumb = ImageView(c)
                thumb.scaleType = ImageView.ScaleType.CENTER_CROP
                box.addView(thumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val scrim = View(c)
                scrim.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x11000000, 0x55000000, 0xF2050813.toInt()))
                box.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                val disc = FrameLayout(c)
                disc.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ContextCompat.getColor(c, R.color.accent)) }
                val play = ImageView(c)
                play.setImageResource(R.drawable.ic_play)
                play.setColorFilter(Color.WHITE)
                disc.addView(play, FrameLayout.LayoutParams(c.dp(22), c.dp(22), Gravity.CENTER))
                box.addView(disc, FrameLayout.LayoutParams(c.dp(56), c.dp(56), Gravity.CENTER))
                val col = LinearLayout(c)
                col.orientation = LinearLayout.VERTICAL
                col.setPadding(c.dp(16), 0, c.dp(16), c.dp(22))
                val label = text(c, 11f, ContextCompat.getColor(c, R.color.accent), 1, true)
                label.text = "Continue watching"
                val title = text(c, 18f, Color.WHITE, 1, true)
                val meta = text(c, 12f, Color.argb(200, 255, 255, 255), 1)
                col.addView(label)
                col.addView(title)
                col.addView(meta)
                box.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
                val bar = progressBar(c, box, c.dp(16), c.dp(12))
                springy(box)
                HeroHolder(box, thumb, title, meta, bar.first, bar.second)
            }
            SHELF -> {
                val col = LinearLayout(c)
                col.orientation = LinearLayout.VERTICAL
                col.layoutParams = full(6, 4, 0)
                val title = text(c, 16f, Color.WHITE, 1, true)
                title.setPadding(c.dp(6), c.dp(4), c.dp(6), c.dp(8))
                col.addView(title)
                val row = RecyclerView(c)
                row.layoutManager = LinearLayoutManager(c, LinearLayoutManager.HORIZONTAL, false)
                row.clipToPadding = false
                row.setPadding(c.dp(2), 0, c.dp(2), 0)
                row.isNestedScrollingEnabled = false
                val a = ShelfAdapter()
                row.adapter = a
                col.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                ShelfHolder(col, title, row, a)
            }
            HEADER -> {
                val tv = text(c, 16f, Color.WHITE, 1, true)
                tv.layoutParams = full(10, 2, 0)
                tv.setPadding(c.dp(6), 0, c.dp(6), c.dp(4))
                HeaderHolder(tv)
            }
            CARD -> {
                val v = makeCard(c)
                v.root.layoutParams = full(6, 6, 6)
                CardHolder(v)
            }
            else -> {
                val col = LinearLayout(c)
                col.orientation = LinearLayout.VERTICAL
                col.layoutParams = full(6, 6, 6)
                val box = WideBox(c)
                box.background = rounded(ContextCompat.getColor(c, R.color.surface2), c.dp(10))
                val icon = ImageView(c)
                icon.setImageResource(R.drawable.ic_folder)
                icon.setColorFilter(ContextCompat.getColor(c, R.color.sub))
                box.addView(icon, FrameLayout.LayoutParams(c.dp(42), c.dp(42), Gravity.CENTER))
                col.addView(box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val name = text(c, 13f, Color.WHITE, 1, true)
                name.setPadding(c.dp(2), c.dp(6), 0, 0)
                val count = text(c, 11.5f, ContextCompat.getColor(c, R.color.sub), 1)
                count.setPadding(c.dp(2), 0, 0, 0)
                col.addView(name)
                col.addView(count)
                springy(col)
                FolderHolder(col, name, count)
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is LobbyItem.Hero -> {
                val h = holder as HeroHolder
                val v = item.video
                h.title.text = prettyTitle(v.name)
                val pos = host.positionMs(v)
                h.meta.text = if (v.durationMs > 0L && pos > 5000L)
                    "Resume at " + fmtDuration(pos) + "  \u2022  " + fmtDuration((v.durationMs - pos).coerceAtLeast(0L)) + " left"
                else "Play again  \u2022  " + fmtDuration(v.durationMs)
                setProgress(h.track, h.fill, host.watched(v))
                host.loadThumb(v, h.thumb, 960, 540)
                h.root.setOnClickListener { host.play(v, null) }
                h.root.setOnLongClickListener { host.menu(v, h.root); true }
            }
            is LobbyItem.Shelf -> {
                val h = holder as ShelfHolder
                h.key = item.title
                h.title.text = item.title
                h.adapter.videos = item.videos
                h.adapter.big = item.big
                h.adapter.notifyDataSetChanged()
                shelfScroll[item.title]?.let { h.row.layoutManager?.onRestoreInstanceState(it) } ?: h.row.scrollToPosition(0)
            }
            is LobbyItem.Header -> (holder as HeaderHolder).tv.text = item.title
            is LobbyItem.Card -> {
                // "next video" follows the grid the card was tapped in
                bindCard((holder as CardHolder).v, item.video, items.mapNotNull { (it as? LobbyItem.Card)?.video }, plainGrid)
            }
            is LobbyItem.Folder -> {
                val h = holder as FolderHolder
                h.name.text = item.name
                h.count.text = item.count.toString() + (if (item.count == 1) " video" else " videos")
                h.root.setOnClickListener { host.openFolder(item.name) }
            }
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is ShelfHolder) shelfScroll[holder.key] = holder.row.layoutManager?.onSaveInstanceState()
    }

    /** Remembers where every row was scrolled to, so a refresh does not jump back to the start. */
    fun saveShelves(list: RecyclerView) {
        for (i in 0 until list.childCount) {
            val h = list.getChildViewHolder(list.getChildAt(i))
            if (h is ShelfHolder) shelfScroll[h.key] = h.row.layoutManager?.onSaveInstanceState()
        }
    }

    private inner class ShelfAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        var videos: List<VideoItem> = emptyList()
        var big = false
        override fun getItemCount(): Int = videos.size
        override fun getItemViewType(position: Int): Int = if (big) 1 else 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val c = parent.context
            val v = makeCard(c)
            // recently watched cards are bigger than the others
            v.root.layoutParams = RecyclerView.LayoutParams(c.dp(if (viewType == 1) 240 else 170), ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(c.dp(4), 0, c.dp(4), 0) }
            return CardHolder(v)
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            bindCard((holder as CardHolder).v, videos[position], null, !big)
        }
    }

    companion object {
        private const val HERO = 0
        private const val SHELF = 1
        private const val HEADER = 2
        private const val CARD = 3
        private const val FOLDER = 4
    }
}
