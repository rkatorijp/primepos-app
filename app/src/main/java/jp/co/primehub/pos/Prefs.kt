package jp.co.primehub.pos

import android.content.Context

/** which store this tablet prints for (set from Admin → Printers → "Use this tablet") */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("print", Context.MODE_PRIVATE)
    fun url(c: Context) = sp(c).getString("url", "") ?: ""
    fun key(c: Context) = sp(c).getString("key", "") ?: ""
    fun store(c: Context) = sp(c).getString("store", "") ?: ""
    fun kanji(c: Context) = sp(c).getBoolean("kanji", true)
    fun configured(c: Context) = url(c).isNotEmpty() && key(c).isNotEmpty()
    fun save(c: Context, url: String, key: String, store: String) =
        sp(c).edit().putString("url", url).putString("key", key).putString("store", store).apply()

    /** printers this tablet has printed to (from Prime POS tickets and test prints), offered in Android's print screen
     *  by DocPrintService so delivery apps (出前館, ロケットナウ …) can print on them. JSON {ip: {name, ip, port, width}} */
    fun printers(c: Context): org.json.JSONObject =
        try { org.json.JSONObject(sp(c).getString("printers", "{}") ?: "{}") } catch (_: Exception) { org.json.JSONObject() }
    @Synchronized fun rememberPrinter(c: Context, name: String, ip: String, port: Int, width: Int) {
        if (ip.isBlank()) return
        val all = printers(c); val old = all.optJSONObject(ip)
        if (old != null && old.optString("name") == name && old.optInt("port") == port && old.optInt("width") == width) return
        all.put(ip, org.json.JSONObject().put("name", name).put("ip", ip).put("port", port).put("width", width))
        sp(c).edit().putString("printers", all.toString()).apply()
    }
    fun clear(c: Context) = sp(c).edit().remove("url").remove("key").remove("store").apply()
}
