package com.shilapi.xcertplay.update

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads a password-protected Lanzou file inside the app. Lanzou serves a file page whose
 * download link is assembled in JavaScript, a second page that exposes the link as
 * `vkjxld + hyggid (+ lanosso)`, and a CDN that answers with either a JavaScript verification
 * page or the raw file. A WebView loads these pages (executing their scripts), the final CDN
 * link is read out of the page, and the file is fetched with the cookies that page earned.
 * A head unit with no browser at all can then still update.
 */
internal class LanzouWebViewDownload(
    private val context: Context,
    private val onDone: (File?) -> Unit,
    private val onFallback: () -> Unit,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var dialog: AlertDialog? = null
    private var webView: WebView? = null
    private var progress: ProgressBar? = null
    private var status: TextView? = null
    private var phase = Phase.FILE_PAGE
    private var settled = false
    private var fnLinkChecks = 0
    private var challengeUrl: String? = null
    private var cookiePolls = 0
    private var challengeClicked = false
    private var challengeServed = false

    private enum class Phase { FILE_PAGE, TN_PAGE, FN_PAGE, CHALLENGE, DOWNLOADING }

    private val watchdog = Runnable { if (!settled) giveUp("页面加载超时") }

    private val cookiePoll = object : Runnable {
        override fun run() {
            if (settled || phase != Phase.CHALLENGE) return
            val url = challengeUrl ?: return
            val view = webView ?: return
            view.evaluateJavascript(
                "(function(){var a=document.querySelector('#go a');return JSON.stringify({" +
                    "down:typeof window.down_r==='function'," +
                    "link:(a&&a.href)?a.href:''," +
                    "pwd:!!document.querySelector('#pwd')});})()",
            ) { raw ->
                if (settled || phase != Phase.CHALLENGE) return@evaluateJavascript
                val state = runCatching { JSONObject(jsonText(raw)) }.getOrNull()
                val link = state?.optString("link").orEmpty()
                if (link.startsWith("http")) {
                    startDownload(link)
                    return@evaluateJavascript
                }
                if (state?.optBoolean("pwd") == true) {
                    giveUp("文件页需要提取密码")
                    return@evaluateJavascript
                }
                if (state?.optBoolean("down") == true) {
                    // The verification page posts its own sign when its button is clicked. Click it
                    // once, then poll for the resolved link the page swaps into #go.
                    if (!challengeClicked) {
                        challengeClicked = true
                        view.evaluateJavascript(
                            "(function(){try{window.down_r(1);return true;}catch(e){return false;}})()",
                        ) { }
                    }
                    cookiePolls++
                    if (cookiePolls >= MAX_COOKIE_POLLS) {
                        giveUp("下载地址验证失败")
                    } else {
                        handler.postDelayed(this, COOKIE_POLL_MILLIS)
                    }
                    return@evaluateJavascript
                }
                // No verification page was served: the CDN answered with the raw file, so there is
                // nothing to verify. Give the page a moment to finish before fetching it directly.
                if (challengeServed || cookiePolls >= DIRECT_SERVE_POLLS) {
                    startDownload(url)
                } else {
                    cookiePolls++
                    handler.postDelayed(this, COOKIE_POLL_MILLIS)
                }
            }
        }
    }

    fun start(pageUrl: String) {
        val webView = WebView(context).also { this.webView = it }
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        CookieManager.getInstance().removeAllCookies(null)
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                // The CDN verification page may reload itself, and the download runs outside the
                // WebView; neither may reset the phase from under the running step.
                if (phase == Phase.CHALLENGE || phase == Phase.DOWNLOADING) return
                phase = when {
                    url == null -> Phase.FILE_PAGE
                    url.contains("/fn?") -> Phase.FN_PAGE
                    url.contains("/tp/") -> Phase.TN_PAGE
                    else -> Phase.FILE_PAGE
                }
                status?.text = when (phase) {
                    Phase.FILE_PAGE -> "打开下载页面…"
                    Phase.TN_PAGE, Phase.FN_PAGE -> "解析下载地址…"
                    Phase.CHALLENGE -> "正在验证下载地址…"
                    Phase.DOWNLOADING -> "正在下载…"
                }
            }

            override fun onPageFinished(view: WebView, url: String?) {
                super.onPageFinished(view, url)
                if (settled) return
                when (phase) {
                    Phase.FILE_PAGE, Phase.TN_PAGE -> findDownloadEntry(view)
                    Phase.FN_PAGE -> findDownloadLink(view)
                    Phase.CHALLENGE -> {
                        challengeServed = true
                        handler.removeCallbacks(cookiePoll)
                        handler.postDelayed(cookiePoll, CHALLENGE_POLL_DELAY_MILLIS)
                    }
                    Phase.DOWNLOADING -> Unit
                }
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (!request.isForMainFrame) return
                if (phase == Phase.CHALLENGE || phase == Phase.DOWNLOADING) return
                giveUp("页面加载失败：${error.description}")
            }
        }
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        status = TextView(context).apply {
            text = "打开下载页面…"
            setPadding(0, 0, 0, 16)
        }
        column.addView(status)
        progress = ProgressBar(context).apply {
            isIndeterminate = true
            visibility = View.VISIBLE
        }
        column.addView(progress)
        webView.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
        )
        column.addView(webView)
        dialog = AlertDialog.Builder(context)
            .setTitle("更新下载")
            .setView(column)
            .setOnCancelListener { giveUp("已取消") }
            .show()
        webView.loadUrl(pageUrl)
        // The page chain has to finish inside this window or the driver gets the browser fallback.
        handler.postDelayed(watchdog, PAGE_TIMEOUT_MILLIS)
    }

    /** Reads the current page's download entry: embedded vars, /fn iframe, or the /tp page link. */
    private fun findDownloadEntry(view: WebView) {
        view.evaluateJavascript(
            "(function(){" +
                "var d=document.querySelector('#ddown');var t=(d&&d.href)?d.href:'';" +
                "if(!t){var as=document.querySelectorAll('a');for(var i=0;i<as.length;i++){" +
                "if(as[i].href&&as[i].href.indexOf('/tp/')>=0){t=as[i].href;break;}}}" +
                "var f=(document.querySelector('iframe')||{}).src||'';" +
                "var v=window.vkjxld||'',h=window.hyggid||'',l=(window.lanosso!==undefined)?window.lanosso:'';" +
                "return JSON.stringify({tp:t,fn:f,v:v,h:h,l:l,pwd:!!document.querySelector('#pwd')});})()",
        ) { raw ->
            if (settled) return@evaluateJavascript
            val page = runCatching { JSONObject(jsonText(raw)) }.getOrNull()
            if (page == null) {
                giveUp("页面解析失败")
                return@evaluateJavascript
            }
            val cdn = listOf(page.optString("v"), page.optString("h"), page.optString("l")).joinToString("")
            if (cdn.startsWith("http")) {
                beginChallenge(view, cdn)
                return@evaluateJavascript
            }
            val fn = page.optString("fn").takeIf { it.contains("/fn?") }
            if (fn != null) {
                phase = Phase.FN_PAGE
                view.loadUrl(absolute(fn))
                return@evaluateJavascript
            }
            val tp = page.optString("tp").takeIf { it.startsWith("http") && it.contains("/tp/") && !it.contains("/tp/#") }
            if (tp != null) {
                phase = Phase.TN_PAGE
                view.loadUrl(tp)
                return@evaluateJavascript
            }
            if (page.optBoolean("pwd")) {
                giveUp("文件页需要提取密码")
                return@evaluateJavascript
            }
            giveUp("页面没有下载链接")
        }
    }

    /** The /fn page's links point at the CDN; the first one carries the whole file. */
    private fun findDownloadLink(view: WebView) {
        readLinks(view) { links ->
            if (settled) return@readLinks
            if (links.isEmpty() && fnLinkChecks < MAX_FN_LINK_CHECKS) {
                // The page builds its links with an ajax call of its own; give it a moment.
                fnLinkChecks++
                handler.postDelayed({ if (!settled && phase == Phase.FN_PAGE) findDownloadLink(view) }, FN_LINK_DELAY_MILLIS)
                return@readLinks
            }
            val chosen = links.firstOrNull { it.contains("toolsdown") }
                ?: links.firstOrNull { it.startsWith("http") && !it.contains("lanzout.com/b") && !it.contains("images.bakstotre") }
                ?: links.firstOrNull { it.startsWith("http") }
            if (chosen == null) {
                giveUp("下载页面没有直链")
                return@readLinks
            }
            beginChallenge(view, chosen)
        }
    }

    private fun beginChallenge(view: WebView, url: String) {
        challengeUrl = url
        cookiePolls = 0
        challengeClicked = false
        challengeServed = false
        phase = Phase.CHALLENGE
        status?.text = "正在验证下载地址…"
        progress?.isIndeterminate = true
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(cookiePoll)
        handler.postDelayed(watchdog, CHALLENGE_TIMEOUT_MILLIS)
        view.loadUrl(url)
        handler.postDelayed(cookiePoll, COOKIE_POLL_MILLIS)
    }

    /** Fetches the CDN link with the cookie the page earned, into a cache file. */
    private fun startDownload(url: String) {
        if (settled) return
        phase = Phase.DOWNLOADING
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(cookiePoll)
        status?.text = "正在下载…"
        Thread({
            val file = download(url)
            handler.post {
                if (settled) return@post
                if (file != null) finishWith(file) else giveUp("下载失败，请重试")
            }
        }, "lanzou-download").start()
    }

    /** Every absolute link on the current page, delivered to [onLinks] on the UI thread. */
    private fun readLinks(view: WebView, onLinks: (List<String>) -> Unit) {
        view.evaluateJavascript(
            "JSON.stringify(Array.from(document.querySelectorAll('a')).map(function(a){return a.href}).filter(function(h){return h && h.indexOf('http') === 0}))",
        ) { result ->
            val raw = jsonText(result)
            val links = runCatching {
                val parsed = org.json.JSONArray(raw)
                (0 until parsed.length()).map { parsed.getString(it) }
            }.getOrDefault(emptyList())
            handler.post { onLinks(links) }
        }
    }

    /** Fetches [url] with the cookies the WebView earned, as a cache file. */
    private fun download(url: String): File? {
        val connection = URL(url).openConnection() as HttpURLConnection
        var result: File? = null
        try {
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = READ_TIMEOUT_MILLIS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36")
            connection.setRequestProperty("Referer", "https://wwbkz.lanzout.com/")
            // The CDN answers a bare client with its HTML verification page and serves the APK
            // directly only when the request looks like a browser locale request.
            connection.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            connection.setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8")
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let {
                connection.setRequestProperty("Cookie", it)
            }
            val statusCode = connection.responseCode
            if (statusCode in 200..299) {
                val total = connection.contentLengthLong.takeIf { it > 0 }
                val destination = File(context.cacheDir, "update/lanzou.apk").apply { parentFile?.mkdirs() }
                var written = 0L
                connection.inputStream.use { input ->
                    FileOutputStream(destination).use { output ->
                        val buffer = ByteArray(BUFFER_BYTES)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            written += read
                            if (total != null) {
                                val percent = (written * 100 / total).toInt()
                                handler.post {
                                    status?.text = "正在下载… $percent%"
                                    progress?.setIndeterminate(false)
                                }
                            }
                        }
                    }
                }
                if ((total == null || written == total) && looksLikeZip(destination)) {
                    result = destination
                } else {
                    destination.delete()
                }
            }
        } catch (_: Throwable) {
        } finally {
            connection.disconnect()
        }
        return result
    }

    private fun looksLikeZip(file: File): Boolean = runCatching {
        val header = ByteArray(4)
        FileInputStream(file).use { it.read(header) }
        header.contentEquals(byteArrayOf(0x50, 0x4B.toByte(), 0x03, 0x04))
    }.getOrDefault(false)

    private fun finishWith(file: File) {
        if (settled) return
        settled = true
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(cookiePoll)
        dialog?.dismiss()
        webView?.destroy()
        webView = null
        onDone(file)
    }

    private fun giveUp(message: String) {
        if (settled) return
        settled = true
        handler.removeCallbacks(watchdog)
        handler.removeCallbacks(cookiePoll)
        dialog?.dismiss()
        webView?.destroy()
        webView = null
        onFallback()
        android.util.Log.i("DiPlay-Update", "lanzou in-app download gave up: $message; falling back to the system browser")
    }

    private fun absolute(url: String): String =
        if (url.startsWith("/")) "https://wwbkz.lanzout.com$url" else url

    /**
     * evaluateJavascript delivers its result as a JSON value. A JS string (e.g. the output of
     * JSON.stringify) arrives as a JSON string literal with escaped quotes; decode it so the
     * embedded JSON text can be parsed. A direct object/array result is passed through as-is.
     */
    private fun jsonText(result: String?): String {
        val raw = result?.trim().orEmpty()
        if (raw.isEmpty() || raw == "null") return ""
        if (!raw.startsWith("\"")) return raw
        return runCatching { org.json.JSONTokener(raw).nextValue() as? String }.getOrNull().orEmpty()
    }

    private companion object {
        const val PAGE_TIMEOUT_MILLIS = 30_000L
        const val CHALLENGE_TIMEOUT_MILLIS = 20_000L
        const val COOKIE_POLL_MILLIS = 500L
        const val CHALLENGE_POLL_DELAY_MILLIS = 200L
        const val MAX_COOKIE_POLLS = 24
        const val DIRECT_SERVE_POLLS = 6
        const val FN_LINK_DELAY_MILLIS = 400L
        const val MAX_FN_LINK_CHECKS = 8
        const val CONNECT_TIMEOUT_MILLIS = 10_000
        const val READ_TIMEOUT_MILLIS = 60_000
        const val BUFFER_BYTES = 64 * 1024
    }
}
