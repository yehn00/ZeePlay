package com.shilapi.xcertplay.update

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.regex.Pattern
import kotlin.comparisons.compareBy
import kotlin.comparisons.thenBy

/**
 * A password-protected Lanzou folder used as an update source. The folder listing is plain JSON
 * over POST, so a head unit can read which APKs are published; the CDN behind each file page,
 * however, answers non-browser clients with an anti-bot page, so the download itself is handed
 * to the system browser instead of fetched in-app.
 */
internal object LanzouCatalog {
    internal const val FOLDER_URL = "https://wwbkz.lanzout.com/b01i61tjgh"
    internal const val DEFAULT_PASSWORD = "ejsd"
    internal const val AJAX_PATH = "/filemoreajax.php"

    private val AJAX_URL = Pattern.compile(
        """url\s*:\s*['"]((?:https?://[^'"]+)?/(?:filemoreajax|ajaxfolder)\.php[^'"]*)['"]""",
    )

    private val FID = Pattern.compile("""'fid'\s*:\s*'?(\d+)""")
    private val UID = Pattern.compile("""'uid'\s*:\s*'?(\d+)""")
    private val PUID = Pattern.compile("""'puid'\s*:\s*'([^']+)'""")
    // The page rotates the names of its timestamp and key variables on every load; the ajax data
    // block names them ('t':ib6rml, 'k':_h53oe), so resolve the reference instead of hardcoding.
    private val TIME_REF = Pattern.compile("""'t'\s*:\s*([A-Za-z_$][\w$]*)""")
    private val KEY_REF = Pattern.compile("""'k'\s*:\s*([A-Za-z_$][\w$]*)""")
    // "ZeePlay-8295-0.2.27.apk" -> 0.2.27; anything without a version is skipped.
    private val APK_VERSION = Pattern.compile("""[-_](\d+)\.(\d+)\.(\d+)\.apk$""", Pattern.CASE_INSENSITIVE)
    private val ORIGIN: String = URL(FOLDER_URL).let { "${it.protocol}://${it.host}" }

    internal data class ListedFile(
        val pageUrl: String,
        val version: Triple<Int, Int, Int>,
    )

    private fun quoted(record: String, key: String): String? {
        val matcher = Pattern.compile("\"" + key + "\":\"([^\"]*)\"").matcher(record)
        return if (matcher.find()) matcher.group(1) else null
    }

    /** Resolves `'t': varname` / `'k': varname` from the page's ajax data block to the variable's value. */
    private fun resolveVar(page: String, ref: Pattern, block: String): String? {
        val matcher = ref.matcher(block)
        if (!matcher.find()) return null
        val name = matcher.group(1)
        val value = Pattern.compile("var\\s+" + Pattern.quote(name) + "\\s*=\\s*['\"]([^'\"]+)['\"]")
            .matcher(page)
        return if (value.find()) value.group(1) else null
    }

    /** Reads the folder's file list with the folder password. */
    internal fun listFiles(
        password: String,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): List<ListedFile> {
        val folder = URL(FOLDER_URL)
        val page = UpdateClient.fetchText(FOLDER_URL, null, "DiPlay-update", openConnection)
        val ajaxMatcher = AJAX_URL.matcher(page)
        if (!ajaxMatcher.find()) throw IOException("Lanzou folder page has no listing call")
        val rawAjaxUrl = ajaxMatcher.group(1)
        val ajaxAt = ajaxMatcher.start()
        val blockEnd = page.indexOf("dataType", ajaxAt).let { if (it < 0) page.length else it }
        val block = page.substring(ajaxAt, blockEnd)
        val fid = FID.matcher(block).let { if (it.find()) it.group(1) else null }
            ?: throw IOException("Lanzou folder page has no fid")
        val uid = UID.matcher(block).let { if (it.find()) it.group(1) else null }
            ?: throw IOException("Lanzou folder page has no uid")
        val puid = PUID.matcher(block).let { if (it.find()) it.group(1) else null }
            ?: throw IOException("Lanzou folder page has no puid")
        val time = resolveVar(page, TIME_REF, block)
            ?: throw IOException("Lanzou folder page has no listing timestamp")
        val key = resolveVar(page, KEY_REF, block)
            ?: throw IOException("Lanzou folder page has no listing key")
        val base = when {
            rawAjaxUrl.startsWith("http://") || rawAjaxUrl.startsWith("https://") -> rawAjaxUrl
            rawAjaxUrl.startsWith("/") -> "${folder.protocol}://${folder.host}$rawAjaxUrl"
            else -> "${folder.protocol}://${folder.host}$AJAX_PATH?file=$fid"
        }
        val connection = openConnection(URL(base))
            ?: throw IOException("Lanzou listing did not open an HTTP connection")
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = UpdateClient.CONNECT_TIMEOUT_MILLIS
            connection.readTimeout = UpdateClient.READ_TIMEOUT_MILLIS
            connection.useCaches = false
            connection.setRequestProperty("User-Agent", "DiPlay-update")
            connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            val params = buildString {
                append("lx=2&fid=").append(fid)
                append("&uid=").append(uid)
                append("&puid=").append(puid)
                append("&pg=1&rep=0&t=").append(time)
                append("&k=").append(key)
                append("&up=1&ls=1&pwd=").append(password)
            }
            connection.outputStream.use { it.write(params.toByteArray(Charsets.UTF_8)) }
            val statusCode = connection.responseCode
            val text = if (statusCode in 200..299) connection.inputStream?.use {
                UpdateClient.readUtf8Limited(base, it)
            } ?: "" else ""
            if (statusCode !in 200..299) throw IOException("Lanzou listing failed: $statusCode")
            return parseListing(text)
        } finally {
            connection.disconnect()
        }
    }

    internal fun parseListing(json: String): List<ListedFile> {
        val marker = json.indexOf("\"text\":[")
        if (marker < 0) return emptyList()
        val arrayStart = marker + "\"text\":[".length - 1
        val arrayEnd = json.lastIndexOf(']')
        if (arrayEnd <= arrayStart) return emptyList()
        val items = json.substring(arrayStart + 1, arrayEnd)
        val files = mutableListOf<ListedFile>()
        var scan = 0
        while (true) {
            val objStart = items.indexOf('{', scan)
            if (objStart < 0) break
            val objEnd = items.indexOf('}', objStart)
            if (objEnd < 0) break
            val record = items.substring(objStart, objEnd + 1)
            scan = objEnd + 1
            val name = quoted(record, "name_all") ?: continue
            val pageId = quoted(record, "id") ?: continue
            val matcher = APK_VERSION.matcher(name)
            val version = if (matcher.find()) {
                Triple(matcher.group(1).toInt(), matcher.group(2).toInt(), matcher.group(3).toInt())
            } else continue
            // The listing's id is root-relative ("iwXJ...?webpage=..."); the file page lives at the host
            // root, not under the folder path (the folder-prefixed URL is a 404).
            val pageUrl = if (pageId.startsWith("http")) pageId else "$ORIGIN/$pageId"
            files += ListedFile(pageUrl, version)
        }
        return files
    }

    /** The most recent published APK that is newer than [installed], or null. */
    internal fun latest(
        installed: String,
        password: String,
        openConnection: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    ): UpdateRelease? {
        val newest = listFiles(password, openConnection)
            .sortedWith(compareBy({ it.version.first }, { it.version.second }, { it.version.third }))
            .lastOrNull() ?: return null
        val tag = "${newest.version.first}.${newest.version.second}.${newest.version.third}"
        if (!UpdateVersion.isNewer(tag, installed)) return null
        return UpdateRelease(
            tagName = tag,
            apkName = "",
            apkUrl = newest.pageUrl,
            checksumsUrl = "",
            browserDownload = true,
        )
    }
}
