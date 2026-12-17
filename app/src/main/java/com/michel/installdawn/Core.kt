package com.michel.installdawn

import org.json.JSONObject
import org.w3c.dom.Element
import java.math.BigInteger
import java.net.URI
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

/** What an Instagram link points to. */
sealed class Link {
    data class Post(val code: String) : Link() {
        val pk: String get() = shortcodeToPk(code)
    }
    data class Story(val user: String, val id: String?) : Link()
    data class Highlight(val id: String, val itemId: String? = null) : Link()
    /** instagram.com/share/... has to be opened to learn the real address. */
    data class Share(val url: String) : Link()
}

private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

fun shortcodeToPk(code: String): String {
    // Follower-only links carry 28 extra characters after the real code.
    val c = if (code.length > 28) code.dropLast(28) else code
    val base = BigInteger.valueOf(64)
    return c.fold(BigInteger.ZERO) { acc, ch ->
        acc.multiply(base).add(BigInteger.valueOf(ALPHABET.indexOf(ch).toLong()))
    }.toString()
}

fun parseLink(text: String): Link? {
    val raw = Regex("""(?:https?://)?(?:www\.|m\.)?(?:instagram\.com|instagr\.am)/[^\s<>"']+""", RegexOption.IGNORE_CASE)
        .find(text)?.value ?: return null
    val url = if (raw.startsWith("http", true)) raw else "https://$raw"
    val path = url.substringAfter("://").substringAfter('/').substringBefore('?').substringBefore('#').trim('/')
    val query = url.substringAfter('?', "").substringBefore('#')
    val parts = path.split('/').filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null

    when (parts[0]) {
        "share" -> return Link.Share("https://www.instagram.com/$path/")
        "s" -> {
            val decoded = runCatching { String(Base64.getUrlDecoder().decode(parts.getOrNull(1)?.trimEnd('='))) }.getOrNull()
            val id = decoded?.let { Regex("""highlight:(\d+)""").find(it) }?.groupValues?.get(1) ?: return null
            val item = Regex("""story_media_id=(\d+)""").find(query)?.groupValues?.get(1)
            return Link.Highlight(id, item)
        }
        "stories" -> {
            val who = parts.getOrNull(1) ?: return null
            val id = parts.getOrNull(2)?.takeIf { p -> p.all(Char::isDigit) }
            return if (who == "highlights") id?.let { Link.Highlight(it) } else Link.Story(who, id)
        }
    }
    val at = parts.indexOfFirst { it in setOf("p", "tv", "reel", "reels") }
    if (at !in 0..1) return null
    val code = parts.getOrNull(at + 1) ?: return null
    return if (code != "audio" && code.matches(Regex("""[A-Za-z0-9_-]{5,}"""))) Link.Post(code) else null
}

/** One way to fetch a video: a ready file, or a separate picture track plus its sound track. */
data class VideoOption(
    val url: String,
    val audioUrl: String?,
    val width: Int,
    val height: Int,
    val codec: String,
    val bitrate: Int,
    val adaptive: Boolean,
) {
    val pixels: Long get() = width.toLong() * height
}

data class MediaItem(val id: String, val videos: List<VideoOption>, val imageUrl: String?) {
    val isVideo: Boolean get() = videos.isNotEmpty()
}

data class MediaSet(val owner: String, val isPrivate: Boolean, val items: List<MediaItem>)

/** Only Instagram's own file servers are ever contacted for downloads. */
fun isMediaHost(url: String): Boolean = runCatching {
    val u = URI(url)
    val h = u.host.orEmpty().lowercase()
    u.scheme == "https" && (h.endsWith(".cdninstagram.com") || h.endsWith(".fbcdn.net"))
}.getOrDefault(false)

private fun codecRank(c: String) = when {
    c.isEmpty() || c.startsWith("avc") -> 0
    c.startsWith("hvc") || c.startsWith("hev") -> 1
    c.startsWith("vp") -> 2
    else -> 3
}

/** Highest resolution first. At the same size, the ready file wins, then the most compatible codec. */
fun rankVideos(all: List<VideoOption>): List<VideoOption> = all.sortedWith(
    compareByDescending<VideoOption> { it.pixels }
        .thenBy { it.adaptive }
        .thenBy { codecRank(it.codec) }
        .thenByDescending { it.bitrate }
)

fun parseDash(xml: String, hasAudio: Boolean?): List<VideoOption> {
    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xml.byteInputStream())
    val reps = doc.getElementsByTagName("Representation")
    data class Rep(val e: Element, val url: String, val mime: String, val codec: String, val rate: Int)

    val list = (0 until reps.length).mapNotNull { i ->
        val e = reps.item(i) as Element
        val parent = e.parentNode as? Element
        fun attr(n: String) = e.getAttribute(n).ifEmpty { parent?.getAttribute(n).orEmpty() }
        val url = e.getElementsByTagName("BaseURL").item(0)?.textContent?.trim().orEmpty()
        if (!isMediaHost(url)) null
        else Rep(e, url, attr("mimeType").ifEmpty { attr("contentType") }, attr("codecs"), attr("bandwidth").toIntOrNull() ?: 0)
    }
    val audio = list.filter { it.mime.startsWith("audio") }.maxByOrNull { it.rate }
    // Never trade sound for resolution: without a sound track, use the ready file instead.
    if (audio == null && hasAudio != false) return emptyList()
    return list.filter { it.mime.startsWith("video") }.mapNotNull {
        val w = it.e.getAttribute("width").toIntOrNull() ?: return@mapNotNull null
        val h = it.e.getAttribute("height").toIntOrNull() ?: return@mapNotNull null
        VideoOption(it.url, audio?.url, w, h, it.codec, it.rate, true)
    }
}

fun parseMediaSet(data: JSONObject): MediaSet {
    val media = data.getJSONArray("media")
    val items = (0 until media.length()).mapNotNull { i ->
        val m = media.getJSONObject(i)
        val videos = ArrayList<VideoOption>()
        m.optJSONArray("video_versions")?.let { a ->
            for (k in 0 until a.length()) {
                val v = a.getJSONObject(k)
                val url = v.optString("url")
                if (isMediaHost(url)) {
                    videos += VideoOption(url, null, v.optInt("width"), v.optInt("height"), "", v.optInt("bandwidth"), false)
                }
            }
        }
        if (videos.isNotEmpty() && !m.isNull("dash")) {
            val hasAudio = if (m.isNull("has_audio")) null else m.optBoolean("has_audio")
            runCatching { videos += parseDash(m.getString("dash"), hasAudio) }
        }
        var best: String? = null
        var bestSize = -1L
        m.optJSONArray("images")?.let { a ->
            for (k in 0 until a.length()) {
                val c = a.getJSONObject(k)
                val size = c.optLong("width") * c.optLong("height")
                if (size > bestSize && isMediaHost(c.optString("url"))) {
                    best = c.optString("url"); bestSize = size
                }
            }
        }
        if (videos.isEmpty() && best == null) null else MediaItem(m.optString("id"), rankVideos(videos), best)
    }
    return MediaSet(data.optString("owner"), data.optBoolean("isPrivate"), items)
}
