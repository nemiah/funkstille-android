package de.nemiah.funkstille

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.TextView

/**
 * Horizontal budget bar: rounded translucent track with a left-to-right
 * gradient fill proportional to the remaining time. `fraction` animates
 * smoothly so re-renders (sync, budget burn) feel alive rather than jittery.
 */
class BudgetBar(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {

    private var fractionTarget = 1f
    private var fractionShown = 1f

    private var gradientStart = Color.parseColor("#4ADE80")
    private var gradientEnd = Color.parseColor("#16A34A")

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26FFFFFF }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setGradient(startColor: Int, endColor: Int) {
        gradientStart = startColor
        gradientEnd = endColor
        rebuildShader()
        invalidate()
    }

    /** Set the displayed fraction (0..1) with a soft animation. */
    fun setFraction(f: Float) {
        val target = f.coerceIn(0f, 1f)
        if (target == fractionTarget) return
        fractionTarget = target
        ValueAnimator.ofFloat(fractionShown, target).apply {
            duration = 450
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                fractionShown = anim.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** Set without animation (initial fill). */
    fun applyFraction(f: Float) {
        fractionTarget = f.coerceIn(0f, 1f)
        fractionShown = fractionTarget
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildShader()
    }

    private fun rebuildShader() {
        if (width <= 0) return
        fillPaint.shader = LinearGradient(
            0f,
            0f,
            width.toFloat(),
            0f,
            gradientStart,
            gradientEnd,
            Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f

        // track
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)

        // fill (left -> right)
        val fillW = (fractionShown * w).coerceIn(0f, w)
        if (fillW > 0f) {
            val fr = r.coerceAtMost(fillW / 2f) // avoid overhang on tiny fills
            rect.set(0f, 0f, fillW, h)
            canvas.drawRoundRect(rect, fr, fr, fillPaint)
        }
    }
}

/** Fills every BudgetBar/minutes label under [root] from the engine state.
 *  Bars FILL as time is used (empty = fresh budget, full = used up);
 *  the labels keep showing the minutes LEFT. Used by MainActivity (status
 *  card) and both block-wall variants. */
object BudgetUi {

    private const val GREEN_START = 0xFF4ADE80.toInt()
    private const val GREEN_END = 0xFF16A34A.toInt()
    private const val BLUE_START = 0xFF38BDF8.toInt()
    private const val BLUE_END = 0xFF0EA5E9.toInt()

    fun fill(context: Context, root: View) {
        Engine.loadCounters()
        val musicUnlimited = Engine.musicRemainingMin() == Int.MAX_VALUE
        val screenLeft = Engine.screenRemainingMin().coerceAtLeast(0)
        val musicLeft = if (musicUnlimited) 0 else Engine.musicRemainingMin().coerceAtLeast(0)

        // usage meter: fraction = consumed today / (consumed + still available).
        // Grants enlarge the total, so a fresh +30 grant visibly relaxes the bar.
        fun fracUsed(usedMs: Long, left: Int): Float {
            val total = usedMs + left * 60_000L
            return if (total <= 0) 0f else (usedMs.toFloat() / total).coerceIn(0f, 1f)
        }

        root.findViewById<BudgetBar>(R.id.barScreen)?.apply {
            setGradient(GREEN_START, GREEN_END)
            applyFraction(fracUsed(Store.screenUsedMs, screenLeft))
        }
        root.findViewById<BudgetBar>(R.id.barMusic)?.apply {
            setGradient(BLUE_START, BLUE_END)
            applyFraction(if (musicUnlimited) 0f else fracUsed(Store.musicUsedMs, musicLeft))
        }
        fun grantShort(granted: Int): String =
            if (granted > 0) context.getString(R.string.grant_short_fmt, granted) else ""

        root.findViewById<TextView>(R.id.barScreenMinutes)?.text =
            context.getString(R.string.minutes_left_fmt, screenLeft) + grantShort(Store.screenGrantedMin)
        root.findViewById<TextView>(R.id.barMusicMinutes)?.text =
            if (musicUnlimited) {
                "∞"
            } else {
                context.getString(R.string.minutes_left_fmt, musicLeft) + grantShort(Store.musicGrantedMin)
            }
    }
}
