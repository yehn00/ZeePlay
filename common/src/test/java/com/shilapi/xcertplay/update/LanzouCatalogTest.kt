package com.shilapi.xcertplay.update

import java.io.ByteArrayInputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.comparisons.compareBy
import kotlin.comparisons.thenBy

/** The password-protected Lanzou folder the Zeekr builds read their releases from. */
class LanzouCatalogTest {
    // Mirrors a live folder page: the timestamp/key variable names rotate on every load
    // (ib6rml/_h53oe here, ib0c59/_gyo72 earlier), and the ajax block references them by name.
    private val folderPage = """
        <script type="text/javascript">
        var in3fq7 ='zeekr8295';
        var pgs;
        var ib6rml = '1797674277';
        var _h53oe = '77ab06cea6bb0d1d95f888eb55770072';
        pgs =1;
        function file(){
            var pwd = document.getElementById('pwd').value;
            $.ajax({
                type : 'post',
                url : '/filemoreajax.php?file=14312257',
                data : {
                'lx':2,
                'fid':14312257,
                'uid':'5516664',
                'puid':'ATQCYAtnVDYFZVMzBWUFKVY9ATNRN1ZjADFXZl0yVWIFMlU1CHgAZgFnVjIGZFVkAW0FMAdu',
                'pg':pgs,
                'rep':'0',
                't':ib6rml,
                'k':_h53oe,
                'up':1,
                'ls':1,
                'pwd':pwd
                },
                dataType : 'json',
        </script>
    """.trimIndent()

    private val listing = """
        {"zt":1,"info":"sucess","text":[
          {"icon":"apk","t":0,"id":"ixtzT4jw4qof?webpage=abc","name_all":"ZeePlay-8295-0.2.26.apk","size":"27.5 M","time":"11-28","duan":"i4jw4qo"},
          {"icon":"apk","t":0,"id":"iJIr14jcz8rg?webpage=def","name_all":"ZeePlay-8295-0.2.28.apk","size":"27.5 M","time":"11-28","duan":"i4jcz8r"},
          {"icon":"apk","t":0,"id":"idUfr4j5a2lc?webpage=ghi","name_all":"applemusic-r29-listfix-1616.apk","size":"94.7 M","time":"11-28","duan":"i4j5a2l"}
        ]}
    """.trimIndent()

    private class FakeConnection(
        val folderResponse: String,
        val postResponse: String,
        val writes: MutableList<String>,
    ) : HttpURLConnection(URL("https://wwbkz.lanzout.com/b01i61tjgh")) {
        private var method = "GET"
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun setRequestMethod(method: String) {
            this.method = method
        }
        override fun getInputStream() = ByteArrayInputStream(
            (if (method == "POST") postResponse else folderResponse).toByteArray(),
        )
        override fun getOutputStream() = object : java.io.OutputStream() {
            override fun write(b: Int) {}
            override fun write(b: ByteArray, off: Int, len: Int) {
                writes.add(String(b, off, len))
            }
        }
        override fun getResponseCode(): Int = 200
    }

    @Test fun parseListingKeepsOnlyVersionedApks() {
        val files = LanzouCatalog.parseListing(listing)
        assertEquals(2, files.size)
        assertEquals(Triple(0, 2, 28), files.sortedWith(
            compareBy({ it.version.first }, { it.version.second }, { it.version.third }),
        ).last().version)
    }

    @Test fun latestPublishesTheNewestApkForAnOlderBuild() {
        val connection = FakeConnection(folderPage, listing, mutableListOf())
        val release = LanzouCatalog.latest(installed = "0.2.26", password = "ejsd") {
            connection
        }
        assertEquals("0.2.28", release?.tagName)
        assertTrue(release?.browserDownload == true)
        assertEquals("https://wwbkz.lanzout.com/iJIr14jcz8rg?webpage=def", release?.apkUrl)
        // The listing call carries the folder password.
        assertTrue(connection.writes.single().contains("pwd=ejsd"))
        assertTrue(connection.writes.single().contains("fid=14312257"))
    }

    @Test fun latestIsNullWhenTheFolderHasNoNewerBuild() {
        val connection = FakeConnection(folderPage, listing, mutableListOf())
        assertNull(LanzouCatalog.latest(installed = "0.2.28", password = "ejsd") { connection })
    }

    @Test fun aFolderWithoutAPasswordAnswerListsNothing() {
        val connection = FakeConnection(folderPage, """{"zt":3,"info":"密码错误"}""", mutableListOf())
        val files = LanzouCatalog.listFiles(password = "wrong") { connection }
        assertTrue(files.isEmpty())
    }

    @Test fun supportsCrossOriginAjaxFolderEndpoint() {
        val updatedPage = folderPage.replace(
            "'/filemoreajax.php?file=14312257'",
            "'https://apifile2.woozooo.com/ajaxfolder.php?file=14312257'",
        )
        val seenUrls = mutableListOf<String>()
        val connection = FakeConnection(updatedPage, listing, mutableListOf())
        val release = LanzouCatalog.latest(installed = "0.2.26", password = "ejsd") { url ->
            seenUrls.add(url.toString())
            connection
        }
        assertEquals("0.2.28", release?.tagName)
        assertEquals("https://apifile2.woozooo.com/ajaxfolder.php?file=14312257", seenUrls.last())
    }
}
