package com.voltbuddy

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator

class PluggyView(context: Context) : View(context) {
    var expression: String = "idle"
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bob = 0f
    private val animation: ValueAnimator

    init {
        animation = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 2800
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                bob = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 116f
        canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)
        canvas.scale(scale, scale)
        val dy = when (expression) {
            "sleeping" -> 1f + bob * 2f
            "concerned" -> (bob - .5f) * 2f
            else -> -kotlin.math.sin(bob * Math.PI * 2).toFloat() * 3f
        }

        paint.color = 0xFF368F8B.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.strokeCap = Paint.Cap.ROUND
        canvas.drawLine(57f, 18f, 61f, 9f, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xFF7775F3.toInt()
        canvas.drawCircle(69f, 9f, 4f, paint)

        canvas.save()
        canvas.translate(0f, dy)
        val body = Path().apply {
            moveTo(29f, 42f)
            cubicTo(29f, 27f, 41f, 18f, 58f, 18f)
            cubicTo(76f, 18f, 87f, 30f, 87f, 47f)
            lineTo(87f, 72f)
            cubicTo(87f, 91f, 75f, 101f, 58f, 101f)
            cubicTo(41f, 101f, 29f, 90f, 29f, 72f)
            close()
        }
        paint.shader = LinearGradient(
            29f, 18f, 87f, 101f, 0xFFB6F3E5.toInt(), 0xFF79D9CC.toInt(),
            Shader.TileMode.CLAMP,
        )
        canvas.drawPath(body, paint)
        paint.shader = null
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = 0xFF368F8B.toInt()
        canvas.drawLine(31f, 54f, 25f, 54f, paint)
        canvas.drawLine(85f, 54f, 91f, 54f, paint)
        canvas.drawLine(43f, 99f, 38f, 106f, paint)
        canvas.drawLine(72f, 99f, 77f, 106f, paint)

        paint.style = Paint.Style.FILL
        paint.color = 0x7AF399A2
        canvas.drawOval(34f, 66f, 44f, 71f, paint)
        canvas.drawOval(69f, 66f, 79f, 71f, paint)
        paint.color = 0xFF354456.toInt()
        when (expression) {
            "sleeping" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f
                canvas.drawArc(40f, 56f, 50f, 64f, 15f, 150f, false, paint)
                canvas.drawArc(63f, 56f, 73f, 64f, 15f, 150f, false, paint)
                canvas.drawLine(52f, 73f, 62f, 73f, paint)
                paint.style = Paint.Style.FILL
                paint.textSize = 14f
                paint.color = 0xFF7775F3.toInt()
                canvas.drawText("z", 79f, 36f, paint)
                paint.textSize = 10f
                canvas.drawText("z", 89f, 27f, paint)
            }
            "happy" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.5f
                canvas.drawArc(41f, 54f, 49f, 61f, 190f, 160f, false, paint)
                canvas.drawArc(64f, 54f, 72f, 61f, 190f, 160f, false, paint)
                canvas.drawArc(49f, 64f, 66f, 78f, 15f, 150f, false, paint)
            }
            "concerned" -> {
                paint.style = Paint.Style.FILL
                canvas.drawOval(42f, 55f, 48f, 64f, paint)
                canvas.drawOval(65f, 55f, 71f, 64f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.2f
                canvas.drawLine(40f, 51f, 47f, 49f, paint)
                canvas.drawLine(67f, 49f, 74f, 51f, paint)
                canvas.drawArc(51f, 70f, 64f, 78f, 200f, 140f, false, paint)
            }
            "speaking" -> {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(45f, 58f, 3.3f, paint)
                canvas.drawCircle(68f, 58f, 3.3f, paint)
                canvas.drawOval(53f, 66f, 61f, 76f, paint)
            }
            else -> {
                paint.style = Paint.Style.FILL
                canvas.drawCircle(45f, 58f, 3.3f, paint)
                canvas.drawCircle(68f, 58f, 3.3f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 2.3f
                canvas.drawArc(51f, 67f, 63f, 76f, 20f, 140f, false, paint)
            }
        }
        canvas.restore()
        canvas.restore()
    }

    override fun onDetachedFromWindow() {
        animation.cancel()
        super.onDetachedFromWindow()
    }
}
