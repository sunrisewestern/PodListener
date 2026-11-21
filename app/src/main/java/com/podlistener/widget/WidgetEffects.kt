package com.podlistener.widget

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.util.Log
import kotlin.math.roundToInt

/** A filter on the widget background so it sits better on the home screen wallpaper. */
enum class WidgetBackgroundEffect(val label: String) {
    NONE("None"),
    FROSTED("Frosted glass"),
    WALLPAPER("Match wallpaper colors"),
    MONOCHROME("Monochrome"),
}

/** Colors taken from the wallpaper: [dark] for backgrounds, [light] for tinting the cover. */
data class WidgetPalette(val dark: Int, val light: Int)

internal object WidgetEffects {
    private const val TAG = "WidgetEffects"

    /** On Android 12+ these follow the wallpaper (Material You); before that, its primary color. */
    fun wallpaperPalette(context: Context): WidgetPalette? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            WidgetPalette(
                dark = context.getColor(android.R.color.system_accent2_800),
                light = context.getColor(android.R.color.system_accent1_200),
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            WallpaperManager.getInstance(context)
                .getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
                ?.primaryColor
                ?.toArgb()
                ?.let { WidgetPalette(dark = blend(it, Color.BLACK, 0.7f), light = blend(it, Color.WHITE, 0.35f)) }
        } else {
            null
        }
    } catch (e: Exception) {
        Log.w(TAG, "Couldn't read wallpaper colors", e)
        null
    }

    /** The cover, filtered for [effect], ready to be cropped and rounded. */
    fun prepareCover(raw: Bitmap, effect: WidgetBackgroundEffect): Bitmap =
        if (effect == WidgetBackgroundEffect.FROSTED) blur(raw) else raw

    /** A color filter drawn with the cover for [effect], or null for none. */
    fun coverFilter(effect: WidgetBackgroundEffect, palette: WidgetPalette?): ColorFilter? = when (effect) {
        WidgetBackgroundEffect.MONOCHROME -> ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        WidgetBackgroundEffect.WALLPAPER -> palette?.let { duotone(it.light) }
        WidgetBackgroundEffect.FROSTED -> ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0.8f) })
        WidgetBackgroundEffect.NONE -> null
    }

    /** Luminance mapped onto [color]: dark parts go dark, light parts take the wallpaper's hue. */
    private fun duotone(color: Int): ColorFilter {
        fun row(channel: Int): FloatArray {
            val c = channel / 255f
            val gain = c * 0.9f
            return floatArrayOf(0.299f * gain, 0.587f * gain, 0.114f * gain, 0f, channel * 0.12f)
        }
        val r = row(Color.red(color))
        val g = row(Color.green(color))
        val b = row(Color.blue(color))
        return ColorMatrixColorFilter(ColorMatrix(r + g + b + floatArrayOf(0f, 0f, 0f, 1f, 0f)))
    }

    /** A soft blur: shrink, box-blur a few passes, and let the bitmap shader scale it back up smoothly. */
    fun blur(source: Bitmap, width: Int = 40, radius: Int = 2, passes: Int = 3): Bitmap {
        val w = width.coerceAtMost(source.width).coerceAtLeast(1)
        val h = (w.toFloat() * source.height / source.width.coerceAtLeast(1)).roundToInt().coerceAtLeast(1)
        val small = Bitmap.createScaledBitmap(source, w, h, true)
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        val scratch = IntArray(w * h)
        repeat(passes) {
            boxBlur(pixels, scratch, w, h, radius, horizontal = true)
            boxBlur(scratch, pixels, w, h, radius, horizontal = false)
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    private fun boxBlur(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int, horizontal: Boolean) {
        val lines = if (horizontal) h else w
        val length = if (horizontal) w else h
        for (line in 0 until lines) {
            for (i in 0 until length) {
                var a = 0; var r = 0; var g = 0; var b = 0; var n = 0
                for (k in -radius..radius) {
                    val j = (i + k).coerceIn(0, length - 1)
                    val p = if (horizontal) src[line * w + j] else src[j * w + line]
                    a += p ushr 24; r += (p shr 16) and 0xFF; g += (p shr 8) and 0xFF; b += p and 0xFF; n++
                }
                val out = ((a / n) shl 24) or ((r / n) shl 16) or ((g / n) shl 8) or (b / n)
                if (horizontal) dst[line * w + i] = out else dst[i * w + line] = out
            }
        }
    }

    /** A rounded background (or, with [scrim], a top-to-bottom gradient over the cover) in [color]. */
    fun tintedBackground(width: Int, height: Int, radiusPx: Float, color: Int, scrim: Boolean): Bitmap {
        val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val rect = RectF(0f, 0f, width.toFloat(), height.toFloat())
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            if (scrim) {
                shader = LinearGradient(
                    0f, 0f, 0f, height.toFloat(),
                    withAlpha(color, 0x8C), withAlpha(color, 0xE0), Shader.TileMode.CLAMP,
                )
            } else {
                this.color = color
            }
        }
        canvas.drawRoundRect(rect, radiusPx, radiusPx, fill)
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            this.color = 0x26FFFFFF
        }
        rect.inset(1.5f, 1.5f)
        canvas.drawRoundRect(rect, radiusPx, radiusPx, stroke)
        return out
    }

    private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

    private fun blend(from: Int, to: Int, amount: Float): Int {
        fun mix(a: Int, b: Int) = (a + (b - a) * amount).roundToInt().coerceIn(0, 255)
        return Color.rgb(
            mix(Color.red(from), Color.red(to)),
            mix(Color.green(from), Color.green(to)),
            mix(Color.blue(from), Color.blue(to)),
        )
    }
}
