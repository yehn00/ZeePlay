package com.shilapi.xcertplay

import android.app.Activity
import android.app.Dialog
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.annotation.Keep
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.lang.ref.WeakReference
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Pure URL validator for [ZeekrLanCinema] (zero Android imports). */
object LanCinemaUrlValidator {
    const val MAX_URL_LENGTH = 1024

    data class Result(val valid: Boolean, val normalizedUrl: String?, val reason: String?)

    fun validate(raw: String?): Result {
        val candidate = raw?.trim().orEmpty()
        if (candidate.isEmpty()) return Result(false, null, "URL 不能为空")
        if (candidate.length > MAX_URL_LENGTH) return Result(false, null, "URL 长度超过 $MAX_URL_LENGTH 字符")
        if (candidate.any { it.code < 0x20 || it.code == 0x7F }) return Result(false, null, "URL 包含非法控制字符")

        val uri = try {
            URI(candidate)
        } catch (_: Exception) {
            return Result(false, null, "URL 格式不正确")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            return Result(false, null, "仅支持 http:// 或 https:// 链接")
        }
        val rawHost = uri.host?.trim()?.lowercase(Locale.ROOT)
            ?: return Result(false, null, "URL 缺少主机地址")
        val host = rawHost.removePrefix("[").removeSuffix("]")
        if (isDisallowedHost(host)) {
            return Result(false, null, "不允许访问本机回环地址")
        }
        return Result(true, candidate, null)
    }

    private fun isDisallowedHost(host: String): Boolean {
        if (host.isEmpty()) return true
        if (host == "localhost" || host.endsWith(".localhost")) return true
        if (host == "0.0.0.0" || host == "::" || host == "::1" || host == "0:0:0:0:0:0:0:1") return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val first = parts[0].toInt()
            if (first == 127 || first == 0) return true
        }
        return false
    }
}

/**
 * Pure, unit-testable LAN endpoint selector for [ZeekrLanCinema] (zero Android imports).
 *
 * Mirrors proven `zkplay` `CinemaMdnsAdvertiser` interface filtering and ranking rules so
 * hotspot/Wi-Fi addresses are preferred over cellular, VPN, tunnel, or benchmark ranges.
 */
object LanEndpointSelector {
    data class Endpoint(val interfaceName: String, val ip: String, val score: Int)

    private val EXCLUDED_PREFIXES = listOf(
        "tun", "tap", "rmnet", "ccmni", "veth", "docker", "lxc", "dummy",
        "usb", "ncm", "rndis", "lo", "p2p", "vlan", "macvlan", "br", "bridge",
        "virbr", "can", "vcan", "sit", "gre", "ip_vti", "ifb", "qmi", "wwan",
        "ppp", "ipsec",
    )

    fun isExcludedInterfaceName(rawName: String): Boolean {
        val name = rawName.trim().lowercase(Locale.ROOT)
        if (name.isEmpty()) return true
        return EXCLUDED_PREFIXES.any { name.startsWith(it) }
    }

    fun isInternalBenchmarkIpv4(ip: String): Boolean {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return true
        val octets = parts.map { it.toIntOrNull() ?: return true }
        if (octets.any { it !in 0..255 }) return true
        val a = octets[0]
        val b = octets[1]
        if (a == 198 && (b == 18 || b == 19)) return true
        if (a == 127) return true
        if (a == 169 && b == 254) return true
        return false
    }

    fun scoreInterfaceName(rawName: String): Int {
        val name = rawName.trim().lowercase(Locale.ROOT)
        return when {
            name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 105
            name.startsWith("wlan") || name.startsWith("wifi") -> 100
            name.startsWith("eth") -> 60
            else -> 30
        }
    }

    fun selectAll(candidates: List<Pair<String, String>>): List<Endpoint> {
        val bestByIp = LinkedHashMap<String, Endpoint>()
        for ((rawName, rawIp) in candidates) {
            val iface = rawName.trim()
            val ip = rawIp.trim()
            if (isExcludedInterfaceName(iface)) continue
            if (isInternalBenchmarkIpv4(ip)) continue
            val bonus = if (ip.startsWith("192.168.")) 5 else 0
            val score = scoreInterfaceName(iface) + bonus
            val ep = Endpoint(iface, ip, score)
            val prev = bestByIp[ip]
            if (prev == null || ep.score > prev.score || (ep.score == prev.score && ep.interfaceName < prev.interfaceName)) {
                bestByIp[ip] = ep
            }
        }
        return bestByIp.values.sortedWith(
            compareByDescending<Endpoint> { it.score }
                .thenBy { it.interfaceName }
                .thenBy { it.ip },
        )
    }
}

/**
 * Lightweight, zero-conflict local LAN cinema player (Zeekr edition).
 *
 * Uses isolated port `18080` so CarPlay ports (5000/7000/7100/etc.) are untouched.
 * Serves a mobile-friendly HTML page where a phone on the same Wi-Fi/hotspot can send
 * a validated MP4/HLS video URL, played either in a main-screen dialog or on a secondary
 * display via [Presentation].
 */
@Keep
object ZeekrLanCinema {
    const val DEFAULT_PORT = 18080
    private const val PREFS_NAME = "zeekr_ext_lan_cinema"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_LAST_URL = "last_url"
    private const val MAX_REQUEST_BYTES = 8 * 1024
    private const val SOCKET_READ_TIMEOUT_MS = 3_000

    private val mainHandler = Handler(Looper.getMainLooper())
    private val serverRunning = AtomicBoolean(false)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var requestPool: ExecutorService? = null
    @Volatile private var activeUrl: String? = null
    @Volatile private var selectedDisplayId: Int = Display.DEFAULT_DISPLAY

    private var playerDialogRef: WeakReference<Dialog>? = null
    private var presentationRef: WeakReference<CinemaPresentation>? = null
    private var activeVideoViewRef: WeakReference<VideoView>? = null
    private var hostActivityRef: WeakReference<Activity>? = null
    private var onStateChanged: ((String) -> Unit)? = null

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, value: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, value).apply()
        if (!value) stop()
    }

    fun stop() {
        serverRunning.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread = null
        runCatching { requestPool?.shutdownNow() }
        requestPool = null
        mainHandler.post {
            stopPlaybackInternal()
            onStateChanged?.invoke("局域网服务已停止")
        }
    }

    fun showDialog(activity: Activity) {
        if (activity.isFinishing || activity.isDestroyed) return
        hostActivityRef = WeakReference(activity)

        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }

        val dialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.parseColor("#8A050608"))
            setOnClickListener { dialog.dismiss() }
        }
        val screenW = activity.resources.displayMetrics.widthPixels
        val panelW = minOf(dp(680), (screenW - dp(32)).coerceAtLeast(dp(320)))
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(18))
            background = rect(dpf(24f), Color.parseColor("#EB17181B"), Color.parseColor("#1FFFFFFF"), dp(1))
            elevation = dpf(18f)
            isClickable = true
        }

        val statusTv = TextView(activity).apply {
            text = "正在启动局域网投片服务（端口 $DEFAULT_PORT）…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#99FFFFFF"))
        }
        onStateChanged = { msg -> statusTv.text = msg }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(TextView(activity).apply {
                text = "局域网影院"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(Color.parseColor("#F5F5F7"))
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillButton(activity, "停止播放", active = false, dp = dp, dpf = dpf) {
                stopPlaybackInternal()
                statusTv.text = "已停止播放，服务继续监听"
            }, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(8) })
            addView(pillButton(activity, "关闭", active = false, dp = dp, dpf = dpf) {
                dialog.dismiss()
            })
        }
        panel.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        panel.addView(View(activity).apply { setBackgroundColor(Color.parseColor("#12FFFFFF")) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { bottomMargin = dp(14) })

        val endpoints = listLanEndpoints()
        var selectedEndpoint: LanEndpointSelector.Endpoint? = endpoints.firstOrNull()
        var serverStarted = false

        // Body row: QR on left, controls on right
        val bodyRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val qrSize = dp(164)
        val qrBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
            background = rect(dpf(14f), Color.parseColor("#12FFFFFF"), Color.parseColor("#14FFFFFF"), dp(1))
        }
        val qrImage = ImageView(activity).apply {
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val qrEmptyTv = TextView(activity).apply {
            text = "请先连接\n手机热点\n或 Wi-Fi"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#73FFFFFF"))
        }
        val qrCaptionTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#80FFFFFF"))
        }
        qrBox.addView(qrImage, LinearLayout.LayoutParams(qrSize, qrSize).apply { bottomMargin = dp(8) })
        qrBox.addView(qrEmptyTv, LinearLayout.LayoutParams(qrSize, qrSize).apply { bottomMargin = dp(8) })
        qrBox.addView(qrCaptionTv)
        bodyRow.addView(qrBox, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(16) })

        val rightCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val urlTv = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#EDEDEF"))
            setTextIsSelectable(true)
        }
        rightCol.addView(urlTv, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })

        val ipRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val ipScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(ipRow)
        }
        if (endpoints.size > 1) {
            rightCol.addView(ipScroll, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }

        fun formatEndpointLabel(ep: LanEndpointSelector.Endpoint): String =
            "${ep.interfaceName} · http://${ep.ip}:$DEFAULT_PORT/"

        fun renderSelectedEndpoint() {
            val ep = selectedEndpoint
            val portalUrl = ep?.let { "http://${it.ip}:$DEFAULT_PORT/" }
            val qrBitmap = portalUrl?.let { url -> runCatching { QrCodeRenderer.render(url, qrSize) }.getOrNull() }
            if (qrBitmap != null) {
                qrImage.setImageDrawable(BitmapDrawable(activity.resources, qrBitmap).apply {
                    setFilterBitmap(false)
                    setAntiAlias(false)
                })
                qrImage.visibility = View.VISIBLE
                qrEmptyTv.visibility = View.GONE
            } else {
                qrImage.setImageDrawable(null)
                qrImage.visibility = View.GONE
                qrEmptyTv.visibility = View.VISIBLE
            }
            qrCaptionTv.text = if (portalUrl != null) "手机扫码打开" else "未检测到局域网 IP"
            urlTv.text = if (ep != null) {
                "访问地址：${formatEndpointLabel(ep)}"
            } else {
                "访问地址：待接入同一局域网（端口 $DEFAULT_PORT）"
            }
            if (serverStarted) {
                statusTv.text = if (ep != null) {
                    "监听中：${formatEndpointLabel(ep)}"
                } else {
                    "服务已在端口 $DEFAULT_PORT 启动，连接同一 Wi-Fi 后访问"
                }
            }
            if (endpoints.size > 1) {
                ipRow.removeAllViews()
                endpoints.forEachIndexed { idx, candidate ->
                    val active = candidate.ip == ep?.ip && candidate.interfaceName == ep.interfaceName
                    ipRow.addView(pillButton(
                        activity,
                        "${candidate.interfaceName} · ${candidate.ip}",
                        active = active,
                        dp = dp,
                        dpf = dpf,
                    ) {
                        selectedEndpoint = candidate
                        renderSelectedEndpoint()
                    }, LinearLayout.LayoutParams(-2, -2).apply {
                        if (idx < endpoints.lastIndex) marginEnd = dp(6)
                    })
                }
            }
        }
        renderSelectedEndpoint()

        rightCol.addView(TextView(activity).apply {
            text = "播放屏幕"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#73FFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })

        val displayRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val displayOptions = listDisplayChoices(activity)
        if (displayOptions.none { it.first == selectedDisplayId }) {
            selectedDisplayId = Display.DEFAULT_DISPLAY
        }
        fun renderDisplayChoices() {
            displayRow.removeAllViews()
            displayOptions.forEachIndexed { idx, (id, label) ->
                val active = id == selectedDisplayId
                displayRow.addView(pillButton(activity, label, active, dp, dpf) {
                    selectedDisplayId = id
                    renderDisplayChoices()
                }, LinearLayout.LayoutParams(-2, -2).apply {
                    if (idx < displayOptions.lastIndex) marginEnd = dp(8)
                })
            }
        }
        renderDisplayChoices()
        rightCol.addView(displayRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val urlInput = EditText(activity).apply {
            hint = "也可直接粘贴 MP4 / HLS (m3u8) 链接"
            setText(prefs(activity).getString(KEY_LAST_URL, "").orEmpty())
            setHintTextColor(Color.parseColor("#59FFFFFF"))
            setTextColor(Color.parseColor("#EDEDEF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setSingleLine(true)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = rect(dpf(12f), Color.parseColor("#12FFFFFF"), Color.parseColor("#14FFFFFF"), dp(1))
        }
        rightCol.addView(urlInput, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        rightCol.addView(pillButton(activity, "立即播放", active = true, dp = dp, dpf = dpf) {
            val res = LanCinemaUrlValidator.validate(urlInput.text?.toString())
            if (!res.valid || res.normalizedUrl == null) {
                Toast.makeText(activity, res.reason ?: "无效链接", Toast.LENGTH_SHORT).show()
                return@pillButton
            }
            prefs(activity).edit().putString(KEY_LAST_URL, res.normalizedUrl).apply()
            startPlayback(activity, res.normalizedUrl, selectedDisplayId)
        }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(10) })
        rightCol.addView(statusTv, LinearLayout.LayoutParams(-1, -2))
        bodyRow.addView(rightCol, LinearLayout.LayoutParams(0, -2, 1f))
        panel.addView(bodyRow, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })

        panel.addView(TextView(activity).apply {
            text = "使用独立端口 $DEFAULT_PORT，不影响 CarPlay 端口；关闭弹窗将自动停止服务与播放"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.parseColor("#4DFFFFFF"))
        }, LinearLayout.LayoutParams(-1, -2))

        val startResult = startServer(activity.applicationContext, DEFAULT_PORT)
        startResult.fold(
            onSuccess = {
                serverStarted = true
                renderSelectedEndpoint()
            },
            onFailure = {
                statusTv.text = "端口 $DEFAULT_PORT 启动失败：${it.message ?: it.javaClass.simpleName}"
            },
        )

        dialog.setOnDismissListener {
            onStateChanged = null
            stop()
            hostActivityRef = null
        }

        root.addView(panel, FrameLayout.LayoutParams(panelW, -2).apply { gravity = Gravity.CENTER })
        dialog.setContentView(root, ViewGroup.LayoutParams(-1, -1))
        dialog.show()
    }

    private fun listDisplayChoices(context: Context): List<Pair<Int, String>> {
        val list = mutableListOf(Display.DEFAULT_DISPLAY to "主屏弹窗")
        runCatching {
            val dm = context.applicationContext.getSystemService(DisplayManager::class.java) ?: return@runCatching
            dm.displays
                .filter { it.displayId != Display.DEFAULT_DISPLAY && it.isValid }
                .sortedBy { it.displayId }
                .forEach { d ->
                    val mode = runCatching { d.mode }.getOrNull()
                    val res = if (mode != null && mode.physicalWidth > 0) "${mode.physicalWidth}×${mode.physicalHeight}" else ""
                    list += d.displayId to "D${d.displayId} $res".trim()
                }
        }
        return list
    }

    private fun startServer(appContext: Context, port: Int): Result<Unit> {
        if (serverRunning.get()) return Result.success(Unit)
        return runCatching {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", port), 8)
                soTimeout = 1_000
            }
            val pool = Executors.newFixedThreadPool(4) { r ->
                Thread(r, "zeekr-lan-cinema-req").apply { isDaemon = true }
            }
            serverSocket = socket
            requestPool = pool
            serverRunning.set(true)
            acceptThread = Thread({
                while (serverRunning.get()) {
                    try {
                        val client = socket.accept()
                        if (!serverRunning.get()) {
                            runCatching { client.close() }
                            break
                        }
                        pool.execute { handleClient(appContext, client) }
                    } catch (_: SocketTimeoutException) {
                        // Periodic poll for shutdown flag.
                    } catch (_: Throwable) {
                        break
                    }
                }
            }, "zeekr-lan-cinema-accept").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(appContext: Context, socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = SOCKET_READ_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val requestData = readBoundedHttpRequest(input) ?: return
                val headerEnd = requestData.indexOf("\r\n\r\n")
                val headerText = if (headerEnd >= 0) requestData.substring(0, headerEnd) else requestData
                val body = if (headerEnd >= 0) requestData.substring(headerEnd + 4) else ""
                val firstLine = headerText.lineSequence().firstOrNull().orEmpty()
                val parts = firstLine.split(' ')
                if (parts.size < 2) {
                    writeResponse(client, "400 Bad Request", "application/json", """{"ok":false,"error":"bad request"}""")
                    return
                }
                val method = parts[0].uppercase(Locale.ROOT)
                val target = parts[1]
                val qIdx = target.indexOf('?')
                val path = if (qIdx >= 0) target.substring(0, qIdx) else target
                val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""

                when {
                    method == "GET" && (path == "/" || path == "/index.html") -> {
                        writeResponse(client, "200 OK", "text/html; charset=utf-8", portalHtml())
                    }
                    method == "GET" && path == "/status" -> {
                        val safeUrl = jsonEscape(activeUrl.orEmpty())
                        writeResponse(client, "200 OK", "application/json", """{"ok":true,"playing":${activeUrl != null},"url":"$safeUrl"}""")
                    }
                    method == "POST" && path == "/stop" -> {
                        mainHandler.post {
                            stopPlaybackInternal()
                            onStateChanged?.invoke("手机端已停止播放")
                        }
                        writeResponse(client, "200 OK", "application/json", """{"ok":true}""")
                    }
                    method == "POST" && path == "/play" -> {
                        val rawUrl = extractParam(query, "url") ?: extractParam(body, "url")
                        val check = LanCinemaUrlValidator.validate(rawUrl)
                        if (!check.valid || check.normalizedUrl == null) {
                            val err = jsonEscape(check.reason ?: "无效链接")
                            writeResponse(client, "400 Bad Request", "application/json", """{"ok":false,"error":"$err"}""")
                            return
                        }
                        val validUrl = check.normalizedUrl
                        prefs(appContext).edit().putString(KEY_LAST_URL, validUrl).apply()
                        mainHandler.post {
                            val act = hostActivityRef?.get()
                            if (act != null && !act.isFinishing && !act.isDestroyed) {
                                startPlayback(act, validUrl, selectedDisplayId)
                                onStateChanged?.invoke("正在播放手机推送的链接")
                            }
                        }
                        writeResponse(client, "200 OK", "application/json", """{"ok":true}""")
                    }
                    else -> {
                        writeResponse(client, "404 Not Found", "application/json", """{"ok":false,"error":"not found"}""")
                    }
                }
            }
        }
    }

    private fun readBoundedHttpRequest(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        var headerEnd = -1
        var expectedTotal = -1
        while (total < MAX_REQUEST_BYTES) {
            val n = input.read(buf, 0, minOf(buf.size, MAX_REQUEST_BYTES - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
            val current = out.toString(StandardCharsets.UTF_8.name())
            if (headerEnd < 0) {
                headerEnd = current.indexOf("\r\n\r\n")
                if (headerEnd >= 0) {
                    val cl = Regex("(?im)^content-length:\\s*(\\d+)").find(current.substring(0, headerEnd))
                        ?.groupValues?.get(1)?.toIntOrNull() ?: 0
                    expectedTotal = minOf(MAX_REQUEST_BYTES, headerEnd + 4 + cl.coerceAtLeast(0))
                }
            }
            if (expectedTotal >= 0 && total >= expectedTotal) break
        }
        return if (total > 0) out.toString(StandardCharsets.UTF_8.name()) else null
    }

    private fun extractParam(encoded: String, key: String): String? {
        if (encoded.isBlank()) return null
        for (pair in encoded.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val k = pair.substring(0, idx)
            if (k == key) {
                return runCatching {
                    URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8.name())
                }.getOrNull()
            }
        }
        return null
    }

    private fun writeResponse(socket: Socket, status: String, contentType: String, body: String) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = socket.getOutputStream()
        out.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun startPlayback(activity: Activity, url: String, displayId: Int) {
        if (activity.isFinishing || activity.isDestroyed) return
        stopPlaybackInternal()
        activeUrl = url

        if (displayId != Display.DEFAULT_DISPLAY) {
            val dm = activity.getSystemService(DisplayManager::class.java)
            val display = dm?.displays?.firstOrNull { it.displayId == displayId && it.isValid }
            if (display != null) {
                val pres = CinemaPresentation(activity, display, url) { msg ->
                    onStateChanged?.invoke(msg)
                }
                val ok = runCatching { pres.show() }.isSuccess
                if (ok) {
                    presentationRef = WeakReference(pres)
                    onStateChanged?.invoke("已在副屏 D$displayId 开始播放")
                    return
                }
            }
            onStateChanged?.invoke("副屏打开失败，已回退主屏播放")
        }

        val d = activity.resources.displayMetrics.density
        val dp: (Int) -> Int = { (it * d).toInt() }
        val dpf: (Float) -> Float = { it * d }
        val playerDialog = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        playerDialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        playerDialog.window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))

        val container = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val videoView = buildVideoView(activity, url) { err ->
            onStateChanged?.invoke(err)
            Toast.makeText(activity, err, Toast.LENGTH_LONG).show()
        }
        container.addView(videoView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        container.addView(pillButton(activity, "关闭影院", active = false, dp = dp, dpf = dpf) {
            playerDialog.dismiss()
        }, FrameLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(20)
            rightMargin = dp(20)
        })
        playerDialog.setContentView(container, ViewGroup.LayoutParams(-1, -1))
        playerDialog.setOnDismissListener {
            runCatching { videoView.stopPlayback() }
            if (activeVideoViewRef?.get() === videoView) activeVideoViewRef = null
            if (playerDialogRef?.get() === playerDialog) playerDialogRef = null
            activeUrl = null
        }
        playerDialogRef = WeakReference(playerDialog)
        activeVideoViewRef = WeakReference(videoView)
        playerDialog.show()
        onStateChanged?.invoke("已在主屏开始播放")
    }

    private fun stopPlaybackInternal() {
        activeUrl = null
        runCatching { activeVideoViewRef?.get()?.stopPlayback() }
        activeVideoViewRef = null
        runCatching { playerDialogRef?.get()?.dismiss() }
        playerDialogRef = null
        runCatching { presentationRef?.get()?.dismiss() }
        presentationRef = null
    }

    private fun buildVideoView(context: Context, url: String, onError: (String) -> Unit): VideoView =
        VideoView(context).apply {
            val controller = MediaController(context)
            controller.setAnchorView(this)
            setMediaController(controller)
            setVideoURI(Uri.parse(url))
            setOnPreparedListener { mp ->
                mp.isLooping = false
                start()
            }
            setOnErrorListener { _, what, extra ->
                onError("播放失败 ($what/$extra)，请检查链接是否为直链 MP4 或 HLS")
                true
            }
        }

    private class CinemaPresentation(
        outerContext: Context,
        display: Display,
        private val url: String,
        private val onError: (String) -> Unit,
    ) : Presentation(outerContext, display) {
        private var videoView: VideoView? = null

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val root = FrameLayout(context).apply { setBackgroundColor(Color.BLACK) }
            val vv = buildVideoView(context, url, onError)
            videoView = vv
            root.addView(vv, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
            setContentView(root, ViewGroup.LayoutParams(-1, -1))
        }

        override fun onStop() {
            runCatching { videoView?.stopPlayback() }
            videoView = null
            super.onStop()
        }
    }

    private fun listLanEndpoints(): List<LanEndpointSelector.Endpoint> = runCatching {
        val candidates = ArrayList<Pair<String, String>>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val ifaceName = iface.name.orEmpty()
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress) {
                    val ip = addr.hostAddress ?: continue
                    candidates += ifaceName to ip
                }
            }
        }
        LanEndpointSelector.selectAll(candidates)
    }.getOrDefault(emptyList())

    private fun portalHtml(): String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>ZeePlay 局域网影院</title>
<style>
  body{margin:0;padding:24px;background:#111214;color:#EDEDEF;font-family:-apple-system,BlinkMacSystemFont,sans-serif}
  .card{max-width:460px;margin:24px auto;background:#17181B;border:1px solid rgba(255,255,255,.12);border-radius:18px;padding:22px}
  h1{font-size:18px;margin:0 0 8px}
  p{font-size:13px;color:rgba(255,255,255,.6);margin:0 0 16px}
  input{width:100%;box-sizing:border-box;padding:12px;border-radius:12px;border:1px solid rgba(255,255,255,.14);background:rgba(255,255,255,.06);color:#EDEDEF;font-size:14px;margin-bottom:12px}
  .row{display:flex;gap:10px}
  button{flex:1;padding:11px;border-radius:12px;border:none;font-size:14px;font-weight:600;cursor:pointer}
  .primary{background:#EDEDEF;color:#141518}
  .secondary{background:rgba(255,255,255,.12);color:#EDEDEF}
  #msg{margin-top:12px;font-size:12px;color:rgba(255,255,255,.72)}
</style>
</head>
<body>
  <div class="card">
    <h1>ZeePlay 局域网影院</h1>
    <p>粘贴直链 MP4 或 HLS (.m3u8) 视频地址投送至车机</p>
    <input id="u" type="url" placeholder="https://example.com/video.mp4" maxlength="1024">
    <div class="row">
      <button class="primary" onclick="send()">投送到车机</button>
      <button class="secondary" onclick="stopPlay()">停止播放</button>
    </div>
    <div id="msg"></div>
  </div>
<script>
async function send(){
  const u=document.getElementById('u').value.trim();
  const m=document.getElementById('msg');
  try{
    const r=await fetch('/play?url='+encodeURIComponent(u),{method:'POST'});
    const j=await r.json();
    m.textContent=j.ok?'已发送至车机播放':('失败：'+(j.error||'无效地址'));
  }catch(e){m.textContent='连接车机失败';}
}
async function stopPlay(){
  const m=document.getElementById('msg');
  try{await fetch('/stop',{method:'POST'});m.textContent='已发送停止指令';}
  catch(e){m.textContent='连接车机失败';}
}
</script>
</body>
</html>
""".trimIndent()

    private fun jsonEscape(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ")

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun rect(radius: Float, fill: Int, stroke: Int, strokePx: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fill)
            if (strokePx > 0 && stroke != Color.TRANSPARENT) setStroke(strokePx.coerceAtLeast(1), stroke)
        }

    private fun pillButton(
        context: Context,
        text: String,
        active: Boolean,
        dp: (Int) -> Int,
        dpf: (Float) -> Float,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        setTextColor(if (active) Color.parseColor("#141518") else Color.parseColor("#D9FFFFFF"))
        setPadding(dp(14), dp(7), dp(14), dp(7))
        background = rect(
            dpf(16f),
            if (active) Color.parseColor("#EDEDEF") else Color.parseColor("#14FFFFFF"),
            if (active) Color.TRANSPARENT else Color.parseColor("#1FFFFFFF"),
            if (active) 0 else dp(1),
        )
        setOnClickListener { onClick() }
    }
}
