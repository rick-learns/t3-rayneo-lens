package com.ricklearns.neon

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.Log
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Redraws an exchange as a monochrome-green waveguide card and saves it to Pictures/RayNeoHUD.
 * It is a rendering, not a capture of the lens. MediaStore needs no permission for our own images.
 */
object HudShot {
    private const val TAG = "NeonHudShot"
    private const val WIDTH = 1080
    private const val FRAME = 24f
    private const val PAD = 54f
    private const val TEXT_WIDTH = (WIDTH - 2 * PAD).toInt()
    private const val MIN_HEIGHT = 460
    private const val MAX_HEIGHT = 2800

    private val BACKDROP = Color.rgb(5, 11, 7)
    private val GLASS = Color.rgb(7, 18, 10)
    private val BRIGHT = Color.rgb(92, 255, 148)
    private val MID = Color.rgb(64, 210, 114)
    private val DIM = Color.rgb(46, 150, 84)

    /** Blocking; call off the main thread. Returns the Gallery Uri, or null if it couldn't be saved. */
    fun save(context: Context, exchange: Exchange, modelLabel: String?, firmware: String?): Uri? {
        val bitmap = try {
            render(exchange, modelLabel, firmware)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "Reply too long to render", e)
            return null
        }
        return try {
            store(context, bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    fun render(exchange: Exchange, modelLabel: String?, firmware: String?): Bitmap {
        val header = paint(22f, MID, bold = true)
        val footer = paint(19f, DIM, bold = false)
        val prompt = exchange.prompt.trim().takeIf { it.isNotEmpty() }?.let { layout("> $it", paint(25f, DIM, bold = true), 6f) }
        val reply = layout(exchange.readableReply().ifEmpty { "Done." }, paint(33f, BRIGHT, bold = true), 9f)

        // Header 100, footer 76; the body decides the rest so nothing is ever clipped.
        val bodyTop = 104f
        val promptHeight = prompt?.let { it.height + 18f } ?: 0f
        val height = (bodyTop + promptHeight + reply.height + 100f).toInt().coerceIn(MIN_HEIGHT, MAX_HEIGHT)

        val bitmap = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawGlass(canvas, height)

        val time = SimpleDateFormat("h:mm a", Locale.US).format(Date(exchange.timestampMs))
        val timeWidth = header.measureText(time)
        canvas.drawText(time, WIDTH - PAD - timeWidth, 66f, header)
        val title = if (modelLabel.isNullOrBlank()) "RAYNEO iO" else "RAYNEO iO · ${modelLabel.uppercase(Locale.US)}"
        canvas.drawText(
            TextUtils.ellipsize(title, header, TEXT_WIDTH - timeWidth - 24f, TextUtils.TruncateAt.END).toString(),
            PAD, 66f, header,
        )
        rule(canvas, 84f, alpha = 110)

        prompt?.drawAt(canvas, bodyTop)
        reply.drawAt(canvas, bodyTop + promptHeight)

        rule(canvas, height - 68f, alpha = 90)
        canvas.drawText(footerText(firmware), PAD, height - 40f, footer)
        return bitmap
    }

    private fun footerText(firmware: String?): String {
        val version = firmware?.trim().orEmpty()
        val os = when {
            version.isEmpty() -> "Strix OS"
            version.contains("strix", ignoreCase = true) -> version
            else -> "Strix OS $version"
        }
        return "$os  ·  Hands-free  ·  Private tailnet"
    }

    private fun drawGlass(canvas: Canvas, height: Int) {
        canvas.drawColor(BACKDROP)
        val frame = RectF(FRAME, FRAME, WIDTH - FRAME, height - FRAME)
        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 6f
            color = Color.argb(110, 45, 255, 115)
            maskFilter = BlurMaskFilter(14f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawRoundRect(frame, 26f, 26f, halo)
        canvas.drawRoundRect(frame, 26f, 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = GLASS })

        val scan = Paint().apply { color = Color.argb(60, 0, 0, 0) }
        var y = FRAME + 4f
        while (y < height - FRAME - 4f) {
            canvas.drawRect(FRAME + 4f, y, WIDTH - FRAME - 4f, y + 1f, scan)
            y += 4f
        }
        canvas.drawRoundRect(frame, 26f, 26f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 2f
            color = Color.argb(185, 64, 255, 130)
        })
    }

    private fun rule(canvas: Canvas, y: Float, alpha: Int) {
        canvas.drawLine(PAD, y, WIDTH - PAD, y, Paint().apply {
            color = Color.argb(alpha, 52, 200, 105)
            strokeWidth = 1f
        })
    }

    private fun paint(size: Float, tint: Int, bold: Boolean) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
        textSize = size
        color = tint
        // Phosphor bloom: a soft halo in the same green, brighter for brighter text.
        setShadowLayer(size / 4f, 0f, 0f, Color.argb(150, Color.red(tint), Color.green(tint), Color.blue(tint)))
    }

    private fun layout(text: String, paint: TextPaint, spacing: Float): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, TEXT_WIDTH)
            .setLineSpacing(spacing, 1f)
            .setBreakStrategy(Layout.BREAK_STRATEGY_SIMPLE)
            .setIncludePad(false)
            .build()

    private fun StaticLayout.drawAt(canvas: Canvas, top: Float) {
        canvas.save()
        canvas.translate(PAD, top)
        draw(canvas)
        canvas.restore()
    }

    private fun store(context: Context, bitmap: Bitmap): Uri? {
        val resolver = context.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "hud-$stamp.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/RayNeoHUD")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        var uri: Uri? = null
        return try {
            val target = resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
                ?: throw IOException("Gallery refused the image")
            uri = target
            val written = resolver.openOutputStream(target)?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (written != true) throw IOException("Couldn't write the image")
            resolver.update(target, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            target
        } catch (e: Exception) {
            Log.e(TAG, "Saving the HUD shot failed", e)
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            null
        }
    }
}
