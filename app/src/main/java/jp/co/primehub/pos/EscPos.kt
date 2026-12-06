package jp.co.primehub.pos

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.Charset

/**
 * Prime POS ticket text -> ESC/POS bytes for 80mm / 58mm network printers
 * (Epson TM-T20II / TM-T88V, SII RP-F10, Star in ESC/POS mode ...).
 *
 * Ticket lines may start with markers (any order, any number):
 *   [[CENTER]]  centre this line
 *   [[BIG]]     double width + double height
 *   [[BOLD]]    bold
 *   [[TALL]]    double height, normal width (kitchen tickets: big enough to read, long names still fit)
 *   [[DRAWER]]  open the cash drawer (a line with only this prints nothing)
 *   [[CUT]]     (a line of its own) feed and cut here: one ticket per dish (Prime POS 1.19.0, "single item per ticket")
 *   [[IMG]]     print this line as a picture (drawn by Android), so emoji the printer has no font for still print, e.g. 🌶🌶(2).
 *               Receipts (app 1.0.8, caps "rcpt") come with every line as [[IMG]]: "left<TAB>right" puts the price on the right edge,
 *               a line of only "-" is a dotted rule, and the text uses Android's normal font, like the Loyverse receipt.
 * Japanese text is sent as Shift-JIS (Windows-31J) with Kanji mode on, which Japanese-model printers expect.
 */
object EscPos {
    private const val ESC: Byte = 0x1B
    private const val GS: Byte = 0x1D
    private const val FS: Byte = 0x1C
    private val SJIS: Charset = Charset.forName("windows-31j")
    private val MARK = Regex("^\\[\\[(CENTER|BIG|BOLD|DRAWER|TALL|IMG)]]")

    /** widthDots: 576 for 80 mm paper, 384 for 58 mm (only used for [[IMG]] lines) */
    /** fontScale: the printer's letter size from Prime POS 1.20.3 (小 0.85 / 中 1 / 大 1.25), used for picture lines; text lines get it from the server */
    fun render(text: String, kanji: Boolean = true, cut: Boolean = true, widthDots: Int = 576, fontScale: Float = 1f): ByteArray {
        val out = ByteArrayOutputStream()
        var printed = false   // a job with only [[DRAWER]] opens the drawer without feeding or cutting blank paper
        out.write(byteArrayOf(ESC, 0x40))                                        // initialise
        if (kanji) out.write(byteArrayOf(FS, 0x26, FS, 0x43, 0x01))              // Kanji mode on, Shift-JIS
        val clean = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)   // "ハ"+゛ from a Mac -> "バ" (Shift-JIS has no combining marks)
        for (raw in clean.replace("\r\n", "\n").trimEnd('\n').split("\n")) {
            if (raw.trim() == "[[CUT]]") { if (printed) out.write(byteArrayOf(ESC, 0x64, 0x01, GS, 0x56, 0x42, 0x00)); printed = false; continue }   // 1 line + feed to the cutter: less paper between dishes
            var line = raw
            var center = false; var big = false; var bold = false; var drawer = false; var tall = false; var img = false
            while (true) {
                val m = MARK.find(line) ?: break
                when (m.groupValues[1]) { "CENTER" -> center = true; "BIG" -> big = true; "BOLD" -> bold = true; "DRAWER" -> drawer = true; "TALL" -> tall = true; "IMG" -> img = true }
                line = line.substring(m.value.length)
            }
            if (drawer) out.write(drawerKick())
            if (drawer && line.isEmpty()) continue
            if (img) { out.write(raster(line, widthDots, big || tall, bold, center, fontScale)); printed = true; continue }
            if (center) out.write(byteArrayOf(ESC, 0x61, 0x01))
            if (big) out.write(byteArrayOf(GS, 0x21, 0x11)) else if (tall) out.write(byteArrayOf(GS, 0x21, 0x01))
            if (bold) out.write(byteArrayOf(ESC, 0x45, 0x01))
            out.write(encode(line, kanji))
            out.write(0x0A)
            printed = true
            if (center) out.write(byteArrayOf(ESC, 0x61, 0x00))
            if (big || tall) out.write(byteArrayOf(GS, 0x21, 0x00))
            if (bold) out.write(byteArrayOf(ESC, 0x45, 0x00))
        }
        if (cut && printed) out.write(byteArrayOf(ESC, 0x64, 0x02, GS, 0x56, 0x42, 0x00))    // feed 2 lines, then GS V B feeds to the cutter and cuts (was 4: wasted paper)
        return out.toByteArray()
    }

    /** one text line drawn as a 1-bit picture (GS v 0) with Android's own fonts, so 🌶 and other emoji print too.
     *  "left\tright": the right part sits on the right edge (prices); a long left part wraps. "-" alone: a dotted rule. */
    fun raster(line: String, widthDots: Int, large: Boolean, bold: Boolean, center: Boolean, scale: Float = 1f): ByteArray {
        val w = widthDots.coerceIn(256, 832) / 8 * 8
        val margin = (w / 72f)
        if (line == "-") return bitmapBytes(w, (w / 24f).toInt()) { c ->
            val p = Paint().apply { color = Color.BLACK; strokeWidth = 2f }
            var x = margin; val y = w / 48f
            while (x < w - margin) { c.drawLine(x, y, minOf(x + 3f, w - margin), y, p); x += 8f }
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; textSize = (if (large) w / 12.5f else w / 21f) * scale.coerceIn(0.6f, 1.6f)
            typeface = Typeface.create(Typeface.DEFAULT, if (bold || large) Typeface.BOLD else Typeface.NORMAL)
        }
        if (line.isEmpty()) return bitmapBytes(w, (paint.textSize * 0.6f).toInt()) { }
        // big one-piece lines (the shop name) shrink until they fit on one line instead of wrapping (the owner asked)
        if (large && line.indexOf('\t') < 0) while (paint.textSize > w / 21f && paint.measureText(line) > w - 2 * margin) paint.textSize -= 1f
        val tab = line.indexOf('\t')
        val left = if (tab >= 0) line.substring(0, tab) else line
        val right = if (tab >= 0) line.substring(tab + 1) else ""
        val rw = if (right.isEmpty()) 0f else paint.measureText(right) + paint.textSize * 0.8f
        val rows = wrap(left, paint, w - 2 * margin - rw)
        val fm = paint.fontMetrics
        val lh = (fm.descent - fm.ascent) * 1.08f
        return bitmapBytes(w, (lh * rows.size + 4).toInt()) { c ->
            rows.forEachIndexed { i, s ->
                val y = -fm.ascent + 2 + lh * i
                val x = if (center) ((w - paint.measureText(s)) / 2).coerceAtLeast(0f) else margin
                c.drawText(s, x, y, paint)
            }
            if (right.isNotEmpty()) c.drawText(right, w - margin - paint.measureText(right), -fm.ascent + 2, paint)
        }
    }

    // break a line into pieces that fit (keeps leading spaces on the first piece; long names go on more rows)
    private fun wrap(s: String, p: Paint, max: Float): List<String> {
        if (s.isEmpty() || p.measureText(s) <= max) return listOf(s)
        val out = mutableListOf<String>(); var cur = StringBuilder()
        for (ch in s) {
            if (cur.isNotEmpty() && p.measureText(cur.toString() + ch) > max) {
                val sp = cur.lastIndexOf(" ")
                if (sp > cur.length / 2 && ch != ' ') { out.add(cur.substring(0, sp)); cur = StringBuilder("    " + cur.substring(sp + 1)) }
                else { out.add(cur.toString()); cur = StringBuilder("    ") }
            }
            cur.append(ch)
        }
        if (cur.isNotBlank()) out.add(cur.toString())
        return out
    }

    private fun bitmapBytes(w: Int, hIn: Int, draw: (Canvas) -> Unit): ByteArray {
        val h = hIn.coerceAtLeast(4)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp); c.drawColor(Color.WHITE); draw(c)
        val rowBytes = w / 8
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(GS, 0x76, 0x30, 0x00, (rowBytes and 0xFF).toByte(), (rowBytes shr 8).toByte(), (h and 0xFF).toByte(), (h shr 8).toByte()))
        val px = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(px, 0, w, 0, y, w, 1)
            for (bx in 0 until rowBytes) {
                var b = 0
                for (bit in 0 until 8) {
                    val p = px[bx * 8 + bit]
                    val lum = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000   // red chili -> dark enough to print
                    if (Color.alpha(p) > 80 && lum < 170) b = b or (0x80 shr bit)
                }
                out.write(b)
            }
        }
        bmp.recycle()
        return out.toByteArray()
    }

    /** a whole picture (a delivery app's order page) as 1-bit raster, sent in bands of 256 rows:
     *  some printers (SII RP-F10, older Epson) drop one very tall GS v 0 image. */
    fun image(bmp: Bitmap, threshold: Int = 165): ByteArray {
        val w = bmp.width / 8 * 8; val rowBytes = w / 8
        val out = ByteArrayOutputStream()
        val px = IntArray(w)
        var y0 = 0
        while (y0 < bmp.height) {
            val h = minOf(256, bmp.height - y0)
            out.write(byteArrayOf(GS, 0x76, 0x30, 0x00, (rowBytes and 0xFF).toByte(), (rowBytes shr 8).toByte(), (h and 0xFF).toByte(), (h shr 8).toByte()))
            for (y in y0 until y0 + h) {
                bmp.getPixels(px, 0, w, 0, y, w, 1)
                for (bx in 0 until rowBytes) {
                    var b = 0
                    for (bit in 0 until 8) {
                        val p = px[bx * 8 + bit]
                        val lum = (Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000
                        if (Color.alpha(p) > 80 && lum < threshold) b = b or (0x80 shr bit)
                    }
                    out.write(b)
                }
            }
            y0 += h
        }
        return out.toByteArray()
    }
    fun begin(): ByteArray = byteArrayOf(ESC, 0x40)
    fun feedCut(): ByteArray = byteArrayOf(ESC, 0x64, 0x02, GS, 0x56, 0x42, 0x00)

    /** ESC p 0 25 250: pulse on drawer pin 2 (the usual drawer connector) */
    fun drawerKick(): ByteArray = byteArrayOf(ESC, 0x70, 0x00, 0x19, 0xFA.toByte())

    private fun encode(s: String, kanji: Boolean): ByteArray {
        // Japanese printers print 0x5C as ¥ ; Windows-31J has no ¥ of its own
        val t = s.replace('¥', '\\').replace('￥', '\\')
        return if (kanji) t.toByteArray(SJIS) else t.toByteArray(Charsets.US_ASCII)
    }

    /** send bytes to a printer: "bt:AA:BB:…" = paired Bluetooth printer, anything else = network printer (Wi-Fi / LAN, raw port 9100) */
    fun send(c: Context, address: String, port: Int, data: ByteArray, copies: Int = 1, timeoutMs: Int = 5000) =
        if (BtPrinter.isBt(address)) BtPrinter.send(c, address, data, copies, maxOf(timeoutMs, 8000))
        else sendNet(address, if (port > 0) port else 9100, data, copies, timeoutMs)

    /** send bytes to a network printer (raw port 9100). Throws on any network error. */
    fun sendNet(ip: String, port: Int, data: ByteArray, copies: Int = 1, timeoutMs: Int = 5000) {
        Socket().use { s ->
            s.connect(InetSocketAddress(ip, port), timeoutMs)
            s.soTimeout = timeoutMs
            val o = s.getOutputStream()
            repeat(copies.coerceIn(1, 5)) { o.write(data) }
            o.flush()
        }
    }

    fun testTicket(name: String, width: Int): String {
        val line = "-".repeat(width.coerceIn(24, 64))
        return listOf(
            "[[CENTER]][[BIG]]Prime POS",
            "[[CENTER]]テスト印刷 Test print",
            line,
            "プリンター: $name",
            "日本語の印字テスト：バターチキン ¥1,290",
            "English: Butter Chicken x 2",
            line,
            "[[CENTER]][[BOLD]]OK",
        ).joinToString("\n")
    }
}
