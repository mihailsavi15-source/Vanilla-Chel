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

class ScreenRenderer {
    var bitmap: Bitmap = Bitmap.createBitmap(240, 135, Bitmap.Config.ARGB_8888)
        private set
    private var canvas: Canvas = Canvas(bitmap)

    /** Bumped on every change so Compose can observe it without comparing bitmap contents. */
    var generation: Long = 0
        private set

    private val paint = Paint().apply { isAntiAlias = false }
    private val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.MONOSPACE
    }

    private fun ensureSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        if (bitmap.width == w && bitmap.height == h) return
        bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        canvas = Canvas(bitmap)
    }

    private fun color565(v: Int): Int {
        val r = ((v shr 11) and 0x1F) * 255 / 31
        val g = ((v shr 5) and 0x3F) * 255 / 63
        val b = (v and 0x1F) * 255 / 31
        return Color.rgb(r, g, b)
    }

    /** Consumes one already-extracted packet (header+size+fn+payload, header stripped by caller not required). */
    fun handlePacket(packet: ByteArray) {
        if (packet.size < 3) return
        val fn = packet[2].toInt() and 0xFF
        val body = PacketReader(packet, 3)

        when (fn) {
            Opcode.SCREEN_INFO -> {
                val w = body.u16()
                val h = body.u16()
                body.u8() // rotation, unused for now
                ensureSize(w, h)
                bump()
            }
            Opcode.FILLSCREEN -> {
                val fg = body.u16()
                canvas.drawColor(color565(fg))
                bump()
            }
            Opcode.DRAWRECT -> {
                val (x, y, w, h) = body.u16x4()
                val fg = body.u16()
                paint.style = Paint.Style.STROKE
                paint.color = color565(fg)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), paint)
                bump()
            }
            Opcode.FILLRECT -> {
                val (x, y, w, h) = body.u16x4()
                val fg = body.u16()
                paint.style = Paint.Style.FILL
                paint.color = color565(fg)
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat(), paint)
                bump()
            }
            Opcode.DRAWROUNDRECT, Opcode.FILLROUNDRECT -> {
                val (x, y, w, h) = body.u16x4()
                val r = body.u16()
                val fg = body.u16()
                paint.style = if (fn == Opcode.FILLROUNDRECT) Paint.Style.FILL else Paint.Style.STROKE
                paint.color = color565(fg)
                canvas.drawRoundRect(
                    RectF(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat()),
                    r.toFloat(), r.toFloat(), paint
                )
                bump()
            }
            Opcode.DRAWCIRCLE, Opcode.FILLCIRCLE -> {
                val x = body.u16(); val y = body.u16(); val r = body.u16(); val fg = body.u16()
                paint.style = if (fn == Opcode.FILLCIRCLE) Paint.Style.FILL else Paint.Style.STROKE
                paint.color = color565(fg)
                canvas.drawCircle(x.toFloat(), y.toFloat(), r.toFloat(), paint)
                bump()
            }
            Opcode.DRAWTRIANGLE, Opcode.FILLTRIANGLE -> {
                val x = body.u16(); val y = body.u16()
                val x2 = body.u16(); val y2 = body.u16()
                val x3 = body.u16(); val y3 = body.u16()
                val fg = body.u16()
                paint.style = if (fn == Opcode.FILLTRIANGLE) Paint.Style.FILL else Paint.Style.STROKE
                paint.color = color565(fg)
                val path = Path().apply {
                    moveTo(x.toFloat(), y.toFloat())
                    lineTo(x2.toFloat(), y2.toFloat())
                    lineTo(x3.toFloat(), y3.toFloat())
                    close()
                }
                canvas.drawPath(path, paint)
                bump()
            }
            Opcode.DRAWELLIPSE, Opcode.FILLELLIPSE -> {
                val x = body.u16(); val y = body.u16(); val rx = body.u16(); val ry = body.u16(); val fg = body.u16()
                paint.style = if (fn == Opcode.FILLELLIPSE) Paint.Style.FILL else Paint.Style.STROKE
                paint.color = color565(fg)
                canvas.drawOval(
                    RectF((x - rx).toFloat(), (y - ry).toFloat(), (x + rx).toFloat(), (y + ry).toFloat()),
                    paint
                )
                bump()
            }
            Opcode.DRAWLINE -> {
                val x = body.u16(); val y = body.u16(); val x1 = body.u16(); val y1 = body.u16(); val fg = body.u16()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = color565(fg)
                canvas.drawLine(x.toFloat(), y.toFloat(), x1.toFloat(), y1.toFloat(), paint)
                bump()
            }
            Opcode.DRAWWIDELINE -> {
                val x = body.u16(); val y = body.u16(); val bx = body.u16(); val by = body.u16()
                val wd = body.u16(); val fg = body.u16(); body.u16() // bg, unused
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = if (wd > 0) wd.toFloat() else 1f
                paint.color = color565(fg)
                canvas.drawLine(x.toFloat(), y.toFloat(), bx.toFloat(), by.toFloat(), paint)
                bump()
            }
            Opcode.DRAWFASTVLINE -> {
                val x = body.u16(); val y = body.u16(); val h = body.u16(); val fg = body.u16()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = color565(fg)
                canvas.drawLine(x.toFloat(), y.toFloat(), x.toFloat(), (y + h).toFloat(), paint)
                bump()
            }
            Opcode.DRAWFASTHLINE -> {
                val x = body.u16(); val y = body.u16(); val w = body.u16(); val fg = body.u16()
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 1f
                paint.color = color565(fg)
                canvas.drawLine(x.toFloat(), y.toFloat(), (x + w).toFloat(), y.toFloat(), paint)
                bump()
            }
            Opcode.DRAWARC -> {
                val x = body.u16(); val y = body.u16(); val r = body.u16(); val ir = body.u16()
                val startAngle = body.u16(); val endAngle = body.u16()
                val fg = body.u16(); body.u16() // bg, unused
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = (r - ir).let { if (it > 0) it.toFloat() else 1f }
                paint.color = color565(fg)
                val radius = (r + ir) / 2f
                val rect = RectF(x - radius, y - radius, x + radius, y + radius)
                // Match index.js: 0 deg is up, sweep clockwise.
                canvas.drawArc(rect, startAngle.toFloat() - 90f, (endAngle - startAngle).toFloat(), false, paint)
                bump()
            }
            Opcode.DRAWCENTRESTRING, Opcode.DRAWRIGHTSTRING, Opcode.DRAWSTRING, Opcode.PRINT -> {
                val x = body.u16(); val y = body.u16(); val size = body.u16()
                val fg = body.u16(); val bg = body.u16()
                val txt = body.remainingAsString().replace("\\n", "")
                val fw = when (size) { 3 -> 13.5f; 2 -> 9f; else -> 4.5f }
                val textHeight = size * 8f
                var drawX = x.toFloat()
                val textWidth = txt.length * fw
                if (fn == Opcode.DRAWRIGHTSTRING) drawX -= textWidth
                if (fn == Opcode.DRAWCENTRESTRING) drawX -= textWidth / 2f

                if (bg != fg) {
                    paint.style = Paint.Style.FILL
                    paint.color = color565(bg)
                    canvas.drawRect(drawX, y.toFloat(), drawX + textWidth, y + textHeight, paint)
                }
                textPaint.color = color565(fg)
                textPaint.textSize = textHeight
                canvas.drawText(txt, drawX, y + textHeight * 0.8f, textPaint)
                bump()
            }
            Opcode.DRAWPIXEL -> {
                val x = body.u16(); val y = body.u16(); val fg = body.u16()
                paint.style = Paint.Style.FILL
                paint.color = color565(fg)
                canvas.drawPoint(x.toFloat(), y.toFloat(), paint)
                bump()
            }
            Opcode.DRAWIMAGE -> {
                // File-backed images aren't fetchable over this BLE link yet (file transfer
                // is a later step) - skip silently rather than drawing garbage.
            }
            else -> { /* unknown opcode: ignore rather than crash the stream */ }
        }
    }

    private fun bump() {
        generation++
    }
}

private data class U16x4(val a: Int, val b: Int, val c: Int, val d: Int)

private class PacketReader(private val data: ByteArray, startOffset: Int) {
    private var pos = startOffset

    fun u8(): Int {
        if (pos >= data.size) return 0
        return (data[pos++].toInt() and 0xFF)
    }

    fun u16(): Int {
        if (pos + 1 >= data.size) {
            pos = data.size
            return 0
        }
        val hi = data[pos].toInt() and 0xFF
        val lo = data[pos + 1].toInt() and 0xFF
        pos += 2
        return (hi shl 8) or lo
    }

    fun u16x4(): U16x4 = U16x4(u16(), u16(), u16(), u16())

    fun remainingAsString(): String {
        if (pos >= data.size) return ""
        val s = String(data, pos, data.size - pos, Charsets.UTF_8)
        pos = data.size
        return s
    }
}

/**
 * Reassembles the raw NUS notification byte stream into individual draw packets.
 * The same TX characteristic also carries plain-ASCII serial-console text (command
 * echoes, the "# " prompt, etc.) interleaved with binary packets, so anything found
 * before the next 0xAA header is treated as console text and dropped here.
 */
class PacketReassembler(private val onPacket: (ByteArray) -> Unit) {
    private var buffer = ByteArray(0)

    fun feed(chunk: ByteArray) {
        buffer += chunk
        while (true) {
            val headerIdx = buffer.indexOfFirst { (it.toInt() and 0xFF) == HEADER }
            if (headerIdx < 0) {
                buffer = ByteArray(0)
                return
            }
            if (headerIdx > 0) {
                buffer = buffer.copyOfRange(headerIdx, buffer.size)
            }
            if (buffer.size < 2) return // need the size byte
            val size = buffer[1].toInt() and 0xFF
            if (size < 3) {
                // Malformed; drop this header byte and resync on the next one.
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
