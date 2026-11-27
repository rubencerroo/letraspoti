package com.ruben.letraspoti

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class LyricLine(val timeMs: Long, val text: String)

data class Lyrics(val synced: List<LyricLine>?, val plain: String?)

object LyricsRepo {
    private val cache = HashMap<String, Lyrics?>()
    private val timeTag = Regex("""\[(\d+):(\d+)(?:[.:](\d+))?]""")

    fun fetch(title: String, artist: String, album: String?, durationMs: Long): Lyrics? {
        val key = "$artist|$title"
        synchronized(cache) { if (cache.containsKey(key)) return cache[key] }
        val first = artist.split(",", "&", " feat.", " ft.").first().trim()
        var result = runCatching { query(title, artist, album, durationMs) }.getOrNull()
            ?: first.takeIf { it != artist }?.let { runCatching { query(title, it, null, durationMs) }.getOrNull() }
            ?: runCatching { search("q=${enc("$title $first")}", durationMs) }.getOrNull()
        if (result?.synced == null) {
            val synced = runCatching { searchSynced("q=${enc("$title $first")}", durationMs) }.getOrNull()
                ?: runCatching { netease(title, first, durationMs) }.getOrNull()
            if (synced != null) result = Lyrics(synced, result?.plain)
        }
        synchronized(cache) { cache[key] = result }
        return result
    }

    private fun query(title: String, artist: String, album: String?, durationMs: Long): Lyrics? {
        val params = buildString {
            append("track_name=").append(enc(title))
            append("&artist_name=").append(enc(artist))
            if (!album.isNullOrBlank()) append("&album_name=").append(enc(album))
            if (durationMs > 0) append("&duration=").append(durationMs / 1000)
        }
        get("https://lrclib.net/api/get?$params")?.let { parse(JSONObject(it)) }?.let { return it }

        val cleanTitle = title.replace(Regex("""\s*[(\[].*?[)\]]"""), "").replace(Regex("""\s+-\s+.*$"""), "")
        return search("track_name=${enc(cleanTitle)}&artist_name=${enc(artist)}", durationMs)
    }

    private fun search(params: String, durationMs: Long): Lyrics? {
        val body = get("https://lrclib.net/api/search?$params") ?: return null
        val arr = JSONArray(body)
        var fallback: Lyrics? = null
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val d = (o.optDouble("duration", 0.0) * 1000).toLong()
            val l = parse(o) ?: continue
            val closeDuration = durationMs <= 0 || kotlin.math.abs(d - durationMs) < 4000
            if (l.synced != null && closeDuration) return l
            if (fallback == null || (fallback.synced == null && l.synced != null)) fallback = l
        }
        return fallback
    }

    private fun searchSynced(params: String, durationMs: Long): List<LyricLine>? {
        val arr = JSONArray(get("https://lrclib.net/api/search?$params") ?: return null)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val d = (o.optDouble("duration", 0.0) * 1000).toLong()
            if (durationMs > 0 && kotlin.math.abs(d - durationMs) > 4000) continue
            parse(o)?.synced?.let { return it }
        }
        return null
    }

    private fun netease(title: String, artist: String, durationMs: Long): List<LyricLine>? {
        val body = get("https://music.163.com/api/search/get?type=1&limit=10&s=${enc("$title $artist")}") ?: return null
        val songs = JSONObject(body).optJSONObject("result")?.optJSONArray("songs") ?: return null
        val norm = { x: String -> x.lowercase().filter { it.isLetterOrDigit() } }
        for (i in 0 until songs.length()) {
            val song = songs.getJSONObject(i)
            val d = song.optLong("duration")
            if (durationMs > 0 && d > 0 && kotlin.math.abs(d - durationMs) > 4000) continue
            val name = norm(song.optString("name"))
            if (name.isEmpty() || !(norm(title).contains(name) || name.contains(norm(title)))) continue
            val lrc = get("https://music.163.com/api/song/lyric?lv=1&id=${song.optLong("id")}")
                ?.let { JSONObject(it).optJSONObject("lrc")?.optString("lyric") } ?: continue
            val lines = parseLrc(lrc).filterNot { it.text.contains("作词") || it.text.contains("作曲") }
            if (lines.size > 3) return lines
        }
        return null
    }

    private fun parse(o: JSONObject): Lyrics? {
        val synced = o.optString("syncedLyrics").takeIf { it.isNotBlank() && it != "null" }?.let(::parseLrc)
        val plain = o.optString("plainLyrics").takeIf { it.isNotBlank() && it != "null" }
        if (synced.isNullOrEmpty() && plain == null) return null
        return Lyrics(synced?.takeIf { it.isNotEmpty() }, plain)
    }

    private fun parseLrc(lrc: String): List<LyricLine> {
        val out = ArrayList<LyricLine>()
        for (raw in lrc.lines()) {
            val tags = timeTag.findAll(raw).toList()
            if (tags.isEmpty()) continue
            val text = raw.substring(tags.last().range.last + 1).trim()
            for (t in tags) {
                val min = t.groupValues[1].toLong()
                val sec = t.groupValues[2].toLong()
                val frac = t.groupValues[3]
                val ms = when (frac.length) {
                    0 -> 0L
                    1 -> frac.toLong() * 100
                    2 -> frac.toLong() * 10
                    else -> frac.take(3).toLong()
                }
                out.add(LyricLine(min * 60_000 + sec * 1000 + ms, text))
            }
        }
        out.sortBy { it.timeMs }
        return out
    }

    private fun get(url: String): String? {
        repeat(3) { i ->
            val (code, body) = getOnce(url)
            if (code == 200) return body
            if (code < 500) return null
            if (i < 2) Thread.sleep(700L * (i + 1))
        }
        return null
    }

    private fun getOnce(url: String): Pair<Int, String?> {
        val c = URL(url).openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.setRequestProperty("User-Agent", "LetraSpoti/0.1 (https://github.com/)")
            val code = c.responseCode
            code to (if (code == 200) c.inputStream.bufferedReader().readText() else null)
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
