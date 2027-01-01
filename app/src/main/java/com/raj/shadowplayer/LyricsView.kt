package com.raj.shadowplayer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import android.view.animation.PathInterpolator
import kotlin.math.abs

/** One subtitle line of the lyrics view. id = its index in the subtitle file. */
data class LyricLine(val id: Int, val text: String)

/**
 * Song-lyrics style subtitles: the spoken sentence is large and bright, the others small and faded.
 * When a sentence ends, everything slides upward and the sizes and colours blend with the movement.
 * The slide is timed here, frame by frame, so it still runs when the phone's animations are turned off or shortened.
 * Every line is wrapped once at full size and only scaled while drawing, so the words never jump.
 */
class LyricsView(context: Context) : View(context) {
    private val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(7f, 0f, 1.5f, Color.BLACK)
    }
    // the translated subtitle: written directly under the spoken sentence, so it can never fall off the screen
    private val transPaint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BDE7FF")
        typeface = Typeface.DEFAULT_BOLD
        setShadowLayer(7f, 0f, 1.5f, Color.BLACK)
    }
    private var translation = ""
    private var transLayout: StaticLayout? = null
    private var lines: List<LyricLine> = emptyList()
    private var layouts: List<StaticLayout> = emptyList()
    private var builtWidth = -1
    private var target = 0          // position in lines that has the focus
    private var speaking = false    // false in a pause between two sentences
    private var position = 0f       // animated focus position (fractional while gliding)
    private var slideFrom = 0f
    private var slideStart = 0L     // 0 = not sliding
    private val ease = PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private var wantedHeight = 0

    fun setTextMetrics(sizePx: Float, heightPx: Int) {
        if (paint.textSize != sizePx) {
            paint.textSize = sizePx
            builtWidth = -1
        }
        wantedHeight = heightPx
        requestLayout()
        invalidate()
    }

    val isEmpty: Boolean get() = lines.isEmpty()

    /** "" = no translation. */
    fun setTranslation(text: String) {
        if (text == translation) return
        translation = text
        transLayout = null
        invalidate()
    }

    private class Hit(val id: Int, val box: RectF)
    private val hits = ArrayList<Hit>()

    /** id of the sentence drawn at this point of the view, or -1. */
    fun lineAt(x: Float, y: Float): Int {
        val room = paint.textSize * 0.27f      // half the gap between two lines
        val side = paint.textSize * 0.5f
        return hits.firstOrNull {
            x >= it.box.left - side && x <= it.box.right + side && y >= it.box.top - room && y <= it.box.bottom + room
        }?.id ?: -1
    }

    /** current = id of the sentence being spoken, or -1 in a pause (the coming one then slides into place, still dim). */
    fun setLines(newLines: List<LyricLine>, current: Int, lastSpoken: Int) {
        var focus = if (current >= 0) newLines.indexOfFirst { it.id == current }
            else newLines.indexOfFirst { it.id > lastSpoken }
        if (focus < 0) focus = maxOf(0, newLines.size - 1)     // after the last sentence
        val nowSpeaking = current >= 0
        if (newLines == lines && focus == target && nowSpeaking == speaking) return

        // where the new focus line was a moment ago: the glide starts from there
        val oldId = lines.getOrNull(target)?.id
        val oldInNew = newLines.indexOfFirst { it.id == oldId }
        val offset = position - target
        val start = if (oldInNew >= 0 && abs(oldInNew - focus) <= 3) oldInNew + offset else focus.toFloat()

        if (newLines != lines) {
            lines = newLines
            builtWidth = -1
        }
        target = focus
        speaking = nowSpeaking
        position = start
        if (abs(start - focus) > 0.001f && isShown) {
            slideFrom = start
            slideStart = SystemClock.uptimeMillis()
        } else {
            slideStart = 0L
            position = focus.toFloat()
        }
        invalidate()
    }

    /** Moves the focus along the running slide and asks for the next frame. */
    private fun step() {
        if (slideStart == 0L) return
        val t = ((SystemClock.uptimeMillis() - slideStart) / SLIDE_MS).coerceIn(0f, 1f)
        position = slideFrom + (target - slideFrom) * ease.getInterpolation(t)
        if (t < 1f) postInvalidateOnAnimation() else slideStart = 0L
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(wantedHeight, heightMeasureSpec))
    }

    override fun onDetachedFromWindow() {
        slideStart = 0L
        position = target.toFloat()
        super.onDetachedFromWindow()
    }

    private fun build(w: Int) {
        builtWidth = w
        layouts = lines.map {
            StaticLayout.Builder.obtain(it.text, 0, it.text.length, paint, w)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setLineSpacing(0f, 1.05f)
                .build()
        }
        transLayout = null
    }

    private fun translationLayout(w: Int): StaticLayout? {
        if (translation.isEmpty()) return null
        transPaint.textSize = paint.textSize * 0.8f
        val old = transLayout
        if (old != null && old.width == w) return old
        return StaticLayout.Builder.obtain(translation, 0, translation.length, transPaint, w)
            .setAlignment(Layout.Alignment.ALIGN_CENTER)
            .build().also { transLayout = it }
    }

    private fun focusAmount(i: Int): Float = (1f - abs(i - position)).coerceIn(0f, 1f)

    private fun scaleOf(i: Int): Float = SMALL + (1f - SMALL) * focusAmount(i)

    override fun onDraw(canvas: Canvas) {
        val w = width - paddingLeft - paddingRight
        if (w <= 0 || lines.isEmpty()) return
        if (builtWidth != w) build(w)
        step()
        val gap = paint.textSize * 0.55f
        val trans = translationLayout(w)
        val transPad = paint.textSize * 0.2f
        val transRoom = if (trans != null) trans.height + transPad else 0f

        // centre of every line, stacked downward
        val centres = FloatArray(layouts.size)
        var y = 0f
        for (i in layouts.indices) {
            val h = layouts[i].height * scaleOf(i)
            centres[i] = y + h / 2f
            // the spoken line also makes room for its translation, pushing the coming lines down
            y += h + gap + if (i == target) transRoom * focusAmount(i) else 0f
        }
        val p = position.coerceIn(0f, (layouts.size - 1).toFloat())
        val a = p.toInt()
        val b = minOf(a + 1, layouts.size - 1)
        val focusCentre = centres[a] + (centres[b] - centres[a]) * (p - a)
        // leave room above the spoken line for the two sentences before it (blended while gliding)
        fun wanted(f: Int): Float {
            var above = layouts[f].height / 2f + gap / 2f
            for (k in maxOf(0, f - 2) until f) above += layouts[k].height * SMALL + gap
            // a very long pair must never push the spoken line off the bottom
            val half = layouts[f].height / 2f
            val below = half + if (f == target) transRoom else 0f
            return above.coerceAtMost(maxOf(half + gap / 2f, height - below - gap / 2f))
        }
        val anchor = wanted(a) + (wanted(b) - wanted(a)) * (p - a)
        hits.clear()

        for (i in layouts.indices) {
            val l = layouts[i]
            val s = scaleOf(i)
            val cy = anchor + centres[i] - focusCentre
            val half = l.height * s / 2f
            if (cy + half < 0f || cy - half > height) continue
            // a third sentence above would only be cut in half by the top edge
            if (position - i > 2.01f && cy - half < 0f) continue
            val d = abs(i - position)
            val near = when {
                d <= 1f -> 1f - 0.55f * d
                d <= 2f -> 0.45f - 0.2f * (d - 1f)
                else -> maxOf(0.12f, 0.25f - 0.13f * (d - 2f))
            }
            // soft fade at the top and bottom edges
            val room = minOf(cy, height - cy) / (height * 0.16f)
            val twoAbove = i - position <= 0f && position - i <= 2.01f
            val edge = if (focusAmount(i) > 0.5f || twoAbove) 1f else room.coerceIn(0f, 1f)
            val rest = if (!speaking && i == target) 0.7f else 1f
            paint.alpha = (255 * near * edge * rest).toInt().coerceIn(0, 255)
            canvas.save()
            canvas.translate(paddingLeft + w / 2f, cy)
            canvas.scale(s, s)
            canvas.translate(-w / 2f, -l.height / 2f)
            l.draw(canvas)
            canvas.restore()
            var bottom = cy + half
            if (trans != null && i == target && focusAmount(i) > 0f) {
                transPaint.alpha = (255 * focusAmount(i)).toInt()
                canvas.save()
                canvas.translate(paddingLeft.toFloat(), bottom + transPad)
                trans.draw(canvas)
                canvas.restore()
                bottom += transRoom
            }
            if (paint.alpha > 20) {
                var widest = 0f
                for (n in 0 until l.lineCount) widest = maxOf(widest, l.getLineWidth(n))
                val halfW = widest * s / 2f
                val mid = paddingLeft + w / 2f
                hits.add(Hit(lines[i].id, RectF(mid - halfW, cy - half, mid + halfW, bottom)))
            }
        }
    }

    private companion object {
        const val SMALL = 0.74f
        const val SLIDE_MS = 750f
    }
}
