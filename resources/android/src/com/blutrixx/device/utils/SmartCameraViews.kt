package com.blutrixx.device.utils

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.graphics.PathParser
import kotlin.math.min

/**
 * The pieces the camera screen is built from. Everything is drawn in code, in dp, so the plugin ships no Android
 * resources and looks the same on every phone. Always white on black, in light and dark alike: the picture is what
 * matters on a camera screen, and it must not be tinted by the controls around it.
 */
internal object CameraUi {
    const val WHITE = Color.WHITE
    const val SOFT = 0xB3FFFFFF.toInt()
    const val GLASS = 0x73000000
    const val SHEET = 0xF2161618.toInt()
    const val LINE = 0x24FFFFFF
    const val LIT = 0xFFFFD60A.toInt()

    // Lucide icons (ISC licence), on their 24 x 24 grid
    const val ICON_CLOSE = "M18 6 L6 18 M6 6 L18 18"
    const val ICON_CHECK = "M20 6 L9 17 L4 12"
    const val ICON_FLASH = "M13 2 L4 14 L11 14 L11 22 L20 10 L13 10 Z"
    const val ICON_FLASH_OFF = "M10.5 5.3 L13 2 L13 7.8 M15.2 10 L20 10 L17.9 12.8 M15.3 16.3 L11 22 L11 14 L4 14 L7.5 9.3 M3 3 L21 21"

    fun dp(context: Context, value: Float): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun rounded(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
        if (stroke > 0) setStroke(stroke, strokeColor)
    }

    /** A round see-through button with one icon. 48 dp, the smallest size that is easy to hit. */
    fun iconButton(context: Context, icon: String, label: String, onTap: () -> Unit) = ImageButton(context).apply {
        setImageDrawable(StrokeIcon(icon, WHITE, dp(context, 22f)))
        scaleType = ImageView.ScaleType.CENTER
        setPadding(0, 0, 0, 0)
        background = RippleDrawable(
            ColorStateList.valueOf(0x40FFFFFF), rounded(GLASS, dp(context, 24f).toFloat()), rounded(WHITE, dp(context, 24f).toFloat()),
        )
        contentDescription = label
        setOnClickListener { onTap() }
    }

    fun text(context: Context, size: Float, color: Int = WHITE, medium: Boolean = false) = TextView(context).apply {
        setTextColor(color)
        textSize = size
        includeFontPadding = false
        if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** A wide button at the foot of a sheet: white for the main choice, see-through for the other one. */
    fun button(context: Context, label: String, main: Boolean, onTap: () -> Unit) = text(context, 15f, if (main) Color.BLACK else WHITE, medium = true).apply {
        text = label
        gravity = Gravity.CENTER
        minHeight = dp(context, 50f)
        setPadding(dp(context, 16f), dp(context, 8f), dp(context, 16f), dp(context, 8f))
        val radius = dp(context, 14f).toFloat()
        background = RippleDrawable(
            ColorStateList.valueOf(if (main) 0x33000000 else 0x33FFFFFF), rounded(if (main) WHITE else LINE, radius), rounded(WHITE, radius),
        )
        isClickable = true
        isFocusable = true
        setOnClickListener { onTap() }
        accessibilityDelegate = ButtonRole
    }

    /** Says "button" to a screen reader for a view that only looks like one. */
    object ButtonRole : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Button::class.java.name
        }
    }
}

/** One icon drawn as lines with round ends. */
internal class StrokeIcon(data: String, color: Int, private val size: Int) : Drawable() {
    private val path: Path = PathParser.createPathFromPathData(data)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        this.color = color
    }

    override fun getIntrinsicWidth() = size
    override fun getIntrinsicHeight() = size
    override fun draw(canvas: Canvas) {
        val save = canvas.save()
        canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
        canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
        canvas.drawPath(path, paint)
        canvas.restoreToCount(save)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** Holds the picture at the shape the photo will have (3:4, or 4:3 on its side), so what is seen is what is kept. */
internal class PhotoFrame(context: Context) : FrameLayout(context) {
    init {
        val radius = CameraUi.dp(context, 20f).toFloat()
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
        clipToOutline = true
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val h = MeasureSpec.getSize(heightSpec)
        val ratio = if (h >= w) 3f / 4f else 4f / 3f
        val fitW = min(w, (h * ratio).toInt())
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(fitW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec((fitW / ratio).toInt(), MeasureSpec.EXACTLY),
        )
    }
}

/** The shutter: a white disc in a ring. The disc shrinks under the finger; while the photo is kept, an arc runs round the ring. */
internal class ShutterButton(context: Context) : View(context) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; color = Color.WHITE }
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val box = RectF()
    private var discScale = 1f
    private var turn = 0f
    private var press: ValueAnimator? = null
    private var spin: ValueAnimator? = null

    init {
        isClickable = true
        isFocusable = true
        accessibilityDelegate = CameraUi.ButtonRole
    }

    var busy = false
        set(value) {
            if (field == value) return
            field = value
            spin?.cancel()
            spin = if (!value) null else ValueAnimator.ofFloat(0f, 360f).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                interpolator = null
                addUpdateListener { turn = it.animatedValue as Float; invalidate() }
                start()
            }
            shrink(if (value) 0.82f else 1f)
        }

    private fun shrink(to: Float) {
        press?.cancel()
        press = ValueAnimator.ofFloat(discScale, to).apply {
            duration = 140
            interpolator = DecelerateInterpolator()
            addUpdateListener { discScale = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        alpha = if (enabled || busy) 1f else 0.4f
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (isEnabled && !busy) when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> shrink(0.88f)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> shrink(1f)
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        val stroke = width * 0.05f
        val cx = width / 2f
        val cy = height / 2f
        ring.strokeWidth = stroke
        box.set(stroke / 2, stroke / 2, width - stroke / 2, height - stroke / 2)
        ring.alpha = if (busy) 70 else 255
        canvas.drawOval(box, ring)
        if (busy) {
            ring.alpha = 255
            canvas.drawArc(box, turn - 90f, 90f, false, ring)
        }
        canvas.drawCircle(cx, cy, (width / 2f - stroke * 2.1f) * discScale, disc)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        press?.cancel()
        spin?.cancel()
    }
}

/** Dims all but a rounded window to hold the code in, with four corners and a line that moves slowly up and down. */
internal class ScanWindow(context: Context) : View(context) {
    private val unit = CameraUi.dp(context, 1f).toFloat()
    private val shade = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x8C000000.toInt() }
    private val corner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4 * unit; strokeCap = Paint.Cap.ROUND; color = Color.WHITE
    }
    private val beam = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2 * unit; strokeCap = Paint.Cap.ROUND; color = Color.WHITE }
    private val hole = RectF()
    private val outside = Path()
    private val corners = Path()
    private var at = 0.5f
    private var sweep: ValueAnimator? = null

    /** Where the window is, so the hint can sit under it. */
    var onPlaced: ((RectF) -> Unit)? = null
    /** Room kept free at the foot for a sheet. */
    var bottomRoom = 0
        set(value) { field = value; place() }

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }

    /** A code was read: the corners turn green and the line stops. */
    var found = false
        set(value) {
            field = value
            corner.color = if (value) 0xFF34C759.toInt() else Color.WHITE
            if (value) stop() else start()
            invalidate()
        }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) = place()

    private fun place() {
        if (width == 0 || height == 0) return
        val free = height - bottomRoom
        val side = min(min(width * 0.72f, free * 0.5f), 320 * unit)
        val left = (width - side) / 2
        val top = (free - side) * 0.46f
        val r = 28 * unit
        hole.set(left, top, left + side, top + side)
        outside.reset()
        outside.fillType = Path.FillType.EVEN_ODD
        outside.addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
        outside.addRoundRect(hole, r, r, Path.Direction.CW)
        val arm = r + 14 * unit
        corners.reset()
        for ((x, y, sx, sy) in listOf(
            listOf(hole.left, hole.top, 1f, 1f), listOf(hole.right, hole.top, -1f, 1f),
            listOf(hole.right, hole.bottom, -1f, -1f), listOf(hole.left, hole.bottom, 1f, -1f),
        )) {
            corners.moveTo(x, y + sy * arm)
            corners.lineTo(x, y + sy * r)
            corners.cubicTo(x, y + sy * r * 0.45f, x + sx * r * 0.45f, y, x + sx * r, y)
            corners.lineTo(x + sx * arm, y)
        }
        onPlaced?.invoke(hole)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawPath(outside, shade)
        canvas.drawPath(corners, corner)
        if (sweep != null) {
            val y = hole.top + hole.height() * at
            // faint at both ends, so it turns round without a jolt
            beam.alpha = (190 * min(1f, min(at - 0.08f, 0.92f - at) * 6f)).toInt().coerceIn(0, 190)
            canvas.drawLine(hole.left + 24 * unit, y, hole.right - 24 * unit, y, beam)
        }
    }

    private fun start() {
        // A phone with animations switched off shows the window without the line
        val still = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !ValueAnimator.areAnimatorsEnabled()
        if (sweep != null || still || !isAttachedToWindow || found) return
        sweep = ValueAnimator.ofFloat(0.08f, 0.92f).apply {
            duration = 2200
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { at = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun stop() { sweep?.cancel(); sweep = null }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); start() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); stop() }
}

/** The ring that shows where the camera is focusing. */
internal class FocusRing(context: Context) : View(context) {
    init {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setStroke(CameraUi.dp(context, 1.5f), Color.WHITE)
        }
        alpha = 0f
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        val size = CameraUi.dp(context, 68f)
        layoutParams = FrameLayout.LayoutParams(size, size)
    }

    fun showAt(x: Float, y: Float) {
        animate().cancel()
        translationX = x - layoutParams.width / 2f
        translationY = y - layoutParams.height / 2f
        scaleX = 1.35f; scaleY = 1.35f; alpha = 1f
        animate().scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
            animate().alpha(0f).setStartDelay(700).setDuration(250).withEndAction { animate().startDelay = 0 }.start()
        }.start()
    }
}

/** A list that grows with what is in it, up to a height, then scrolls. */
internal class ShortScroll(context: Context, private val most: Int) : android.widget.ScrollView(context) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) =
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(most, MeasureSpec.AT_MOST))
}

internal const val FILL = ViewGroup.LayoutParams.MATCH_PARENT
internal const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
