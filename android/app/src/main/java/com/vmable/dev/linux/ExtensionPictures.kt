package com.vmable.dev.linux

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** The pictures of GNOME's extensions, from the site where they come from. Kept for a week, as makers change them. */
object ExtensionPictures {
    const val SITE = "https://extensions.gnome.org"
    private const val MOST = 8 shl 20
    private const val WEEK = 7 * 24 * 3600_000L

    /** Null: it has none, or there is no network. */
    @Synchronized fun of(context: Context, l: Looks.Look): File? {
        val file = File(context.cacheDir, "extensions/${l.name}")
        if (System.currentTimeMillis() - file.lastModified() < WEEK) return file.takeIf { it.length() > 0 }
        return runCatching {
            val path = JSONObject(String(get("/extension-info/?uuid=" + URLEncoder.encode(l.id, "UTF-8")))).optString("screenshot")
            file.parentFile!!.mkdirs()
            val new = File(file.path + ".new")
            new.writeBytes(if (path.startsWith("/extension-data/")) get(path) else ByteArray(0))       // empty: it has none
            new.renameTo(file)
            file.takeIf { it.length() > 0 }
        }.onFailure { Log.i("VMableLooks", "the picture of ${l.title}: $it") }.getOrNull() ?: file.takeIf { it.length() > 0 }
    }

    private fun get(path: String): ByteArray {
        val c = URL(SITE + path).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 20_000
        try { return c.inputStream.use { it.readNBytes(MOST) } } finally { c.disconnect() }
    }
}
