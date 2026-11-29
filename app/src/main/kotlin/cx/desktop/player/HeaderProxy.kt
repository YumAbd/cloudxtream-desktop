package cx.desktop.player

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import cx.desktop.core.Net
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Every stream VLC plays goes through this local server (127.0.0.1 only). It fetches with the app's
 * HTTP client, so names are resolved with DNS over HTTPS like the extensions (ISP DNS blocks), and it
 * adds the headers VLC cannot send (Origin, Cookie, tokens). HLS playlists are rewritten so their
 * segments and keys also come through here.
 */
object HeaderProxy {
    private val sessions = ConcurrentHashMap<String, Map<String, String>>()
    /** ClearKey streams: their keys (and licence server), by session. */
    private val cenc = ConcurrentHashMap<String, Cenc.Session>()
    private val licences = ConcurrentHashMap<String, String>()
    private val server: HttpServer by lazy {
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 64).apply {
            executor = Executors.newCachedThreadPool { r -> Thread(r, "cx-proxy").apply { isDaemon = true } }
            createContext("/d/") { exchange ->
                runCatching { handleDash(exchange) }.onFailure {
                    System.err.println("dash proxy: " + it)
                    runCatching { exchange.sendResponseHeaders(502, -1) }
                }
                exchange.close()
            }
            createContext("/p") { exchange ->
                runCatching { handle(exchange) }.onFailure {
                    System.err.println("proxy: " + it)
                    runCatching { exchange.sendResponseHeaders(502, -1) }
                }
                exchange.close()
            }
            start()
        }
    }

    /** A local URL that fetches [url] with [headers]. */
    fun wrap(url: String, headers: Map<String, String>): String {
        val session = UUID.randomUUID().toString().take(12)
        sessions[session] = headers
        return local(url, session)
    }

    /**
     * A ClearKey (DRM) stream for VLC: its segments are decrypted here (see [Cenc]). [keys] are
     * KID (hex) -> key; [licence] a ClearKey licence server asked for the keys when none are given.
     * DASH (.mpd) is served under a path that keeps relative segment URLs working; HLS as usual.
     */
    fun wrapClearKey(url: String, headers: Map<String, String>, keys: Map<String, ByteArray>, licence: String?): String {
        val session = UUID.randomUUID().toString().take(12)
        sessions[session] = headers
        cenc[session] = Cenc.Session(ConcurrentHashMap(keys))
        licence?.let { licences[session] = it }
        return if (url.substringBefore('?').endsWith(".mpd", true) || url.contains(".mpd", true)) dashLocal(url, session) else local(url, session)
    }

    private fun b64(v: String) = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(v.toByteArray(Charsets.UTF_8))
    private fun unb64(v: String) = String(java.util.Base64.getUrlDecoder().decode(v), Charsets.UTF_8)

    /** /d/<session>/<folder>/<file>: relative URLs in the manifest resolve to the same folder upstream. */
    private fun dashLocal(url: String, session: String): String {
        val path = url.substringBefore('?')
        val folder = path.substringBeforeLast('/') + "/"
        val rest = url.substring(folder.length)
        return "http://127.0.0.1:${server.address.port}/d/$session/${b64(folder)}/$rest"
    }

    private fun handleDash(exchange: HttpExchange) {
        val raw = exchange.requestURI.rawPath.removePrefix("/d/")
        val session = raw.substringBefore('/')
        val afterSession = raw.substringAfter('/')
        val folder = runCatching { unb64(afterSession.substringBefore('/')) }.getOrNull()
        val headers = sessions[session]
        val keys = cenc[session]
        if (headers == null || keys == null || folder == null || !(folder.startsWith("http://") || folder.startsWith("https://"))) {
            exchange.sendResponseHeaders(403, -1); return
        }
        val query = exchange.requestURI.rawQuery?.let { "?$it" }.orEmpty()
        val target = folder + afterSession.substringAfter('/') + query
        val range = exchange.requestHeaders.getFirst("Range")
        val request = Request.Builder().url(target).get().apply {
            headers.forEach { (k, v) -> runCatching { header(k, v) } }
            range?.let { header("Range", it) }
            if (headers.keys.none { it.equals("user-agent", true) }) header("User-Agent", cx.desktop.ui.Images.USER_AGENT)
        }.build()
        Net.client.newCall(request).execute().use { response ->
            val bytes = response.body.bytes()
            val type = response.header("Content-Type").orEmpty()
            val text = if (bytes.size < 2_000_000) String(bytes, 0, minOf(bytes.size, 512), Charsets.UTF_8) else ""
            val out: ByteArray = when {
                type.contains("dash+xml", true) || text.contains("<MPD") -> manifest(String(bytes, Charsets.UTF_8), response.request.url.toString(), session).toByteArray(Charsets.UTF_8)
                response.isSuccessful && Cenc.looksLikeMp4(bytes, bytes.size) -> {
                    val start = response.header("Content-Range")?.let { Regex("bytes (\\d+)-").find(it)?.groupValues?.get(1)?.toLongOrNull() } ?: 0L
                    runCatching { Cenc.process(bytes, bytes.size, start, keys) }.onFailure { System.err.println("cenc: $it") }
                    bytes
                }
                else -> bytes
            }
            listOf("Content-Type", "Content-Range", "Accept-Ranges").forEach { name -> response.header(name)?.let { exchange.responseHeaders.add(name, it) } }
            if (exchange.requestMethod.equals("HEAD", true)) { exchange.sendResponseHeaders(response.code, -1); return }
            exchange.sendResponseHeaders(response.code, if (out.isEmpty()) -1 else out.size.toLong())
            if (out.isNotEmpty()) exchange.responseBody.use { it.write(out) }
        }
    }

    private val contentProtection = Regex("(?s)<ContentProtection\\b[^>]*?/>|<ContentProtection\\b.*?</ContentProtection>")
    private val defaultKid = Regex("default_KID=\"([0-9a-fA-F-]{32,36})\"")
    private val absoluteUrl = Regex("(<BaseURL>\\s*|(?:media|initialization)=\")(https?://[^<\"]+)")

    /** The manifest without its DRM entries; absolute URLs come through the proxy as well. */
    private fun manifest(xml: String, url: String, session: String): String {
        val keys = cenc[session]
        val licence = licences[session]
        if (keys != null && !keys.hasKeys() && licence != null) {
            // ClearKey licence server: ask for the keys of the manifest's KIDs once.
            val kids = defaultKid.findAll(xml).map { it.groupValues[1].replace("-", "").lowercase() }.toSet()
            if (kids.isNotEmpty()) runCatching {
                val ids = kids.joinToString(",") { "\"" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(Cenc.unhex(it)) + "\"" }
                val body = "{\"kids\":[$ids],\"type\":\"temporary\"}".toRequestBody("application/json".toMediaType())
                Net.client.newCall(Request.Builder().url(licence).post(body).apply {
                    sessions[session]?.forEach { (k, v) -> runCatching { header(k, v) } }
                }.build()).execute().use { r -> keys.addKeys(Cenc.parseKeys(r.body.string())) }
            }.onFailure { System.err.println("clearkey licence: $it") }
        }
        return absoluteUrl.replace(contentProtection.replace(xml, "")) { m -> m.groupValues[1] + dashLocal(m.groupValues[2], session) }
    }

    private fun local(url: String, session: String) =
        "http://127.0.0.1:${server.address.port}/p?s=$session&u=" + URLEncoder.encode(url, Charsets.UTF_8)

    private fun handle(exchange: HttpExchange) {
        val query = exchange.requestURI.rawQuery.orEmpty().split('&').associate {
            it.substringBefore('=') to URLDecoder.decode(it.substringAfter('=', ""), Charsets.UTF_8)
        }
        val session = query["s"].orEmpty()
        val headers = sessions[session] ?: run { exchange.sendResponseHeaders(403, -1); return }
        val target = query["u"]?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: run { exchange.sendResponseHeaders(400, -1); return }
        val request = Request.Builder().url(target).get().apply {
            headers.forEach { (k, v) -> runCatching { header(k, v) } }
            exchange.requestHeaders.getFirst("Range")?.let { header("Range", it) }
            if (headers.keys.none { it.equals("user-agent", true) }) header("User-Agent", cx.desktop.ui.Images.USER_AGENT)
        }.build()
        Net.client.newCall(request).execute().use { response ->
            val body = response.body
            val type = response.header("Content-Type").orEmpty()
            val finalUrl = response.request.url.toString()
            // Some hosts serve HLS playlists as text/plain or octet-stream under other names: look inside.
            val playlist = type.contains("mpegurl", true) || response.request.url.encodedPath.endsWith(".m3u8", true) ||
                (response.isSuccessful && !type.startsWith("video/") && runCatching { response.peekBody(256).string() }.getOrDefault("").trimStart().startsWith("#EXTM3U"))
            if (exchange.requestMethod.equals("HEAD", true)) {
                exchange.responseHeaders.add("Content-Type", if (playlist) "application/vnd.apple.mpegurl" else type.ifBlank { "application/octet-stream" })
                exchange.sendResponseHeaders(response.code, -1)
                return
            }
            val keys = cenc[session]
            if (!playlist && keys != null && response.isSuccessful) {
                val bytes = body.bytes()
                if (Cenc.looksLikeMp4(bytes, bytes.size)) runCatching { Cenc.process(bytes, bytes.size, 0, keys) }.onFailure { System.err.println("cenc: $it") }
                listOf("Content-Type", "Content-Range", "Accept-Ranges").forEach { name -> response.header(name)?.let { exchange.responseHeaders.add(name, it) } }
                exchange.sendResponseHeaders(response.code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
                return
            }
            if (playlist) {
                var text = body.string()
                // ClearKey HLS: the samples are decrypted here, so the player must not try to.
                if (keys != null) text = text.lines().filterNot { it.startsWith("#EXT-X-KEY") && it.contains("SAMPLE-AES", true) }.joinToString("\n")
                val bytes = rewrite(text, URI.create(finalUrl), session).toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/vnd.apple.mpegurl")
                exchange.sendResponseHeaders(response.code, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                return
            }
            listOf("Content-Type", "Content-Range", "Accept-Ranges").forEach { name ->
                response.header(name)?.let { exchange.responseHeaders.add(name, it) }
            }
            val length = response.header("Content-Length")?.toLongOrNull() ?: 0L
            exchange.sendResponseHeaders(response.code, if (length > 0) length else 0)
            body.byteStream().use { input -> exchange.responseBody.use { runCatching { input.transferTo(it) } } }
        }
    }

    private val uriAttribute = Regex("URI=\"([^\"]+)\"")

    /** Every segment, key and variant URL of the playlist goes through the proxy too. */
    private fun rewrite(text: String, base: URI, session: String): String = text.lines().joinToString("\n") { line ->
        when {
            line.isBlank() -> line
            line.startsWith("#") -> uriAttribute.replace(line) { m -> "URI=\"" + local(base.resolve(m.groupValues[1].trim()).toString(), session) + "\"" }
            else -> local(base.resolve(line.trim()).toString(), session)
        }
    }
}
