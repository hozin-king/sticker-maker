package com.hozinking.stickermaker

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.min
import kotlin.random.Random

/**
 * Latar animasi cuaca, meniru video referensi: langit malam biru gelap,
 * awan kelabu yang jalan pelan, hujan deras jatuh miring, dan kilat
 * sesekali (mode badai petir). Satu ValueAnimator 60fps menggerakkan
 * semuanya dari waktu berjalan — tanpa alokasi per frame.
 *
 * View reusable — versi yang sama dipakai di aplikasi cuaca
 * com.hozinking.weatheranim (~/workspace/weather-anim/).
 * Di sini dipakai mode RAIN + intensity rendah + scrim terang supaya
 * daftar pack/stiker tetap terbaca.
 */
class WeatherBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    enum class Mode { THUNDERSTORM, RAIN, CLOUDY, CLEAR }

    var mode: Mode = Mode.THUNDERSTORM
        set(value) {
            field = value
            invalidate()
        }

    /** 0..1 — redupkan hujan/awan supaya konten di depan tetap terbaca. */
    var intensity: Float = 1f
        set(value) {
            field = value.coerceIn(0f, 1f)
        }

    private val skyPaint = Paint()
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rainPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val boltPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val flashPaint = Paint()

    private var elapsed = 0f
    private var animator: ValueAnimator? = null

    private data class Drop(
        val x: Float, // 0..1
        val offset: Float, // 0..1, fase jatuh
        val speed: Float, // layar per detik
        val len: Float, // px (di-scale di onDraw)
        val alpha: Int,
    )

    private data class Cloud(
        val x: Float, // 0..1, posisi awal
        val y: Float, // 0..1
        val scale: Float,
        val speed: Float, // layar per detik
        val alpha: Int,
    )

    private val rng = Random(31)
    private val drops = List(110) {
        Drop(
            x = rng.nextFloat(),
            offset = rng.nextFloat(),
            speed = 0.55f + rng.nextFloat() * 0.5f,
            len = 14f + rng.nextFloat() * 22f,
            alpha = 60 + rng.nextInt(90),
        )
    }
    private val clouds = listOf(
        Cloud(0.05f, 0.10f, 1.25f, 0.006f, 52),
        Cloud(0.55f, 0.16f, 0.95f, 0.009f, 44),
        Cloud(0.30f, 0.30f, 1.45f, 0.004f, 38),
        Cloud(0.75f, 0.05f, 0.80f, 0.011f, 46),
        Cloud(0.15f, 0.44f, 1.10f, 0.007f, 34),
        Cloud(0.60f, 0.38f, 0.85f, 0.008f, 40),
    )

    // Kilat: satu sambaran tiap ~9 detik, nyala ~0,28 detik (2 kedip).
    private val boltPath = Path()
    private var boltX = 0.72f
    private var boltTop = 0.02f
    private var boltBottom = 0.34f

    init {
        rainPaint.color = Color.parseColor("#BFD9F2")
        rainPaint.strokeWidth = 2f
        rainPaint.strokeCap = Paint.Cap.ROUND
        boltPaint.color = Color.parseColor("#FFF6C8")
        boltPaint.style = Paint.Style.STROKE
        boltPaint.strokeWidth = 5f
        boltPaint.strokeJoin = Paint.Join.ROUND
        flashPaint.color = Color.WHITE
        setWillNotDraw(false)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 60_000L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                elapsed = (it.animatedValue as Float) * 60f
                postInvalidateOnAnimation()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        val density = resources.displayMetrics.density

        // Langit: gradasi biru malam (atas gelap, bawah sedikit terang).
        skyPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(
                Color.parseColor("#0A1B33"),
                Color.parseColor("#12294A"),
                Color.parseColor("#1D3A5C"),
            ),
            floatArrayOf(0f, 0.55f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, w, h, skyPaint)

        // Awan: gumpalan lingkaran yang jalan pelan, bungkus di tepi.
        for (cloud in clouds) {
            val cx = (((cloud.x + cloud.speed * elapsed) % 1.3f) - 0.15f) * w
            val cy = cloud.y * h
            val r = 62f * density * cloud.scale
            cloudPaint.color = Color.parseColor("#8FA3BD")
            cloudPaint.alpha = (cloud.alpha * intensity).toInt()
            canvas.drawCircle(cx, cy, r, cloudPaint)
            canvas.drawCircle(cx + r * 0.85f, cy + r * 0.18f, r * 0.75f, cloudPaint)
            canvas.drawCircle(cx - r * 0.85f, cy + r * 0.22f, r * 0.7f, cloudPaint)
            canvas.drawCircle(cx + r * 0.25f, cy - r * 0.35f, r * 0.65f, cloudPaint)
        }

        // Hujan: garis miring jatuh terus, bungkus dari atas.
        if (mode == Mode.THUNDERSTORM || mode == Mode.RAIN) {
            val slant = 0.06f * w // miring mengikuti angin
            for (drop in drops) {
                val fall = (drop.offset + drop.speed * elapsed) % 1f
                val x = drop.x * w + fall * slant
                val y = fall * (h + 60f) - 30f
                val len = drop.len * density
                rainPaint.alpha = (drop.alpha * intensity).toInt()
                canvas.drawLine(x, y, x - slant * 0.18f, y + len, rainPaint)
            }
        }

        // Kilat (hanya badai petir): kedip layar + petir zigzag.
        if (mode == Mode.THUNDERSTORM) {
            val cycle = elapsed % 9f
            val flash = when {
                cycle < 0.10f -> 0.55f
                cycle < 0.18f -> 0.12f
                cycle < 0.28f -> 0.38f
                else -> 0f
            }
            if (flash > 0f) {
                flashPaint.alpha = (flash * 70 * intensity).toInt()
                canvas.drawRect(0f, 0f, w, h, flashPaint)
                buildBolt(w, h)
                boltPaint.alpha = min(255, (flash * 420 * intensity).toInt())
                canvas.drawPath(boltPath, boltPaint)
            }
        }
    }

    private fun buildBolt(w: Float, h: Float) {
        boltPath.reset()
        var x = boltX * w
        var y = boltTop * h
        boltPath.moveTo(x, y)
        val steps = 7
        val segH = (boltBottom - boltTop) * h / steps
        val zig = 26f * resources.displayMetrics.density
        for (i in 1..steps) {
            x += if (i % 2 == 0) zig * 0.7f else -zig
            y += segH
            boltPath.lineTo(x, y)
        }
        // Cabang kecil di tengah.
        boltPath.moveTo(x - zig * 0.4f, y - segH * 2.4f)
        boltPath.lineTo(x - zig * 1.4f, y - segH * 1.2f)
    }
}
