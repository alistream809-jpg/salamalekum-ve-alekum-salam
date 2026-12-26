package com.lenscam.app

import android.content.Context
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.TextView

val ACCENT = Color.parseColor("#FFC83D")
val RECORD = Color.parseColor("#FF3B30")

fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

fun round(color: Int, radius: Float) = GradientDrawable().apply {
    setColor(color); cornerRadius = radius
}

fun Context.label(text: String, size: Float = 13f, color: Int = Color.WHITE) = TextView(this).apply {
    this.text = text
    textSize = size
    setTextColor(color)
    gravity = Gravity.CENTER
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
}

fun View.pressable(action: () -> Unit) {
    isClickable = true
    setOnTouchListener { v, e ->
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> v.animate().scaleX(.9f).scaleY(.9f).setDuration(80).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
        }
        false
    }
    setOnClickListener { action() }
}

class ShutterView(context: Context) : View(context) {
    var video = false
        set(value) { field = value; invalidate() }
    var recording = false
        set(value) {
            field = value
            android.animation.ValueAnimator.ofFloat(morph, if (value) 1f else 0f).apply {
                duration = 220
                addUpdateListener { morph = it.animatedValue as Float; invalidate() }
                start()
            }
        }
    private var morph = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(c: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = r * .09f
        paint.color = Color.WHITE
        c.drawCircle(cx, cy, r - paint.strokeWidth / 2, paint)
        paint.style = Paint.Style.FILL
        paint.color = if (video) RECORD else Color.WHITE
        val inner = r * .80f
        val half = inner - (inner - r * .40f) * morph
        val corner = inner - (inner - r * .10f) * morph
        c.drawRoundRect(cx - half, cy - half, cx + half, cy + half, corner, corner, paint)
    }
}

class GridView(context: Context) : View(context) {
    private val paint = Paint().apply { color = Color.argb(110, 255, 255, 255); strokeWidth = 2f }
    override fun onDraw(c: Canvas) {
        for (i in 1..2) {
            c.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
            c.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
        }
    }
}
