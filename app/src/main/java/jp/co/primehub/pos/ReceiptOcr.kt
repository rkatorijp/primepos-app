package jp.co.primehub.pos

import android.graphics.BitmapFactory
import android.util.Base64
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads the text on a receipt photo ON THE TABLET (Google ML Kit, Japanese + Latin model bundled in the app).
 * No internet, no outside AI, no per-use cost. The page gets every text line with its box, so it can tell
 * which price sits on the 合計 row; working out the total / date / shop is done by the page (ui/receipt.js),
 * so the rules can be improved with a Prime POS update, without a new app.
 */
object ReceiptOcr {
    private val recognizer by lazy { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }

    /** base64 JPEG/PNG in, JSON {ok, lines:[{t, b:[l,t,r,b]}], w, h} or {ok:false, error} out (on the main thread) */
    fun read(b64: String, done: (String) -> Unit) {
        val bmp = try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) { null }
        if (bmp == null) { done(JSONObject().put("ok", false).put("error", "image").toString()); return }
        recognizer.process(InputImage.fromBitmap(bmp, 0))
            .addOnSuccessListener { res ->
                val lines = JSONArray()
                for (block in res.textBlocks) for (line in block.lines) {
                    val r = line.boundingBox ?: continue
                    lines.put(JSONObject().put("t", line.text).put("b", JSONArray(listOf(r.left, r.top, r.right, r.bottom))))
                }
                done(JSONObject().put("ok", true).put("lines", lines).put("w", bmp.width).put("h", bmp.height).toString())
            }
            .addOnFailureListener { e -> done(JSONObject().put("ok", false).put("error", e.javaClass.simpleName).toString()) }
    }
}
