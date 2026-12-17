package com.michel.installdawn

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

private const val REQ_LOGIN = 7

class MainActivity : Activity() {
    private val night = Color.parseColor("#12182B")
    private val card = Color.parseColor("#1D2540")
    private val dawn = Color.parseColor("#FF9257")
    private val cream = Color.parseColor("#FFF1E3")
    private val mist = Color.parseColor("#A9B2CE")

    private lateinit var input: EditText
    private lateinit var go: TextView
    private lateinit var bar: ProgressBar
    private lateinit var status: TextView
    private lateinit var action: TextView
    private lateinit var results: LinearLayout
    private lateinit var account: TextView
    private lateinit var web: WebView
    private lateinit var extractor: Extractor

    private val worker = Executors.newSingleThreadExecutor()
    private val logLines = StringBuffer()
    private var busy = false
    private var retryAfterLogin = false

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        buildScreen()
        extractor = Extractor(web, ::log)
        if (b == null) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    override fun onResume() {
        super.onResume()
        refreshAccount()
    }

    override fun onDestroy() {
        extractor.cancel()
        web.destroy()
        worker.shutdown()
        super.onDestroy()
    }

    private fun handle(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        if (busy) { toast("في تنزيل شغّال، انطر ليخلص"); return }
        input.setText(text)
        start()
    }

    // ---------- download flow ----------

    private fun log(s: String) {
        Log.i("Installdawn", s)
        if (logLines.length < 6000) logLines.append(s).append('\n')
    }

    private fun start() {
        if (busy) return
        val link = parseLink(input.text.toString())
        if (link == null) {
            say("هيدا مش رابط إنستغرام لمنشور أو ريل أو ستوري.")
            return
        }
        logLines.setLength(0)
        log("v${packageManager.getPackageInfo(packageName, 0).versionName} Android ${Build.VERSION.RELEASE} ${Build.MODEL}")
        hideKeyboard()
        setBusy(true)
        say("عم افتح الرابط…")
        extractor.start(link) { set, fail ->
            if (set != null) save(set) else { setBusy(false); explain(fail ?: Fail.NOT_FOUND) }
        }
    }

    private fun save(set: MediaSet) {
        val n = set.items.size
        bar.isIndeterminate = false
        bar.progress = 0
        say(if (n == 1) "عم نزّل…" else "عم نزّل ١ من $n…")
        worker.execute {
            val result = runCatching {
                Downloader(applicationContext, ::log).download(set) { i, p ->
                    runOnUiThread {
                        bar.progress = (i * 100 + p) / n
                        say(if (n == 1) "عم نزّل… $p%" else "عم نزّل ${i + 1} من $n… $p%")
                    }
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                setBusy(false)
                result.onSuccess { files ->
                    show(files)
                    input.setText("")
                    if (files.size < n) {
                        say("نزل ${files.size} من $n. الباقي ما مشي.")
                        offer("انسخ تفاصيل الخطأ") { copyLog() }
                    } else say(if (n == 1) "نزل، وصار بالمعرض." else "نزلوا كلّهن ($n)، وصاروا بالمعرض.")
                }.onFailure {
                    log("download ${it.javaClass.simpleName} ${it.message?.take(120)}")
                    say("ما قدرت نزّل الملف. تأكّد من الإنترنت وجرّب مرّة تانية.")
                    offer("انسخ تفاصيل الخطأ") { copyLog() }
                }
            }
        }
    }

    private fun explain(f: Fail) {
        when (f) {
            Fail.NEED_LOGIN -> {
                say("إنستغرام طالب تسجيل دخول لهيدا الرابط. الستوري دايماً بدّها حساب، والمنشورات أوقات.")
                offer("سجّل دخول بحساب جانبي") { retryAfterLogin = true; askLogin() }
            }
            Fail.EXPIRED_LOGIN -> {
                say("انتهى تسجيل الدخول. لازم تدخل من جديد.")
                offer("سجّل دخول") { retryAfterLogin = true; askLogin() }
            }
            Fail.PRIVATE -> say("هيدا حساب خاص. التطبيق بينزّل من الحسابات العامة بس.")
            Fail.GONE -> { say("ما لقيت شي عَ هيدا الرابط. يمكن انمحى، أو خلص وقت الستوري."); offer("انسخ تفاصيل الخطأ") { copyLog() } }
            Fail.LIMIT -> say("إنستغرام وقّف الطلبات مؤقتاً. انطر شي ساعة وجرّب من جديد.")
            Fail.OFFLINE -> say("ما قدرت أوصل لإنستغرام. تأكّد من الإنترنت وجرّب مرّة تانية.")
            Fail.NOT_FOUND -> { say("ما قدرت أقرا هيدا الرابط. يمكن إنستغرام غيّر شي بنظامه."); offer("انسخ تفاصيل الخطأ") { copyLog() } }
        }
    }

    private fun copyLog() {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("log", logLines.toString()))
        toast("انتسخت. الصقها لكلود.")
    }

    // ---------- account ----------

    private fun askLogin() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("استعمل حساب جانبي")
            .setMessage("إنستغرام ممكن يقيّد الحساب اللي بينزّل كتير. ما تدخل بحساب شغلك أو صفحاتك.\n\nكلمة السر بتنكتب بصفحة إنستغرام نفسها، والتطبيق ما بيشوفها.")
            .setPositiveButton("كمّل") { _, _ ->
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(this, LoginActivity::class.java), REQ_LOGIN)
            }
            .setNegativeButton("إلغاء") { _, _ -> retryAfterLogin = false }
            .setOnCancelListener { retryAfterLogin = false }
            .show()
    }

    private fun askLogout() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("تسجيل خروج؟")
            .setMessage("بيطلع الحساب من هيدا التطبيق بس. تطبيق إنستغرام ما بيتأثّر.")
            .setPositiveButton("اطلع") { _, _ ->
                CookieManager.getInstance().removeAllCookies { refreshAccount() }
                CookieManager.getInstance().flush()
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code != REQ_LOGIN) return
        refreshAccount()
        val again = retryAfterLogin
        retryAfterLogin = false
        if (result == RESULT_OK && again && input.text.isNotBlank()) start()
    }

    private fun refreshAccount() {
        account.text = if (isLoggedIn()) "الحساب موصول · تسجيل خروج" else "تسجيل دخول (للستوري)"
    }

    // ---------- results ----------

    private fun show(files: List<Saved>) {
        for (f in files) {
            val video = f.mime.startsWith("video")
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = pill(card, 16)
                setPadding(dp(10), dp(10), dp(6), dp(10))
                setOnClickListener { open(f) }
            }
            val thumb = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = box(night, 10)
                clipToOutline = true
                contentDescription = if (video) "فيديو" else "صورة"
            }
            worker.execute {
                val bmp = runCatching { contentResolver.loadThumbnail(f.uri, Size(240, 240), null) }.getOrNull()
                runOnUiThread { bmp?.let(thumb::setImageBitmap) }
            }
            row.addView(thumb, LinearLayout.LayoutParams(dp(56), dp(56)))
            val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            words.addView(label(if (video) "فيديو" else "صورة", 16f, cream, true))
            words.addView(label("\u200E${f.width} × ${f.height}", 13f, mist))
            row.addView(words, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) })
            row.addView(label("شارك", 15f, dawn, true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(14), 0, dp(14), 0)
                background = pill(Color.TRANSPARENT, 12)
                setOnClickListener { share(f) }
            })
            results.addView(row, 0, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })
        }
    }

    private fun open(f: Saved) = launch(
        Intent(Intent.ACTION_VIEW).setDataAndType(f.uri, f.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    )

    private fun share(f: Saved) = launch(
        Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType(f.mime).putExtra(Intent.EXTRA_STREAM, f.uri)
                .apply { clipData = ClipData.newRawUri(null, f.uri) }
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), null
        )
    )

    private fun launch(i: Intent) {
        runCatching { startActivity(i) }.onFailure { toast("ما في تطبيق بيفتح هيدا الملف") }
    }

    // ---------- screen ----------

    private fun buildScreen() {
        val root = FrameLayout(this)
        // The browser page works behind the opaque screen.
        web = WebView(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS }
        root.addView(web, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(22), dp(36), dp(22), dp(28))
        }
        col.addView(label("Installdawn", 32f, cream, true))
        col.addView(label("ريلز، صور وستوري بأعلى جودة موجودة", 16f, mist), lp(top = 4))

        input = EditText(this).apply {
            hint = "الصق رابط إنستغرام هون"
            setHintTextColor(mist)
            setTextColor(cream)
            textSize = 16f
            background = box(card, 16)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> start(); true }
        }
        col.addView(input, lp(top = 28))

        val buttons = LinearLayout(this)
        go = button("نزّل", dawn, night).apply { setOnClickListener { start() } }
        val paste = button("الصق", card, cream).apply { setOnClickListener { paste() } }
        buttons.addView(go, LinearLayout.LayoutParams(0, dp(54), 2f))
        buttons.addView(paste, LinearLayout.LayoutParams(0, dp(54), 1f).apply { marginStart = dp(10) })
        col.addView(buttons, lp(top = 12))

        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(dawn)
            indeterminateTintList = ColorStateList.valueOf(dawn)
            visibility = View.GONE
        }
        col.addView(bar, lp(top = 18))
        status = label("أسرع طريقة: من إنستغرام اكبس مشاركة، واختار Installdawn.", 15f, mist).apply {
            setLineSpacing(0f, 1.2f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        col.addView(status, lp(top = 14))
        action = button("", card, dawn).apply { visibility = View.GONE }
        col.addView(action, LinearLayout.LayoutParams(MATCH_PARENT, dp(50)).apply { topMargin = dp(12) })

        results = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(results, lp(top = 10))

        account = label("", 15f, mist).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48)
            background = pill(Color.TRANSPARENT, 12)
            setOnClickListener { if (busy) return@setOnClickListener; if (isLoggedIn()) askLogout() else askLogin() }
        }
        col.addView(account, lp(top = 24))

        val scroll = ScrollView(this).apply {
            setBackgroundColor(night)
            isFillViewport = true
            isClickable = true
            addView(col)
        }
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        setContentView(root)
    }

    private fun setBusy(b: Boolean) {
        busy = b
        go.isEnabled = !b
        go.alpha = if (b) .45f else 1f
        bar.isIndeterminate = b
        bar.visibility = if (b) View.VISIBLE else View.GONE
        action.visibility = View.GONE
        val keep = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        if (b) window.addFlags(keep) else window.clearFlags(keep)
    }

    private fun say(s: String) {
        status.text = s
        status.setTextColor(cream)
    }

    private fun offer(text: String, run: () -> Unit) {
        action.text = text
        action.visibility = View.VISIBLE
        action.setOnClickListener { run() }
    }

    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) { toast("ما في شي منسوخ"); return }
        input.setText(text)
        input.setSelection(0)
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
    private fun lp(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }
    private fun box(c: Int, r: Int) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    private fun pill(c: Int, r: Int) =
        RippleDrawable(ColorStateList.valueOf(Color.argb(50, 255, 255, 255)), box(c, r), box(Color.WHITE, r))

    private fun label(s: String, sp: Float, c: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(c)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        textAlignment = View.TEXT_ALIGNMENT_VIEW_START
    }

    private fun button(s: String, bg: Int, fg: Int) = label(s, 17f, fg, true).apply {
        gravity = Gravity.CENTER
        textAlignment = View.TEXT_ALIGNMENT_CENTER
        background = pill(bg, 16)
    }
}
