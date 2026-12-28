package com.apdt.remote.protocol

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface

/**
 * Re-implements the exact draw-command opcode table the firmware's web UI client already
 * decodes in embedded_resources/web_interface/index.js (function renderTFT), against the
 * same binary log format tft_logger (src/core/tftLogger/tftLogger.cpp) writes to
 * serialDevice. Over BLE (NUS), draw packets arrive as they happen (not a full dump each
 * poll like the web UI gets), so here each packet is painted directly onto a persistent
 * bitmap as it streams in, instead of replaying a whole log every time.
 *
 * Packet layout: 0xAA, size(u8), fn(u8), then fn-specific fields (big-endian u16 unless
 * noted), as documented in index.js's byteToObject().
 */
object Opcode {
    const val FILLSCREEN = 0
    const val DRAWRECT = 1
    const val FILLRECT = 2
    const val DRAWROUNDRECT = 3
    const val FILLROUNDRECT = 4
    const val DRAWCIRCLE = 5
    const val FILLCIRCLE = 6
    const val DRAWTRIANGLE = 7
    const val FILLTRIANGLE = 8
    const val DRAWELLIPSE = 9
    const val FILLELLIPSE = 10
    const val DRAWLINE = 11
    const val DRAWARC = 12
    const val DRAWWIDELINE = 13
    const val DRAWCENTRESTRING = 14
    const val DRAWRIGHTSTRING = 15
    const val DRAWSTRING = 16
    const val PRINT = 17
    const val DRAWIMAGE = 18
    const val DRAWPIXEL = 19
    const val DRAWFASTVLINE = 20
    const val DRAWFASTHLINE = 21
    const val SCREEN_INFO = 99
}

private const val HEADER = 0xAA

/** MAX_LOG_SIZE in the firmware's tftLogger.h. */
private const val MAX_PACKET = 128

/** The device's own font cell at text size 1 (LW/LH in the firmware). */
private const val CHAR_W = 6f
private const val CHAR_H = 8f

/** The bitmap is this many times larger than the device screen, so small text stays legible. */
private const val SCALE = 3

class ScreenRenderer {
    private var screenW = 320
    private var screenH = 170

    var bitmap: Bitmap = newBitmap()
        private set
    private var canvas: Canvas = newCanvas()

    /** Bumped on every change so Compose can observe it without comparing bitmap contents. */
    var generation: Long = 0
        private set

    private val fill = Paint().apply { isAntiAlias = true; style = Paint.Style.FILL }
    private val rectFill = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }
    private val stroke = Paint().apply { isAntiAlias = true; style = Paint.Style.STROKE }
    private val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private fun newBitmap(): Bitmap =
        Bitmap.createBitmap(screenW * SCALE, screenH * SCALE, Bitmap.Config.ARGB_8888)
            .apply { eraseColor(Color.BLACK) }

    private fun newCanvas() = Canvas(bitmap).apply { scale(SCALE.toFloat(), SCALE.toFloat()) }

    private fun ensureSize(w: Int, h: Int) {
        if (w !in 1..1024 || h !in 1..1024) return
        if (screenW == w && screenH == h) return
        screenW = w
        screenH = h
        bitmap = newBitmap()
        canvas = newCanvas()
    }

    fun clear() {
        canvas.drawColor(Color.BLACK)
        generation++
    }

    private fun color565(v: Int): Int = Color.rgb(
        ((v shr 11) and 0x1F) * 255 / 31,
        ((v shr 5) and 0x3F) * 255 / 63,
        (v and 0x1F) * 255 / 31
    )

    private fun fillRect(x: Int, y: Int, w: Int, h: Int, color: Int) {
        rectFill.color = color565(color)
        canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), rectFill)
    }

    /** Sets up either paint; every shape states its own width, nothing leaks between packets. */
    private fun paint(filled: Boolean, color: Int, width: Float = 1f, cap: Paint.Cap = Paint.Cap.BUTT): Paint {
        val p = if (filled) fill else stroke
        p.color = color565(color)
        p.strokeWidth = width
        p.strokeCap = cap
        return p
    }

    /** Pixel rect -> outline rect running through the centres of the border pixels. */
    private fun shapeRect(x: Int, y: Int, w: Int, h: Int, filled: Boolean): RectF {
        val i = if (filled) 0f else 0.5f
        return RectF(x + i, y + i, x + w - i, y + h - i)
    }

    /** Draws one complete packet (header, size and opcode included). */
    fun handlePacket(packet: ByteArray) {
        if (packet.size < 3) return
        val fn = packet[2].toInt() and 0xFF
        val b = PacketReader(packet, 3)

        when (fn) {
            Opcode.SCREEN_INFO -> ensureSize(b.u16(), b.u16())
            Opcode.FILLSCREEN -> canvas.drawColor(color565(b.u16()))
            Opcode.FILLRECT -> fillRect(b.s16(), b.s16(), b.s16(), b.s16(), b.u16())
            Opcode.DRAWRECT -> {
                val r = shapeRect(b.s16(), b.s16(), b.s16(), b.s16(), false)
                canvas.drawRect(r, paint(false, b.u16()))
            }
            Opcode.DRAWROUNDRECT, Opcode.FILLROUNDRECT -> {
                val filled = fn == Opcode.FILLROUNDRECT
                val rect = shapeRect(b.s16(), b.s16(), b.s16(), b.s16(), filled)
                val r = b.s16().toFloat()
                canvas.drawRoundRect(rect, r, r, paint(filled, b.u16()))
            }
            Opcode.DRAWCIRCLE, Opcode.FILLCIRCLE -> {
                val filled = fn == Opcode.FILLCIRCLE
                val x = b.s16() + 0.5f; val y = b.s16() + 0.5f; val r = b.s16()
                canvas.drawCircle(x, y, if (filled) r + 0.5f else r.toFloat(), paint(filled, b.u16()))
            }
            Opcode.DRAWELLIPSE, Opcode.FILLELLIPSE -> {
                val x = b.s16() + 0.5f; val y = b.s16() + 0.5f
                val rx = b.s16(); val ry = b.s16()
                canvas.drawOval(
                    RectF(x - rx, y - ry, x + rx, y + ry), paint(fn == Opcode.FILLELLIPSE, b.u16())
                )
            }
            Opcode.DRAWTRIANGLE, Opcode.FILLTRIANGLE -> {
                val path = Path().apply {
                    moveTo(b.s16() + 0.5f, b.s16() + 0.5f)
                    lineTo(b.s16() + 0.5f, b.s16() + 0.5f)
                    lineTo(b.s16() + 0.5f, b.s16() + 0.5f)
                    close()
                }
                canvas.drawPath(path, paint(fn == Opcode.FILLTRIANGLE, b.u16()))
            }
            Opcode.DRAWLINE -> {
                val x = b.s16() + 0.5f; val y = b.s16() + 0.5f
                val x1 = b.s16() + 0.5f; val y1 = b.s16() + 0.5f
                canvas.drawLine(x, y, x1, y1, paint(false, b.u16(), 1f, Paint.Cap.SQUARE))
            }
            Opcode.DRAWWIDELINE -> {
                val x = b.s16() + 0.5f; val y = b.s16() + 0.5f
                val x1 = b.s16() + 0.5f; val y1 = b.s16() + 0.5f
                val width = b.u16().coerceAtLeast(1).toFloat()
                canvas.drawLine(x, y, x1, y1, paint(false, b.u16(), width, Paint.Cap.ROUND))
            }
            Opcode.DRAWFASTVLINE -> fillRect(b.s16(), b.s16(), 1, b.s16(), b.u16())
            Opcode.DRAWFASTHLINE -> fillRect(b.s16(), b.s16(), b.s16(), 1, b.u16())
            Opcode.DRAWPIXEL -> fillRect(b.s16(), b.s16(), 1, 1, b.u16())
            Opcode.DRAWARC -> drawArc(b)
            Opcode.DRAWCENTRESTRING, Opcode.DRAWRIGHTSTRING, Opcode.DRAWSTRING, Opcode.PRINT ->
                drawText(fn, b)
            // DRAWIMAGE names a file on the device; the app can't fetch files over BLE yet.
            else -> return
        }
        generation++
    }

    /** Same rules as the device's drawArc(): 0 deg is 6 o'clock, clockwise, clamped to 360. */
    private fun drawArc(b: PacketReader) {
        val x = b.s16() + 0.5f; val y = b.s16() + 0.5f
        val r1 = b.s16(); val r2 = b.s16()
        val start = b.u16().coerceAtMost(360)
        val end = b.u16().coerceAtMost(360)
        val color = b.u16()
        if (start == end) return
        val outer = maxOf(r1, r2); val inner = minOf(r1, r2)
        if (outer <= 0 || inner < 0) return
        val sweep = if (end > start) end - start else end + 360 - start
        if (sweep == 0) return
        val radius = (outer + inner) / 2f
        canvas.drawArc(
            RectF(x - radius, y - radius, x + radius, y + radius),
            start + 90f, sweep.toFloat(), false, paint(false, color, (outer - inner + 1).toFloat())
        )
    }

    /** Every character gets the device's own cell, so text lands exactly where it is there. */
    private fun drawText(fn: Int, b: PacketReader) {
        val startX = b.s16(); val startY = b.s16()
        val size = b.u16().coerceIn(1, 16)
        val fg = b.u16(); val bg = b.u16()
        val text = b.remainingAsString().replace("\r", "")
        val cellW = CHAR_W * size
        val cellH = CHAR_H * size

        var x = startX.toFloat()
        var y = startY.toFloat()
        if (fn == Opcode.DRAWRIGHTSTRING) x -= text.length * cellW
        // Whole pixels, like the integer division on the device.
        if (fn == Opcode.DRAWCENTRESTRING) x -= (text.length * cellW).toInt() / 2

        textPaint.textSize = cellH
        textPaint.color = color565(fg)
        rectFill.color = color565(bg)
        for (c in text) {
            if (c == '\n') {
                x = 0f
                y += cellH
                continue
            }
            if (fn == Opcode.PRINT && x + cellW > screenW) { // print() wraps
                x = 0f
                y += cellH
            }
            if (bg != fg) canvas.drawRect(x, y, x + cellW, y + cellH, rectFill)
            if (c != ' ') canvas.drawText(c.toString(), x + cellW / 2, y + cellH * 0.82f, textPaint)
            x += cellW
        }
    }
}

private class PacketReader(private val data: ByteArray, private var pos: Int) {
    fun u16(): Int {
        if (pos + 1 >= data.size) {
            pos = data.size
            return 0
        }
        val v = ((data[pos].toInt() and 0xFF) shl 8) or (data[pos + 1].toInt() and 0xFF)
        pos += 2
        return v
    }

    /** Coordinates can be negative (partly off-screen shapes); the wire carries them as u16. */
    fun s16(): Int = u16().toShort().toInt()

    fun remainingAsString(): String {
        val s = String(data, pos, data.size - pos, Charsets.UTF_8)
        pos = data.size
        return s
    }
}

/**
 * Reassembles the raw NUS notification byte stream into individual draw packets.
 * The same TX characteristic also carries plain-ASCII serial-console text (command
 * echoes, the "# " prompt, etc.) interleaved with binary packets, so anything found
 * before the next 0xAA header is treated as console text and dropped here. A header whose
 * size or opcode makes no sense is skipped too, so a lost chunk costs at most a few packets.
 */
class PacketReassembler(private val onPacket: (ByteArray) -> Unit) {
    private var buffer = ByteArray(0)

    /** Plain-text bytes interleaved with the draw packets (CLI echoes, command replies). */
    var onConsole: (ByteArray) -> Unit = {}

    fun reset() {
        buffer = ByteArray(0)
    }

    private fun isOpcode(fn: Int) = fn <= Opcode.DRAWFASTHLINE || fn == Opcode.SCREEN_INFO

    fun feed(chunk: ByteArray) {
        buffer += chunk
        while (true) {
            val headerIdx = buffer.indexOfFirst { (it.toInt() and 0xFF) == HEADER }
            if (headerIdx < 0) {
                // No packet start anywhere: it is all console text.
                if (buffer.isNotEmpty()) onConsole(buffer)
                buffer = ByteArray(0)
                return
            }
            if (headerIdx > 0) {
                onConsole(buffer.copyOfRange(0, headerIdx)) // text before the packet
                buffer = buffer.copyOfRange(headerIdx, buffer.size)
            }
            if (buffer.size < 3) return // need the size and opcode bytes
            val size = buffer[1].toInt() and 0xFF
            if (size !in 5..MAX_PACKET || !isOpcode(buffer[2].toInt() and 0xFF)) {
                // Not a real packet after all; treat this byte as text and resync.
                onConsole(buffer.copyOfRange(0, 1))
                buffer = buffer.copyOfRange(1, buffer.size)
                continue
            }
            if (buffer.size < size) return // wait for the rest of the packet
            val packet = buffer.copyOfRange(0, size)
            buffer = buffer.copyOfRange(size, buffer.size)
            onPacket(packet)
        }
    }
}
