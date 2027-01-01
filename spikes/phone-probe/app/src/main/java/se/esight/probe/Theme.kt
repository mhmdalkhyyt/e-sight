package se.esight.probe

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.cos
import kotlin.math.sin

/**
 * Night-first look, following Android for Cars visual principles (light on dark at night,
 * contrast >= 4.5:1, touch targets >= 76 dp, short glanceable text) and Material 3 dark
 * surfaces (tonal greys instead of pure black panels). Amber marks people, like a HUD.
 */
object Ui {
    val BG = Color.rgb(0x0B, 0x0E, 0x13)
    val SURFACE = Color.rgb(0x15, 0x1A, 0x21)
    val SURFACE_HI = Color.rgb(0x1E, 0x25, 0x2E)
    val OUTLINE = Color.rgb(0x2C, 0x35, 0x40)
    val TEXT = Color.rgb(0xE8, 0xED, 0xF2)
    val MUTED = Color.rgb(0x9A, 0xA7, 0xB4)
    val PRIMARY = Color.rgb(0x4F, 0xD1, 0xC5)      // teal: actions
    val ON_PRIMARY = Color.rgb(0x00, 0x2B, 0x27)
    val PERSON = Color.rgb(0xFF, 0xB0, 0x20)       // amber: detections
    val OK = Color.rgb(0x3D, 0xDC, 0x84)
    val WARN = Color.rgb(0xFF, 0xB0, 0x20)
    val BAD = Color.rgb(0xFF, 0x5C, 0x5C)
    val SCRIM = Color.argb(0x99, 0, 0, 0)

    fun dp(ctx: Context, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics)
    fun dpi(ctx: Context, v: Int) = dp(ctx, v.toFloat()).toInt()

    fun rounded(color: Int, radiusPx: Float, stroke: Int = 0, strokePx: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = radiusPx
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

    fun ripple(content: GradientDrawable, color: Int = Color.argb(0x40, 0xFF, 0xFF, 0xFF)) =
        RippleDrawable(ColorStateList.valueOf(color), content, null)

    fun text(ctx: Context, s: String = "", sizeSp: Float = 16f, color: Int = TEXT, bold: Boolean = false) = TextView(ctx).apply {
        text = s; setTextColor(color); textSize = sizeSp
        typeface = Typeface.create("sans-serif-medium", if (bold) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = false
    }

    /** A pill-shaped tonal button with a label, at least 76 dp tall when [big]. */
    fun pillButton(ctx: Context, label: String, big: Boolean = false, filled: Boolean = false, onClick: () -> Unit) =
        text(ctx, label, if (big) 18f else 16f, if (filled) ON_PRIMARY else TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            minHeight = dpi(ctx, if (big) 76 else 56)
            setPadding(dpi(ctx, 20), 0, dpi(ctx, 20), 0)
            background = ripple(rounded(if (filled) PRIMARY else SURFACE_HI, dp(ctx, 28f), OUTLINE, if (filled) 0 else dpi(ctx, 1)))
            isClickable = true
            setOnClickListener { onClick() }
        }
}

/** Small vector-style icons drawn in code (no image assets). */
class IconView(ctx: Context, var icon: Kind, var color: Int = Ui.TEXT) : View(ctx) {
    enum class Kind { PLAY, STOP, GEAR, CLOSE, PERSON, FLAG }

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val path = Path()

    override fun onDraw(c: Canvas) {
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        fill.color = color; stroke.color = color
        when (icon) {
            Kind.PLAY -> {
                path.reset()
                path.moveTo(cx - s * 0.18f, cy - s * 0.26f); path.lineTo(cx + s * 0.28f, cy); path.lineTo(cx - s * 0.18f, cy + s * 0.26f); path.close()
                c.drawPath(path, fill)
            }
            Kind.STOP -> {
                val r = s * 0.21f
                c.drawRoundRect(cx - r, cy - r, cx + r, cy + r, s * 0.05f, s * 0.05f, fill)
            }
            Kind.CLOSE -> {
                stroke.strokeWidth = s * 0.09f
                val r = s * 0.2f
                c.drawLine(cx - r, cy - r, cx + r, cy + r, stroke); c.drawLine(cx + r, cy - r, cx - r, cy + r, stroke)
            }
            Kind.GEAR -> {
                path.reset()
                val outer = s * 0.36f; val inner = s * 0.27f; val teeth = 8
                for (i in 0 until teeth * 2) {
                    val a0 = Math.PI * 2 * i / (teeth * 2)
                    val a1 = Math.PI * 2 * (i + 1) / (teeth * 2)
                    val r = if (i % 2 == 0) outer else inner
                    val x0 = cx + r * cos(a0).toFloat(); val y0 = cy + r * sin(a0).toFloat()
                    val x1 = cx + r * cos(a1).toFloat(); val y1 = cy + r * sin(a1).toFloat()
                    if (i == 0) path.moveTo(x0, y0) else path.lineTo(x0, y0)
                    path.lineTo(x1, y1)
                }
                path.close()
                path.addCircle(cx, cy, s * 0.12f, Path.Direction.CCW)
                path.fillType = Path.FillType.EVEN_ODD
                c.drawPath(path, fill)
            }
            Kind.FLAG -> {
                stroke.strokeWidth = s * 0.07f
                val x = cx - s * 0.2f
                c.drawLine(x, cy - s * 0.32f, x, cy + s * 0.34f, stroke)
                path.reset()
                path.moveTo(x, cy - s * 0.3f); path.lineTo(cx + s * 0.28f, cy - s * 0.16f); path.lineTo(x, cy - s * 0.0f); path.close()
                c.drawPath(path, fill)
            }
            Kind.PERSON -> {
                c.drawCircle(cx, cy - s * 0.2f, s * 0.12f, fill)
                c.drawRoundRect(cx - s * 0.2f, cy - s * 0.04f, cx + s * 0.2f, cy + s * 0.34f, s * 0.12f, s * 0.12f, fill)
            }
        }
    }
}

/** Segmented control (Material 3 style): one row of options, one selected. */
class Segmented(ctx: Context, private val labels: List<String>, private val onPick: (Int) -> Unit) : LinearLayout(ctx) {
    private val items = ArrayList<TextView>()
    var selected = 0
        set(v) { field = v; restyle() }

    init {
        orientation = HORIZONTAL
        background = Ui.rounded(Ui.SURFACE_HI, Ui.dp(ctx, 28f), Ui.OUTLINE, Ui.dpi(ctx, 1))
        setPadding(Ui.dpi(ctx, 4), Ui.dpi(ctx, 4), Ui.dpi(ctx, 4), Ui.dpi(ctx, 4))
        labels.forEachIndexed { i, l ->
            val t = Ui.text(ctx, l, 15f, Ui.TEXT, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = Ui.dpi(ctx, 48)
                isClickable = true
                setOnClickListener { selected = i; onPick(i) }
            }
            items += t
            addView(t, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        }
        restyle()
    }

    private fun restyle() {
        items.forEachIndexed { i, t ->
            val on = i == selected
            t.background = if (on) Ui.rounded(Ui.PRIMARY, Ui.dp(context, 24f)) else null
            t.setTextColor(if (on) Ui.ON_PRIMARY else Ui.MUTED)
        }
    }
}

/** A labelled on/off row with a Material-style switch track drawn in code. */
class SwitchRow(ctx: Context, label: String, sub: String?, private val onChange: (Boolean) -> Unit) : LinearLayout(ctx) {
    private val track = View(ctx)
    private val thumb = View(ctx)
    private val trackBox = android.widget.FrameLayout(ctx)
    var checked = false
        set(v) { field = v; restyle() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = Ui.dpi(ctx, 64)
        val texts = LinearLayout(ctx).apply { orientation = VERTICAL }
        texts.addView(Ui.text(ctx, label, 16f, Ui.TEXT))
        if (sub != null) texts.addView(Ui.text(ctx, sub, 13f, Ui.MUTED).apply { setPadding(0, Ui.dpi(ctx, 4), 0, 0) })
        addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        trackBox.addView(track, android.widget.FrameLayout.LayoutParams(Ui.dpi(ctx, 52), Ui.dpi(ctx, 32), Gravity.CENTER))
        trackBox.addView(thumb, android.widget.FrameLayout.LayoutParams(Ui.dpi(ctx, 22), Ui.dpi(ctx, 22), Gravity.CENTER_VERTICAL))
        addView(trackBox, LayoutParams(Ui.dpi(ctx, 60), Ui.dpi(ctx, 48)))
        isClickable = true
        setOnClickListener { checked = !checked; onChange(checked) }
        restyle()
    }

    private fun restyle() {
        val c = context
        track.background = Ui.rounded(if (checked) Ui.PRIMARY else Ui.SURFACE_HI, Ui.dp(c, 16f), Ui.OUTLINE, if (checked) 0 else Ui.dpi(c, 2))
        thumb.background = Ui.rounded(if (checked) Ui.ON_PRIMARY else Ui.MUTED, Ui.dp(c, 11f))
        thumb.animate().translationX(Ui.dp(c, if (checked) 31f else 9f)).setDuration(150).start()
    }
}
