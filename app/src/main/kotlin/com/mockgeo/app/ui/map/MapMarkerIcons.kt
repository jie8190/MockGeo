package com.mockgeo.app.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.LruCache
import androidx.core.graphics.createBitmap

/** Original code-drawn markers with in-memory density-keyed caching to avoid repeated allocations. */
internal object MapMarkerIcons {
    private const val BLUE = 0xff246bfd.toInt()
    private const val TEAL = 0xff14866d.toInt()
    private val cache = LruCache<String, Bitmap>(128)

    fun pin(context: Context, simulation: Boolean): Bitmap {
        val densityDpi = context.resources.displayMetrics.densityDpi
        val key = "pin|$densityDpi|$simulation"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val scale = context.resources.displayMetrics.density
        val bitmap = Bitmap.createBitmap((32 * scale).toInt().coerceAtLeast(1), (42 * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(16f, 15f, 14.5f, paint)
        paint.color = if (simulation) TEAL else BLUE
        val path = Path().apply {
            moveTo(16f, 41f); lineTo(5.5f, 23f)
            cubicTo(-8f, 2f, 36f, -8f, 27f, 23f)
            close()
        }
        canvas.drawPath(path, paint)
        canvas.drawCircle(16f, 14f, 12f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(16f, 14f, 4.5f, paint)
        cache.put(key, bitmap)
        return bitmap
    }

    /**
     * Centered live-location puck (`anchor = 0.5, 0.5`) so switching between stationary and moving
     * never causes an anchor jump. When [moving] is true, draws a North-pointing directional arrow
     * that map controllers rotate smoothly to the active heading.
     */
    fun simulationPuck(context: Context, moving: Boolean): Bitmap {
        val densityDpi = context.resources.displayMetrics.densityDpi
        val key = "sim_puck|$densityDpi|$moving"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val scale = context.resources.displayMetrics.density
        val sizePx = (44 * scale).toInt().coerceAtLeast(1)
        val bitmap = createBitmap(sizePx, sizePx)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        val cx = 22f
        val cy = 22f
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        // Soft translucent halo
        fill.color = 0x3314866d
        canvas.drawCircle(cx, cy, if (moving) 16.5f else 19f, fill)

        if (moving) {
            // North-facing directional chevron above the puck core, outlined in white for tile contrast.
            val arrow = Path().apply {
                moveTo(cx, 2.5f)
                lineTo(cx + 7.5f, 15.5f)
                lineTo(cx, 12.2f)
                lineTo(cx - 7.5f, 15.5f)
                close()
            }
            val outline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 2.6f
                strokeJoin = Paint.Join.ROUND
                color = Color.WHITE
            }
            canvas.drawPath(arrow, outline)
            fill.color = TEAL
            canvas.drawPath(arrow, fill)
        }

        // Subtle outer contrast rim so the white ring stays crisp over light road tiles.
        fill.color = 0x2e000000
        canvas.drawCircle(cx, cy, 10.8f, fill)
        fill.color = Color.WHITE
        canvas.drawCircle(cx, cy, 9.8f, fill)
        fill.color = TEAL
        canvas.drawCircle(cx, cy, 7.0f, fill)
        if (!moving) {
            fill.color = 0xc8ffffff.toInt()
            canvas.drawCircle(cx, cy, 2.3f, fill)
        }
        cache.put(key, bitmap)
        return bitmap
    }

    fun routePoint(context: Context, number: Int, isFirst: Boolean, isLast: Boolean): Bitmap {
        val densityDpi = context.resources.displayMetrics.densityDpi
        val key = "rp|$densityDpi|$number|$isFirst|$isLast"
        cache.get(key)?.let { if (!it.isRecycled) return it }
        val scale = context.resources.displayMetrics.density
        val bitmap = Bitmap.createBitmap((34 * scale).toInt().coerceAtLeast(1), (34 * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.color = Color.WHITE
        canvas.drawCircle(17f, 17f, 16f, paint)
        paint.color = when { isFirst -> 0xff14866d.toInt(); isLast -> 0xffd94b53.toInt(); else -> BLUE }
        canvas.drawCircle(17f, 17f, 13.5f, paint)
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        paint.textSize = if (number < 100) 13f else 10f
        canvas.drawText(number.toString(), 17f, 17f - (paint.ascent() + paint.descent()) / 2, paint)
        cache.put(key, bitmap)
        return bitmap
    }
}
