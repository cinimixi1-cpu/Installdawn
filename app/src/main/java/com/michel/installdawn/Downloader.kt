package com.michel.installdawn

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer

data class Saved(val uri: Uri, val mime: String, val width: Int, val height: Int)

/** Runs on a background thread. Files are saved exactly as Instagram serves them, with no re-encoding. */
class Downloader(private val ctx: Context, private val log: (String) -> Unit) {
    private val dir = File(ctx.cacheDir, "dl")

    fun download(set: MediaSet, progress: (index: Int, percent: Int) -> Unit): List<Saved> {
        dir.deleteRecursively()
        dir.mkdirs()
        val stamp = System.currentTimeMillis() / 1000
        val owner = set.owner.replace(Regex("[^A-Za-z0-9._-]"), "").ifEmpty { "instagram" }
        val saved = ArrayList<Saved>()
        var last: Exception? = null
        set.items.forEachIndexed { i, item ->
            try {
                val base = "${owner}_${stamp}_${i + 1}"
                saved += if (item.isVideo) video(item, base) { progress(i, it) } else image(item, base) { progress(i, it) }
            } catch (e: Exception) {
                last = e
                log("item ${i + 1} failed: ${e.javaClass.simpleName} ${e.message?.take(100)}")
            }
        }
        dir.deleteRecursively()
        if (saved.isEmpty()) throw last ?: IOException("nothing saved")
        return saved
    }

    private fun video(item: MediaItem, base: String, progress: (Int) -> Unit): Saved {
        // Best three choices, then the ready-made file as a safety net.
        val tries = (item.videos.take(3) + listOfNotNull(item.videos.firstOrNull { !it.adaptive })).distinct()
        var last: Exception? = null
        for (v in tries) {
            val out = File(dir, "$base.mp4")
            try {
                out.delete()
                if (v.audioUrl == null) {
                    fetch(v.url, out, progress)
                } else {
                    val pic = File(dir, "v.tmp")
                    val snd = File(dir, "a.tmp")
                    fetch(v.url, pic) { progress(it * 85 / 100) }
                    fetch(v.audioUrl, snd) { progress(85 + it * 13 / 100) }
                    mux(pic, snd, out)
                    pic.delete(); snd.delete()
                }
                val (w, h) = measure(out)
                log("saved ${w}x$h ${if (v.adaptive) v.codec else "ready"} ${out.length() / 1024}KB")
                return store(out, "$base.mp4", "video/mp4", w, h)
            } catch (e: Exception) {
                last = e
                log("option ${v.width}x${v.height} ${v.codec} failed: ${e.javaClass.simpleName} ${e.message?.take(80)}")
            }
        }
        throw last ?: IOException("no video")
    }

    private fun image(item: MediaItem, base: String, progress: (Int) -> Unit): Saved {
        val tmp = File(dir, "$base.img")
        fetch(item.imageUrl ?: throw IOException("no image"), tmp, progress)
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(tmp.path, o)
        val mime = o.outMimeType ?: throw IOException("not an image")
        val ext = when (mime) { "image/webp" -> "webp"; "image/heif", "image/heic" -> "heic"; "image/png" -> "png"; else -> "jpg" }
        log("saved image ${o.outWidth}x${o.outHeight} ${tmp.length() / 1024}KB")
        return store(tmp, "$base.$ext", mime, o.outWidth, o.outHeight)
    }

    private fun fetch(url: String, out: File, progress: (Int) -> Unit) {
        if (!isMediaHost(url)) throw IOException("unexpected host")
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.setRequestProperty("Referer", IG)
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            var done = 0L
            var shown = -1
            c.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != shown) { shown = p; progress(p) }
                        }
                    }
                }
            }
            if (done == 0L || (total > 0 && done != total)) throw IOException("incomplete file")
        } finally {
            c.disconnect()
        }
    }

    /** Puts the picture track and the sound track in one mp4 without touching their quality. */
    private fun mux(video: File, audio: File, out: File) {
        val ev = MediaExtractor()
        val ea = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ev.setDataSource(video.path)
            ea.setDataSource(audio.path)
            val fv = pick(ev, "video/")
            val fa = pick(ea, "audio/")
            val m = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val tv = m.addTrack(fv)
            val ta = m.addTrack(fa)
            m.start()
            val buf = ByteBuffer.allocateDirect(maxOf(size(fv), size(fa), 4 * 1024 * 1024))
            val info = MediaCodec.BufferInfo()
            while (true) {
                val a = ev.sampleTime
                val b = ea.sampleTime
                if (a < 0 && b < 0) break
                val fromVideo = b < 0 || (a in 0..b)
                val e = if (fromVideo) ev else ea
                buf.clear()
                val n = e.readSampleData(buf, 0)
                if (n < 0) break
                val key = e.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                info.set(0, n, e.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                m.writeSampleData(if (fromVideo) tv else ta, buf, info)
                e.advance()
            }
            m.stop()
        } finally {
            runCatching { muxer?.release() }
            ev.release()
            ea.release()
        }
    }

    private fun size(f: MediaFormat) =
        if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 0

    private fun pick(e: MediaExtractor, prefix: String): MediaFormat {
        for (i in 0 until e.trackCount) {
            val f = e.getTrackFormat(i)
            if (f.getString(MediaFormat.KEY_MIME).orEmpty().startsWith(prefix)) {
                e.selectTrack(i)
                return f
            }
        }
        throw IOException("no $prefix track")
    }

    private fun measure(f: File): Pair<Int, Int> {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(f.path)
            fun num(k: Int) = r.extractMetadata(k)?.toIntOrNull() ?: 0
            val w = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val h = num(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            if (w == 0 || h == 0 || num(MediaMetadataRetriever.METADATA_KEY_DURATION) == 0) throw IOException("unreadable video")
            return if (num(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 == 90) h to w else w to h
        } finally {
            r.release()
        }
    }

    private fun store(file: File, name: String, mime: String, w: Int, h: Int): Saved {
        val isVideo = mime.startsWith("video")
        val table = if (isVideo) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val folder = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
        val cr = ctx.contentResolver
        val uri = cr.insert(table, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/Installdawn")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("gallery refused the file")
        try {
            (cr.openOutputStream(uri) ?: throw IOException("gallery refused the file")).use { o -> file.inputStream().use { it.copyTo(o) } }
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            cr.delete(uri, null, null)
            throw e
        }
        file.delete()
        return Saved(uri, mime, w, h)
    }
}
