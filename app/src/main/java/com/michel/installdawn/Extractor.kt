package com.michel.installdawn

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener

const val IG = "https://www.instagram.com/"

enum class Fail { NEED_LOGIN, EXPIRED_LOGIN, PRIVATE, GONE, LIMIT, OFFLINE, NOT_FOUND }

fun isLoggedIn(): Boolean = CookieManager.getInstance().getCookie(IG).orEmpty()
    .split(';').any { it.trim().startsWith("sessionid=") && it.trim().length > 12 }

/** Keeps a page inside the web: links that try to open other apps are ignored. */
open class WebOnlyClient : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        request.url.scheme != "https"
}

/**
 * Opens the link in a real browser page that sits behind the screen and reads the media list from it.
 * Must be used from the main thread.
 */
@SuppressLint("SetJavaScriptEnabled")
class Extractor(private val web: WebView, private val log: (String) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val script = web.context.assets.open("ig.js").bufferedReader().readText()
    private val mobileAgent = WebSettings.getDefaultUserAgent(web.context)
    private val desktopAgent: String = run {
        val chrome = Regex("""Chrome/[\d.]+""").find(mobileAgent)?.value ?: "Chrome/130.0.0.0"
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) $chrome Safari/537.36"
    }

    private var job = 0
    private var onDone: ((MediaSet?, Fail?) -> Unit)? = null
    private var pageFinished: (() -> Unit)? = null
    private var pageFailed = false

    init {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            blockNetworkImage = true
            mediaPlaybackRequiresUserGesture = true
        }
        web.webViewClient = object : WebOnlyClient() {
            override fun onPageFinished(view: WebView, url: String) {
                if (url.startsWith(IG)) pageFinished?.let { pageFinished = null; it() }
            }
            override fun onReceivedError(
                view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError
            ) {
                if (request.isForMainFrame) {
                    pageFailed = true
                    log("page error ${error.errorCode}")
                }
            }
        }
    }

    fun start(link: Link, done: (MediaSet?, Fail?) -> Unit) {
        job++
        onDone = done
        go(link, job)
    }

    fun cancel() {
        job++
        onDone = null
        pageFinished = null
        web.stopLoading()
    }

    private fun go(link: Link, j: Int) {
        val logged = isLoggedIn()
        log("${link.javaClass.simpleName} login=$logged")
        when (link) {
            is Link.Share -> openShare(link, j)
            is Link.Post -> if (logged) askApi(link, j) else scanPage(link, j, desktop = true)
            else -> if (logged) askApi(link, j) else finish(j, null, Fail.NEED_LOGIN)
        }
    }

    private fun load(url: String, desktop: Boolean) {
        pageFailed = false
        val agent = if (desktop) desktopAgent else mobileAgent
        if (web.settings.userAgentString != agent) web.settings.userAgentString = agent
        web.loadUrl(url)
    }

    /** Follows instagram.com/share/... to the post it stands for. */
    private fun openShare(link: Link.Share, j: Int) {
        load(link.url, desktop = !isLoggedIn())
        poll(j, 20_000, { pageFailed || (web.url?.let { parseLink(Uri.decode(it)) } ?: link) !is Link.Share }) { ok ->
            val real = web.url?.let { parseLink(it) }
            when {
                pageFailed -> finish(j, null, Fail.OFFLINE)
                ok && real != null -> go(real, j)
                web.url.orEmpty().contains("/accounts/login") -> finish(j, null, Fail.NEED_LOGIN)
                else -> finish(j, null, Fail.GONE)
            }
        }
    }

    /** Without an account: read the public page itself, first as a computer would see it, then as a phone. */
    private fun scanPage(link: Link.Post, j: Int, desktop: Boolean) {
        val code = link.code
        load("${IG}p/$code/", desktop)
        val until = System.currentTimeMillis() + 20_000
        fun next(why: String) {
            log("scan desktop=$desktop $why")
            when {
                pageFailed -> finish(j, null, Fail.OFFLINE)
                desktop -> scanPage(link, j, desktop = false)
                else -> finish(j, null, Fail.NEED_LOGIN)
            }
        }
        fun tick() {
            if (j != job) return
            if (pageFailed) return next("offline")
            val call = "JSON.stringify(IG.scan(${JSONObject.quote(code)},${JSONObject.quote(link.pk)}))"
            eval("(function(){$script\nreturn $call})()") { r ->
                if (j != job) return@eval
                when (r?.optString("state")) {
                    "ok" -> deliver(j, r.getJSONObject("data"))
                    "login" -> next("login page")
                    else -> if (System.currentTimeMillis() > until) next("nothing found, page=${r?.optString("path")}")
                    else main.postDelayed({ tick() }, 600)
                }
            }
        }
        main.postDelayed({ tick() }, 1200)
    }

    /** With an account: ask for exactly this item from inside an instagram.com page. */
    private fun askApi(link: Link, j: Int) {
        val call = when (link) {
            is Link.Post -> "IG.post(${JSONObject.quote(link.pk)})"
            is Link.Story -> "IG.story(${JSONObject.quote(link.user)},${link.id?.let(JSONObject::quote)},null)"
            is Link.Highlight -> "IG.story('',${link.itemId?.let(JSONObject::quote)},${JSONObject.quote(link.id)})"
            is Link.Share -> return
        }
        pageFinished = {
            if (j == job) {
                if (pageFailed) finish(j, null, Fail.OFFLINE)
                else {
                    web.evaluateJavascript("(function(){$script\n$call})()", null)
                    readApi(link, j, System.currentTimeMillis() + 30_000)
                }
            }
        }
        // A tiny page on the same site, so nothing else is loaded.
        load("${IG}robots.txt", desktop = false)
        main.postDelayed({ if (j == job && pageFinished != null) { pageFinished = null; finish(j, null, Fail.OFFLINE) } }, 25_000)
    }

    private fun readApi(link: Link, j: Int, until: Long) {
        if (j != job) return
        eval("JSON.stringify(window.__igdl||null)") { r ->
            if (j != job) return@eval
            when (r?.optString("state")) {
                "ok" -> deliver(j, r.getJSONObject("data"))
                "error" -> {
                    val code = r.optString("code")
                    log("api $code ${r.optString("info").take(80)}")
                    when (code) {
                        "login" -> finish(j, null, Fail.EXPIRED_LOGIN)
                        "limit" -> finish(j, null, Fail.LIMIT)
                        "gone" -> finish(j, null, Fail.GONE)
                        else -> if (link is Link.Post) scanPage(link, j, desktop = false) else finish(j, null, Fail.NOT_FOUND)
                    }
                }
                else -> if (System.currentTimeMillis() > until) finish(j, null, Fail.NOT_FOUND)
                else main.postDelayed({ readApi(link, j, until) }, 350)
            }
        }
    }

    private fun deliver(j: Int, data: JSONObject) {
        val set = runCatching { parseMediaSet(data) }.onFailure { log("parse ${it.message}") }.getOrNull()
        when {
            set == null || set.items.isEmpty() -> finish(j, null, Fail.NOT_FOUND)
            set.isPrivate -> finish(j, null, Fail.PRIVATE)
            else -> {
                set.items.forEachIndexed { i, m ->
                    log("item ${i + 1}: " + if (m.isVideo) m.videos.take(4).joinToString { v ->
                        "${v.width}x${v.height}${if (v.adaptive) " " + v.codec else " ready"}"
                    } else "image")
                }
                finish(j, set, null)
            }
        }
    }

    private fun finish(j: Int, set: MediaSet?, fail: Fail?) {
        if (j != job) return
        fail?.let { log("result $it") }
        val cb = onDone
        onDone = null
        pageFinished = null
        job++
        web.loadUrl("about:blank")
        cb?.invoke(set, fail)
    }

    private fun poll(j: Int, ms: Long, test: () -> Boolean, then: (Boolean) -> Unit) {
        val until = System.currentTimeMillis() + ms
        fun tick() {
            if (j != job) return
            when {
                test() -> then(true)
                System.currentTimeMillis() > until -> then(false)
                else -> main.postDelayed({ tick() }, 400)
            }
        }
        main.postDelayed({ tick() }, 800)
    }

    private fun eval(js: String, cb: (JSONObject?) -> Unit) {
        web.evaluateJavascript(js) { raw ->
            cb(runCatching { JSONObject(JSONTokener(raw).nextValue() as String) }.getOrNull())
        }
    }
}
