package com.voltbuddy

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.sin

class PluggyView(context: Context) : View(context) {
    var expression: String = "idle"
        set(value) {
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var bob = 0f
    private val animation: ValueAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2800
        repeatCount = ValueAnimator.INFINITE
        interpolator = LinearInterpolator()
        addUpdateListener {
            bob = it.animatedValue as Float
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val size = minOf(width, height).toFloat()
        if (size <= 0f) return
        val scale = size / 160f
        canvas.save()
        canvas.translate((width - size) / 2f, (height - size) / 2f)
        canvas.scale(scale, scale)
        val dy = when (expression) {
            "sleeping" -> 1f + bob * 2f
            "concerned" -> (bob - .5f) * 2f
            "speaking" -> -sin(bob * Math.PI * 2).toFloat() * 1.5f
            else -> -sin(bob * Math.PI * 2).toFloat() * 3f
        }

        paint.style = Paint.Style.FILL
        paint.color = 0x55A5D4C5
        canvas.drawOval(RectF(29f, 158f, 131f, 172f), paint)
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = 5f
        paint.color = 0xFF4DA98F.toInt()
        canvas.drawLine(80f, 25f, 86f, 12f, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xFFFF8375.toInt()
        canvas.drawOval(RectF(83f, 2f, 99f, 20f), paint)
        paint.color = 0xFFFFF5F1.toInt()
        canvas.drawCircle(88f, 8f, 3f, paint)

        canvas.save()
        canvas.translate(0f, dy)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 5f
        paint.color = 0xFF4DA98F.toInt()
        canvas.drawLine(31f, 82f, 18f, 91f, paint)
        canvas.drawLine(129f, 82f, 142f, 91f, paint)
        canvas.drawLine(37f, 137f, 32f, 160f, paint)
        canvas.drawLine(123f, 137f, 128f, 160f, paint)

        paint.style = Paint.Style.FILL
        paint.shader = LinearGradient(
            30f, 28f, 130f, 148f, 0xFFB9F0DC.toInt(), 0xFF63C9AD.toInt(), Shader.TileMode.CLAMP,
        )
        canvas.drawRoundRect(RectF(30f, 28f, 130f, 148f), 47f, 47f, paint)
        paint.shader = null
        paint.color = 0xFFFF887D.toInt()
        canvas.drawOval(RectF(17f, 63f, 35f, 93f), paint)
        canvas.drawOval(RectF(125f, 63f, 143f, 93f), paint)
        paint.color = 0xBFFFFFFF.toInt()
        canvas.save()
        canvas.rotate(-32f, 45f, 53f)
        canvas.drawOval(RectF(32f, 49f, 58f, 63f), paint)
        canvas.restore()

        paint.color = 0xFF18343B.toInt()
        canvas.drawRoundRect(RectF(42f, 52f, 118f, 113f), 29f, 29f, paint)
        drawFace(canvas)

        paint.color = 0xE6FF766D.toInt()
        canvas.drawOval(RectF(40f, 102f, 56f, 110f), paint)
        canvas.drawOval(RectF(104f, 102f, 120f, 110f), paint)
        paint.color = 0xFFFFF9F4.toInt()
        paint.style = Paint.Style.FILL
        canvas.drawCircle(80f, 131f, 14f, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3f
        paint.color = 0xFFFF8A7C.toInt()
        canvas.drawCircle(80f, 131f, 14f, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xFFFF766D.toInt()
        val heart = Path().apply {
            moveTo(80f, 138f)
            cubicTo(73f, 133f, 71f, 130f, 71f, 126f)
            cubicTo(71f, 121f, 77f, 120f, 80f, 124f)
            cubicTo(83f, 120f, 89f, 121f, 89f, 126f)
            cubicTo(89f, 130f, 87f, 133f, 80f, 138f)
        }
        canvas.drawPath(heart, paint)
        if (expression == "charging") {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 5f
            paint.color = 0xFFFFCA4A.toInt()
            val bolt = Path().apply {
                moveTo(21f, 86f)
                lineTo(29f, 76f)
                lineTo(34f, 84f)
                lineTo(41f, 74f)
            }
            canvas.drawPath(bolt, paint)
        }
        canvas.restore()
        canvas.restore()
    }

    private fun drawFace(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        when (expression) {
            "sleeping" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.color = 0xFFE6FFF6.toInt()
                canvas.drawArc(RectF(50f, 68f, 68f, 83f), 10f, 160f, false, paint)
                canvas.drawArc(RectF(92f, 68f, 110f, 83f), 10f, 160f, false, paint)
                canvas.drawLine(73f, 98f, 87f, 98f, paint)
                if (expression == "sleeping") {
                    paint.style = Paint.Style.FILL
                    paint.textSize = 16f
                    canvas.drawText("z", 123f, 38f, paint)
                    paint.textSize = 11f
                    canvas.drawText("z", 135f, 25f, paint)
                }
            }
            "disconnected" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.color = 0xFFE6FFF6.toInt()
                canvas.drawArc(RectF(50f, 68f, 68f, 83f), 10f, 160f, false, paint)
                canvas.drawArc(RectF(92f, 68f, 110f, 83f), 10f, 160f, false, paint)
                canvas.drawLine(73f, 98f, 87f, 98f, paint)
            }
            "happy" -> {
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                paint.color = 0xFFE6FFF6.toInt()
                canvas.drawArc(RectF(51f, 64f, 67f, 78f), 190f, 160f, false, paint)
                canvas.drawArc(RectF(93f, 64f, 109f, 78f), 190f, 160f, false, paint)
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFF766D.toInt()
                canvas.drawOval(RectF(70f, 89f, 90f, 105f), paint)
            }
            "concerned" -> {
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawOval(RectF(50f, 62f, 67f, 84f), paint)
                canvas.drawOval(RectF(93f, 62f, 110f, 84f), paint)
                paint.color = 0xFF5BDBC0.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                canvas.drawCircle(59f, 76f, 5f, paint)
                canvas.drawCircle(101f, 76f, 5f, paint)
                paint.color = 0xFFE6FFF6.toInt()
                canvas.drawLine(50f, 55f, 66f, 51f, paint)
                canvas.drawLine(94f, 51f, 110f, 55f, paint)
                canvas.drawArc(RectF(73f, 94f, 87f, 104f), 200f, 140f, false, paint)
            }
            "speaking" -> {
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawOval(RectF(50f, 60f, 68f, 86f), paint)
                canvas.drawOval(RectF(92f, 60f, 110f, 86f), paint)
                paint.color = 0xFF5BDBC0.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                canvas.drawCircle(61f, 75f, 6f, paint)
                canvas.drawCircle(99f, 75f, 6f, paint)
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFF766D.toInt()
                canvas.drawOval(RectF(72f, 91f, 88f, 106f), paint)
            }
            else -> {
                paint.style = Paint.Style.FILL
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawOval(RectF(50f, 60f, 68f, 86f), paint)
                canvas.drawOval(RectF(92f, 60f, 110f, 86f), paint)
                paint.color = 0xFF5BDBC0.toInt()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 3f
                canvas.drawCircle(61f, 75f, 6f, paint)
                canvas.drawCircle(99f, 75f, 6f, paint)
                paint.color = 0xFFE6FFF6.toInt()
                canvas.drawArc(RectF(73f, 92f, 87f, 105f), 20f, 140f, false, paint)
            }
        }
    }

    override fun onDetachedFromWindow() {
        animation.cancel()
        super.onDetachedFromWindow()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!animation.isStarted) animation.start()
    }
}
