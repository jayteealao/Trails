package com.jayteealao.trails.data.archive

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Collections
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/**
 * A local HTTP server on 127.0.0.1 that answers like the archive store and the archive links
 * function, so tests run the app's real OkHttp stack over real sockets.
 *
 * - `GET /obj/<key>`: an object stored gzip ([putGzip]) comes back as the gzip bytes with
 *   `Content-Encoding: gzip` when the request accepts gzip, and inflated with no content
 *   encoding otherwise (the store's decompressive transcoding). A plain object ([putPlain])
 *   comes back as stored. `Content-Length` is sent only while [sendContentLength]. An unknown
 *   key is a 404.
 * - `GET /links?itemId=..&archiveKeys=k1,k2`: a link to `/obj/<key>` for each key.
 *
 * One request per connection, each answered with `Connection: close`. Every request is kept
 * in [requests], with lower-case header names.
 */
internal class GcsLikeServer : Closeable {

    data class SeenRequest(val path: String, val headers: Map<String, String>)

    private class StoredObject(val bytes: ByteArray, val gzip: Boolean)

    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val objects = Collections.synchronizedMap(mutableMapOf<String, StoredObject>())

    val baseUrl = "http://127.0.0.1:${socket.localPort}"
    val requests: MutableList<SeenRequest> = Collections.synchronizedList(mutableListOf())

    @Volatile var sendContentLength = true

    /** Stores [gzipBytes] as an object with content encoding gzip. */
    fun putGzip(key: String, gzipBytes: ByteArray) {
        objects[key] = StoredObject(gzipBytes, gzip = true)
    }

    /** Stores [bytes] as an object with no content encoding. */
    fun putPlain(key: String, bytes: ByteArray) {
        objects[key] = StoredObject(bytes, gzip = false)
    }

    private val acceptor = thread(isDaemon = true, name = "gcs-like-server") {
        while (!socket.isClosed) {
            val connection = try {
                socket.accept()
            } catch (e: IOException) {
                break
            }
            try {
                connection.use(::answer)
            } catch (e: IOException) {
                // The client went away; the next connection is answered as usual.
            }
        }
    }

    private fun answer(connection: Socket) {
        val lines = connection.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val requestLine = lines.readLine() ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = lines.readLine()
            if (line.isNullOrEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        val target = requestLine.split(' ').getOrElse(1) { "/" }
        val path = target.substringBefore('?')
        requests += SeenRequest(target, headers)

        val out = connection.getOutputStream()
        fun respond(code: Int, body: ByteArray, extra: Map<String, String> = emptyMap()) {
            val head = buildString {
                append("HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\n")
                extra.forEach { (name, value) -> append("$name: $value\r\n") }
                if (sendContentLength) append("Content-Length: ${body.size}\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(head.toByteArray(Charsets.ISO_8859_1))
            out.write(body)
            out.flush()
        }

        when {
            path.startsWith("/obj/") -> {
                val stored = objects[path.removePrefix("/obj/")]
                when {
                    stored == null -> respond(404, ByteArray(0))
                    !stored.gzip -> respond(200, stored.bytes, mapOf("Content-Type" to "application/octet-stream"))
                    headers["accept-encoding"].orEmpty().contains("gzip") ->
                        respond(200, stored.bytes, mapOf("Content-Type" to "text/html", "Content-Encoding" to "gzip"))
                    else -> respond(
                        200,
                        GZIPInputStream(ByteArrayInputStream(stored.bytes)).use { it.readBytes() },
                        mapOf("Content-Type" to "text/html"),
                    )
                }
            }
            path == "/links" -> {
                val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                    URLDecoder.decode(it.substringBefore('='), "UTF-8") to
                        URLDecoder.decode(it.substringAfter('=', ""), "UTF-8")
                }
                val itemId = query["itemId"].orEmpty()
                val results = query["archiveKeys"].orEmpty().split(',').filter { it.isNotEmpty() }
                    .joinToString(",") { key ->
                        """"$key":{"url":"$baseUrl/obj/$key","expires_at":"2099-01-01T00:00:00.000Z",""" +
                            """"archive_key":"$key","archive_source_key":"$key"}"""
                    }
                respond(
                    200,
                    """{"item_id":"$itemId","canonical_item_id":null,"results":{$results}}""".toByteArray(),
                    mapOf("Content-Type" to "application/json"),
                )
            }
            else -> respond(404, ByteArray(0))
        }
    }

    override fun close() {
        socket.close()
        acceptor.join(1_000)
    }
}
