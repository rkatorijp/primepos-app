package jp.co.primehub.pos

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService as AndroidPrintService
import android.printservice.PrinterDiscoverySession
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.Collections

/**
 * "Prime POS プリンター" in Android's print screen (app 1.0.10).
 * Delivery apps (出前館, ロケットナウ …) only auto-print on Star printers; anything else goes through Android printing,
 * which lays the order out on an A4 page. Sent as-is, an 80 mm printer shrinks the A4 page (tiny text) and an A4 printer
 * wastes half a sheet. Here each page is cut down to its printed part (white margins removed), enlarged to the full
 * paper width and sent to the shop's receipt printer (SII RP-F10, Epson …) as ESC/POS pictures, then cut.
 * The printers offered are the ones this tablet already prints to for Prime POS (Prefs.printers).
 */
class DocPrintService : AndroidPrintService() {
    private val main = Handler(Looper.getMainLooper())
    private val cancelled = Collections.synchronizedSet(HashSet<String>())

    companion object {
        // a receipt roll, so apps that lay out for the paper (web pages) wrap their text to 80 mm instead of A4
        val ROLL80 = PrintAttributes.MediaSize("PP_ROLL80", "80mm レシート Receipt roll", 3150, 11693)
        val ROLL58 = PrintAttributes.MediaSize("PP_ROLL58", "58mm レシート Receipt roll", 2283, 11693)
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession = Session()

    private inner class Session : PrinterDiscoverySession() {
        override fun onStartPrinterDiscovery(priorityList: MutableList<PrinterId>) { addPrinters(infos()) }
        override fun onStopPrinterDiscovery() {}
        override fun onValidatePrinters(printerIds: MutableList<PrinterId>) { addPrinters(infos()) }
        override fun onStartPrinterStateTracking(printerId: PrinterId) { addPrinters(infos()) }
        override fun onStopPrinterStateTracking(printerId: PrinterId) {}
        override fun onDestroy() {}

        private fun infos(): List<PrinterInfo> {
            val all = Prefs.printers(this@DocPrintService); val out = mutableListOf<PrinterInfo>()
            for (ip in all.keys()) {
                val p = all.getJSONObject(ip)
                val id = generatePrinterId(ip)
                val narrow = p.optInt("width", 42) <= 32
                val caps = PrinterCapabilitiesInfo.Builder(id)
                    .addMediaSize(if (narrow) ROLL58 else ROLL80, true)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_A4, false)
                    .addResolution(PrintAttributes.Resolution("r203", "203 dpi", 203, 203), true)
                    .setColorModes(PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_MONOCHROME)
                    .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                    .build()
                out.add(PrinterInfo.Builder(id, "Prime POS · " + p.optString("name", ip), PrinterInfo.STATUS_IDLE)
                    .setDescription(if (BtPrinter.isBt(ip)) "Bluetooth" else ip)
                    .setCapabilities(caps).build())
            }
            return out
        }
    }

    override fun onPrintJobQueued(job: PrintJob) {
        val p = Prefs.printers(this).optJSONObject(job.info.printerId?.localId ?: "")
        val data = job.document.data
        if (p == null || data == null) { job.fail(getString(R.string.doc_no_printer)); return }
        if (job.isQueued) job.start()
        val key = job.id.toString()
        val copies = job.info.copies
        val tmp = File(cacheDir, "print-$key.pdf")
        Thread {
            var err: String? = null
            try {
                data.use { pfd -> FileInputStream(pfd.fileDescriptor).use { i -> tmp.outputStream().use { o -> i.copyTo(o) } } }
                val dots = if (p.optInt("width", 42) <= 32) 384 else 576
                val bytes = render(tmp, dots)
                if (!cancelled.contains(key)) EscPos.send(this, p.getString("ip"), p.optInt("port", 9100), bytes, copies.coerceIn(1, 5), 8000)
            } catch (e: Exception) { err = BtPrinter.reason(e) ?: e.message ?: e.javaClass.simpleName
            } catch (e: OutOfMemoryError) { err = "too large"
            } finally { tmp.delete() }
            main.post {
                when {
                    cancelled.remove(key) -> {}
                    err == null -> job.complete()
                    else -> job.fail(getString(R.string.print_failed) + ": " + err)
                }
            }
        }.start()
    }

    override fun onRequestCancelPrintJob(job: PrintJob) { cancelled.add(job.id.toString()); job.cancel() }

    /** every page: find where something is printed, cut away the white around it, enlarge it to the paper width */
    private fun render(pdf: File, dots: Int): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(EscPos.begin())
        var printed = false
        PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
            for (i in 0 until minOf(r.pageCount, 20)) {
                r.openPage(i).use { pg ->
                    val box = contentBox(pg) ?: return@use      // a blank page: print nothing
                    val (bx, by, bw, bh) = box
                    val k = (dots / bw).coerceAtMost(8f)          // points -> printer dots
                    val h = (bh * k).toInt().coerceIn(8, 20000)
                    val bmp = Bitmap.createBitmap(dots, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    val m = Matrix(); m.setTranslate(-bx, -by); m.postScale(k, k)
                    pg.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    out.write(EscPos.image(bmp, 180))
                    bmp.recycle(); printed = true; Unit
                }
            }
        }
        if (!printed) throw IllegalStateException(getString(R.string.doc_blank))
        out.write(EscPos.feedCut())
        return out.toByteArray()
    }

    private data class Box(val x: Float, val y: Float, val w: Float, val h: Float)

    /** the printed part of a page in PDF points (with a small border), or null when the page is empty */
    private fun contentBox(pg: PdfRenderer.Page): Box? {
        val s = 1.5f
        val w = (pg.width * s).toInt().coerceAtLeast(1); val h = (pg.height * s).toInt().coerceAtLeast(1)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        pg.render(bmp, null, Matrix().apply { setScale(s, s) }, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        val row = IntArray(w)
        for (y in 0 until h) {
            bmp.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                if ((Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000 < 200) {
                    if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                }
            }
        }
        bmp.recycle()
        if (x1 < 0) return null
        val pad = 4f
        val bx = (x0 / s - pad).coerceAtLeast(0f); val by = (y0 / s - pad).coerceAtLeast(0f)
        val ex = (x1 / s + pad).coerceAtMost(pg.width.toFloat()); val ey = (y1 / s + pad).coerceAtMost(pg.height.toFloat())
        // very narrow content (a lone number) would be blown up huge: keep at least ~40 % of the page width
        val minW = pg.width * 0.4f
        val bw = maxOf(ex - bx, minW)
        return Box(bx, by, bw, ey - by)
    }
}
