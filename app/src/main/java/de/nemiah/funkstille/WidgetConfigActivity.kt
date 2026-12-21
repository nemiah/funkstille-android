package de.nemiah.funkstille

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Widget placement config: pick a background color. The choice is stored
 * per AppWidgetId, so several widgets on the same device can look
 * different. Opened by the launcher via android:configure at placement.
 */
class WidgetConfigActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        setContentView(R.layout.widget_config)
        val grid = findViewById<GridLayout>(R.id.configSwatches)

        // label, drawable res, prefs key — transparent last (new since v2)
        val presets = arrayOf(
            Triple(R.string.widget_color_green, R.drawable.widget_bg, "green"),
            Triple(R.string.widget_color_night, R.drawable.widget_bg_night, "night"),
            Triple(R.string.widget_color_blue, R.drawable.widget_bg_blue, "blue"),
            Triple(R.string.widget_color_coffee, R.drawable.widget_bg_coffee, "coffee"),
            Triple(R.string.widget_color_violet, R.drawable.widget_bg_violet, "violet"),
            Triple(R.string.widget_color_transparent, R.drawable.widget_bg_transparent, "transparent"),
        )

        fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

        fun previewStrip(c1: Int, c2: Int): android.view.View =
            android.view.View(this).apply {
                background = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(c1, c2),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(7),
                ).apply { topMargin = dp(6) }
            }

        for ((labelRes, bgRes, key) in presets) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                // the WHOLE cell picks the color — tapping the label must count
                setOnClickListener {
                    BudgetWidget.setBackgroundKey(this@WidgetConfigActivity, id, key)
                    BudgetWidget.renderNow(this@WidgetConfigActivity, intArrayOf(id))
                    setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
                    finish()
                }
            }
            // frame: bright outline so every swatch is clearly visible against
            // the dark config screen (the widget backgrounds are dark too)
            val frame = LinearLayout(this).apply {
                setPadding(dp(4), dp(4), dp(4), dp(4))
                background = android.graphics.drawable.GradientDrawable().apply {
                    setStroke(dp(1), 0x80FFFFFF.toInt())
                }
            }
            val face = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setBackgroundResource(bgRes)
                layoutParams = LinearLayout.LayoutParams(dp(150), dp(104))
            }
            // the face previews the widget itself: glyph + both budget bars
            face.addView(TextView(this).apply {
                text = getString(R.string.widget_color_swatch) // 📵
                gravity = Gravity.CENTER
                textSize = 20f
                setTextColor(0xFFEAF2EC.toInt())
            })
            face.addView(previewStrip(0xFF4ADE80.toInt(), 0xFF16A34A.toInt()))
            face.addView(previewStrip(0xFF38BDF8.toInt(), 0xFF0EA5E9.toInt()))
            val name = TextView(this).apply {
                text = getString(labelRes)
                gravity = Gravity.CENTER
                textSize = 14f
                setTextColor(0xFFAAB6C2.toInt())
                setPadding(0, 10, 0, 24)
            }
            frame.addView(face)
            cell.addView(frame)
            cell.addView(name)
            grid.addView(cell)
        }
    }
}
