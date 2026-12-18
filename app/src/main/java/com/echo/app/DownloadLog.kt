package com.echo.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * History of files the app saved to the phone's Downloads folder (page downloads and blob/data downloads).
 * Only a small record is kept (name, type, size, time, where it is); the files themselves are never touched.
 * Stored in SharedPreferences "echo_downloads" as a JSON array, newest first, at most [MAX] entries. Thread-safe.
 */
object DownloadLog {
    private const val PREFS = "echo_downloads"; private const val KEY = "log"; private const val MAX = 200

    class Entry(val id: Long, val name: String, val mime: String?, val size: Long, val time: Long, val uri: String?)

    @Synchronized fun add(ctx: Context, name: String, mime: String?, size: Long, uri: String?) {
        try {
            val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = load(p.getString(KEY, null))
            val now = System.currentTimeMillis()
            val out = JSONArray()
            out.put(JSONObject().put("i", now).put("n", name).put("m", mime ?: "").put("s", size).put("t", now).put("u", uri ?: ""))
            for (k in 0 until arr.length()) { if (out.length() >= MAX) break; val o = arr.optJSONObject(k) ?: continue; if (uri.isNullOrEmpty() || o.optString("u") != uri) out.put(o) }   // same file again = one entry
            p.edit().putString(KEY, out.toString()).apply()
        } catch (e: Exception) {}
    }

    @Synchronized fun all(ctx: Context): List<Entry> {
        val arr = load(ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
        val l = ArrayList<Entry>()
        for (k in 0 until arr.length()) {
            val o = arr.optJSONObject(k) ?: continue
            l.add(Entry(o.optLong("i"), o.optString("n"), o.optString("m").ifEmpty { null }, o.optLong("s", -1L), o.optLong("t"), o.optString("u").ifEmpty { null }))
        }
        return l
    }

    @Synchronized fun remove(ctx: Context, id: Long) {
        try {
            val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = load(p.getString(KEY, null)); val out = JSONArray()
            for (k in 0 until arr.length()) { val o = arr.optJSONObject(k) ?: continue; if (o.optLong("i") != id) out.put(o) }
            p.edit().putString(KEY, out.toString()).apply()
        } catch (e: Exception) {}
    }

    @Synchronized fun clear(ctx: Context) { ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).apply() }

    private fun load(s: String?): JSONArray = try { if (s.isNullOrEmpty()) JSONArray() else JSONArray(s) } catch (e: Exception) { JSONArray() }
}
