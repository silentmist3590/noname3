package com.lagradost

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
import java.io.ByteArrayInputStream
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

/**
 * Nguồn "Filemoon" = player.php (streamingnow.mov) tối ưu cho TV Box Android 7 RAM 1GB (v6):
 * - Phát hiện sớm Cloudflare Turnstile (challenges.cloudflare.com / Just a moment) để thoát nhanh sau 2–3 lần chạm thay vì kẹt 24 lần chạm.
 * - Thu gọn WebView chính (640x360) và giới hạn tối đa 2 popup siêu nhẹ (320x240), tiết kiệm ~9x bộ nhớ GPU/Compositor.
 * - Bật blockNetworkImage, loadsImagesAutomatically = false, LOAD_NO_CACHE, tắt JS Alert/Confirm.
 * - Giảm tổng timeout từ 300s xuống 75s và dọn sạch WebView (about:blank -> clearHistory -> removeAllViews -> destroy).
 */
object FilemoonSource {
    class Result(val servers: List<Pair<String, List<String>>>, val captcha: List<String>)

    val WANT = linkedMapOf(
        "88" to "vipstream-Y", "90" to "vipstream-F", "91" to "vipstream-R",
        "34" to "GDrive", "29" to "voe", "45" to "streamwish", "12" to "mixdrop"
    )

    private const val AD_WAIT_MS = 4500L
    private const val TOTAL_TIMEOUT_MS = 75_000L
    private const val MAX_POPUPS = 2

    private val AD_DOMAINS = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "popads.net", "onclickads.net",
        "propellerads.com", "popcash.net", "adsterra.com", "adcash.com", "rapidadexchange.com", "youradexchange.com",
        "adexchangerapid.com", "googletagmanager.com", "googletagservices.com", "crwdcntrl.net", "tynt.com",
        "mrktmtrcs.net", "dtscout.com", "onaudience.com", "histats.com", "luugy.com", "llvpn.com", "rtmark.net",
        "dvzcfqpdoaxtr.website", "adsco.re", "ntwkbc21.com", "ntwkbc42.com", "usrpubtrck.com", "cdn4ads.com",
        "bkkunbeurvocc.website", "enveulpwblred.space", "bdcdmyzacrjkh.space", "acscdn.com", "aclib.net",
        "createlouisville.org", "workdeadlinededicate.com", "protrafficinspector.com", "push-sdk.com", "portalfluently.com",
        "highrevenueformat.com"
    )
    private val SKIP_HOSTS = listOf(
        "streamingnow.mov", "multiembed.mov", "ghostplayer.store", "moviespro.top",
        "cloudflare", "gstatic", "googleapis", "google.com", "histats", "cloudfront", "facebook"
    )
    private val JUNK = Regex("""\\.(css|png|jpe?g|gif|svg|ico|woff2?|ttf|webp)(\\?|$)""", RegexOption.IGNORE_CASE)
    private val STREAM = Regex("""\\.m3u8|\\.mpd|\\.mp4(\\?|$)|master\\.txt""", RegexOption.IGNORE_CASE)

    private fun wrapper(src: String) =
        "<!doctype html><html><body style=\"margin:0;background:#000\">" +
            "<iframe id=\"f\" src=\"" + src.replace("\"", "&quot;") + "\" allow=\"autoplay; fullscreen; encrypted-media\" allowfullscreen " +
            "style=\"position:fixed;left:0;top:0;width:100vw;height:100vh;border:0\"></iframe></body></html>"

    private fun destroySafely(wv: WebView?) {
        if (wv == null) return
        try {
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearHistory()
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    suspend fun run(playerUrl: String, ua: String?): Result? {
        return suspendCoroutine { cont ->
            val handler = Handler(Looper.getMainLooper())
            handler.post {
                val act = CommonActivity.activity
                val ctx: Context? = act ?: MoviesProClipboardLogger.appContext()
                if (ctx == null) {
                    MoviesProClipboardLogger.stage("Filemoon", "Không có Context để khởi tạo WebView")
                    cont.resume(null)
                    return@post
                }
                try {
                    val w = 640
                    val h = 360
                    val wv = WebView(ctx)
                    var finished = false
                    var stage = 1
                    var stage2Started = false
                    val turnstileHits = AtomicInteger(0)
                    val collected = ArrayList<String>()
                    val capture = ArrayList<String>()
                    val popups = ArrayList<WebView>()
                    val servers = ArrayList<Pair<String, List<String>>>()
                    val captcha = ArrayList<String>()

                    fun finish(res: Result?) {
                        if (finished) return
                        finished = true
                        handler.removeCallbacksAndMessages(null)
                        popups.toList().forEach { p -> destroySafely(p) }
                        popups.clear()
                        destroySafely(wv)
                        cont.resume(res)
                    }

                    wv.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        blockNetworkImage = true
                        loadsImagesAutomatically = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        databaseEnabled = false
                        setSupportZoom(false)
                        mediaPlaybackRequiresUserGesture = false
                        javaScriptCanOpenWindowsAutomatically = true
                        setSupportMultipleWindows(true)
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    }
                    // Giữ nguyên WebView UA mặc định để tránh lệch client-hints khiến Turnstile từ chối

                    fun sendTouch(x: Float, y: Float) {
                        try {
                            val t = SystemClock.uptimeMillis()
                            val d = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)
                            val u = MotionEvent.obtain(t, t + 60, MotionEvent.ACTION_UP, x, y, 0)
                            wv.dispatchTouchEvent(d)
                            wv.dispatchTouchEvent(u)
                            d.recycle()
                            u.recycle()
                        } catch (_: Throwable) {
                        }
                    }

                    wv.webChromeClient = object : WebChromeClient() {
                        override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel(); return true
                        }

                        override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                            result?.cancel(); return true
                        }

                        override fun onJsPrompt(view: WebView?, url: String?, message: String?, defaultValue: String?, result: android.webkit.JsPromptResult?): Boolean {
                            result?.cancel(); return true
                        }

                        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message?): Boolean {
                            if (finished || popups.size >= MAX_POPUPS) return false
                            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                            return try {
                                val pw = WebView(ctx)
                                pw.settings.apply {
                                    javaScriptEnabled = true
                                    domStorageEnabled = true
                                    blockNetworkImage = true
                                    loadsImagesAutomatically = false
                                    cacheMode = WebSettings.LOAD_NO_CACHE
                                    databaseEnabled = false
                                }
                                pw.webViewClient = object : WebViewClient() {
                                    override fun shouldInterceptRequest(v: WebView?, r: WebResourceRequest?): WebResourceResponse? {
                                        val u = r?.url?.toString() ?: return null
                                        if (AD_DOMAINS.any { u.contains(it, true) } || JUNK.containsMatchIn(u)) {
                                            return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                                        }
                                        return null
                                    }
                                }
                                pw.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.EXACTLY))
                                pw.layout(0, 0, 320, 240)
                                transport.webView = pw
                                resultMsg.sendToTarget()
                                popups.add(pw)
                                MoviesProClipboardLogger.stage("Popup", "mở popup nhẹ 320x240, đóng sau ${AD_WAIT_MS / 1000}s")
                                handler.postDelayed({
                                    destroySafely(pw)
                                    popups.remove(pw)
                                }, AD_WAIT_MS)
                                true
                            } catch (_: Throwable) {
                                false
                            }
                        }
                    }

                    wv.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                            return request?.isForMainFrame == true
                        }

                        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                            val u = request?.url?.toString() ?: return null
                            if (u.contains("challenges.cloudflare.com", true) || u.contains("/cdn-cgi/challenge-platform", true)) {
                                turnstileHits.incrementAndGet()
                            }
                            if (AD_DOMAINS.any { u.contains(it, true) }) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            if (u.contains("playvideo.php") && stage == 1) {
                                var first = false
                                synchronized(collected) {
                                    if (!collected.contains(u)) {
                                        collected.add(u)
                                        first = collected.size == 1
                                    }
                                }
                                if (first && !stage2Started) {
                                    stage2Started = true
                                    handler.postDelayed({ startStage2() }, 3500L)
                                }
                            }
                            if (STREAM.containsMatchIn(u) || !JUNK.containsMatchIn(u)) {
                                synchronized(capture) { if (capture.size < 400) capture.add(u.take(360)) }
                            }
                            if (JUNK.containsMatchIn(u) && !STREAM.containsMatchIn(u)) {
                                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                            }
                            return null
                        }
                    }

                    val queue = ArrayList<Pair<String, String>>()
                    var qi = 0
                    var rl = 0
                    fun inspect(cb: (String) -> Unit) {
                        wv.evaluateJavascript(
                            "(function(){var f=document.getElementById('f');if(!f)return 'noframe';try{var d=f.contentDocument;var h=d.documentElement.innerHTML;" +
                                "var ts=/cf-turnstile|Performing security verification|Just a moment|Verify you are human|challenges\.cloudflare\.com/i.test(h);" +
                                "var cap=/captcha-holder|captcha_answer|Select all images|Verification/i.test(h);var r=[];" +
                                "d.querySelectorAll('iframe,video,source').forEach(function(e){if(e.src)r.push(e.src)});" +
                                "var rl=/Error 1015|rate limited/i.test(h);return (rl?'RATELIMIT':(ts?'TURNSTILE':(cap?'CAPTCHA':'OK')))+'|'+r.join(' ')}catch(e){return 'ERR '+e}})()"
                        ) { raw ->
                            cb(try { org.json.JSONArray("[" + (raw ?: "\"\"") + "]").optString(0) } catch (_: Throwable) { raw ?: "" })
                        }
                    }

                    fun step() {
                        if (finished) return
                        if (qi >= queue.size) {
                            if (captcha.isNotEmpty()) {
                                val msg = "Server cần captcha (bỏ qua): " + captcha.joinToString(", ")
                                MoviesProClipboardLogger.stage("Captcha", msg)
                                if (act is Activity) {
                                    runCatching { Toast.makeText(act, msg, Toast.LENGTH_SHORT).show() }
                                }
                            }
                            finish(Result(servers.toList(), captcha.toList()))
                            return
                        }
                        val (nm, url) = queue[qi]
                        val mark = synchronized(capture) { capture.size }
                        wv.loadDataWithBaseURL("https://streamingnow.mov/", wrapper(url), "text/html", "utf-8", null)
                        handler.postDelayed({
                            val got = synchronized(capture) { capture.drop(mark).toList() }
                            val useful = got.filter { x ->
                                SKIP_HOSTS.none { x.contains(it, true) } &&
                                    AD_DOMAINS.none { x.contains(it, true) } &&
                                    (!JUNK.containsMatchIn(x) || STREAM.containsMatchIn(x))
                            }.distinct()
                            inspect { t ->
                                val head = t.substringBefore("|")
                                val inner = t.substringAfter("|", "").split(" ").filter {
                                    it.startsWith("http") && AD_DOMAINS.none { a -> it.contains(a, true) }
                                }
                                val all = (inner + useful).distinct()
                                when {
                                    head == "RATELIMIT" && rl < 2 -> {
                                        rl++
                                        MoviesProClipboardLogger.stage("Server $nm", "RATE LIMIT 1015, chờ 12s thử lại ($rl/2)")
                                        handler.postDelayed({ step() }, 12_000L)
                                        return@inspect
                                    }
                                    head == "RATELIMIT" -> {
                                        rl = 0
                                        MoviesProClipboardLogger.stage("Server $nm", "RATE LIMIT - bỏ qua")
                                    }
                                    head == "TURNSTILE" -> {
                                        captcha.add("$nm (Turnstile)")
                                        MoviesProClipboardLogger.stage("Server $nm", "TURNSTILE - bỏ qua")
                                    }
                                    head == "CAPTCHA" -> {
                                        captcha.add(nm)
                                        MoviesProClipboardLogger.stage("Server $nm", "CAPTCHA - bỏ qua")
                                    }
                                    else -> {
                                        servers.add(nm to all)
                                        MoviesProClipboardLogger.stage("Server $nm", "[$head] " + all.take(8).joinToString(" | ").ifEmpty { "(không có link)" })
                                    }
                                }
                                qi++
                                handler.postDelayed({ step() }, 2000L)
                            }
                        }, 5500L)
                    }

                    fun startStage2Impl() {
                        stage = 2
                        val urls = synchronized(collected) { collected.toList() }
                        MoviesProClipboardLogger.stage("Playvideo", "thu được ${urls.size} URL")
                        for ((sid, nm) in WANT) {
                            val u = urls.firstOrNull { Regex("server_id=$sid(&|$)").containsMatchIn(it) }
                            if (u != null) queue.add(nm to u)
                        }
                        if (queue.isEmpty()) finish(Result(emptyList(), emptyList())) else step()
                    }
                    startStage2Hook = { startStage2Impl() }

                    var taps = 0
                    val spots = listOf(0.5f to 0.5f, 0.5f to 0.56f, 0.5f to 0.44f)
                    fun tap() {
                        if (finished || stage != 1 || stage2Started) return
                        if (turnstileHits.get() >= 2 && taps >= 2 && synchronized(collected) { collected.isEmpty() }) {
                            MoviesProClipboardLogger.stage("Filemoon", "Cloudflare Turnstile chặn player.php — thoát nhanh sau $taps lần chạm")
                            finish(Result(emptyList(), listOf("Cloudflare Turnstile")))
                            return
                        }
                        if (taps == 3) {
                            inspect { t ->
                                if (t.startsWith("TURNSTILE") && !finished && stage == 1 && !stage2Started && synchronized(collected) { collected.isEmpty() }) {
                                    MoviesProClipboardLogger.stage("Filemoon", "Phát hiện Cloudflare Turnstile trong iframe — thoát nhanh")
                                    finish(Result(emptyList(), listOf("Cloudflare Turnstile")))
                                }
                            }
                        }
                        if (taps >= 24) {
                            MoviesProClipboardLogger.stage("Tap", "hết 24 lần chạm mà chưa có playvideo.php")
                            finish(Result(emptyList(), emptyList()))
                            return
                        }
                        if (popups.isEmpty()) {
                            val (fx, fy) = spots[taps % spots.size]
                            taps++
                            sendTouch(w * fx, h * fy)
                        }
                        handler.postDelayed({ tap() }, 1800L)
                    }

                    wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
                    wv.layout(0, 0, w, h)
                    wv.translationX = -4000f
                    try {
                        act?.addContentView(wv, ViewGroup.LayoutParams(w, h))
                    } catch (_: Throwable) {
                    }

                    handler.postDelayed({ finish(Result(servers.toList(), captcha.toList())) }, TOTAL_TIMEOUT_MS)
                    MoviesProClipboardLogger.stage("Filemoon", "nhúng player 640x360: $playerUrl")
                    wv.loadDataWithBaseURL("https://moviespro.top/", wrapper(playerUrl), "text/html", "utf-8", null)
                    handler.postDelayed({ tap() }, 3500L)
                } catch (e: Throwable) {
                    MoviesProClipboardLogger.stage("Filemoon Exception", e.stackTraceToString().take(600))
                    cont.resume(null)
                }
            }
        }
    }

    private var startStage2Hook: (() -> Unit)? = null
    private fun startStage2() { startStage2Hook?.invoke() }
}
