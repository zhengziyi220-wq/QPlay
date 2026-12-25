package com.andrerinas.openheadunit.carplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket

/** 局域网 Web 显示：请求解析、token 鉴权、MJPEG 帧头、真实 loopback HTTP。 */
class WebDisplayServerTest {

    @Test
    fun `parses path and query`() {
        val request = WebDisplayServer.parseRequest("GET /stream?token=abc123 HTTP/1.1")
        assertEquals("/stream", request?.path)
        assertEquals("abc123", request?.query?.get("token"))
        assertEquals("/", WebDisplayServer.parseRequest("GET / HTTP/1.1")?.path)
    }

    @Test
    fun `rejects non-get and malformed request lines`() {
        assertNull(WebDisplayServer.parseRequest("POST /stream HTTP/1.1"))
        assertNull(WebDisplayServer.parseRequest("garbage"))
        assertNull(WebDisplayServer.parseRequest("GET http://evil.example/ HTTP/1.1"))
    }

    @Test
    fun `token accepted via query bearer or header only`() {
        val withQuery = WebDisplayServer.parseRequest("GET /?token=secret HTTP/1.1")!!
        assertTrue(WebDisplayServer.isAuthorized(withQuery, emptyMap(), "secret"))
        assertFalse(WebDisplayServer.isAuthorized(withQuery, emptyMap(), "other"))

        val bare = WebDisplayServer.parseRequest("GET / HTTP/1.1")!!
        assertTrue(
            WebDisplayServer.isAuthorized(bare, mapOf("authorization" to "Bearer secret"), "secret")
        )
        assertTrue(WebDisplayServer.isAuthorized(bare, mapOf("x-token" to "secret"), "secret"))
        assertFalse(WebDisplayServer.isAuthorized(bare, emptyMap(), "secret"))
        // 空 token 配置永不放行，防误配裸奔。
        assertFalse(WebDisplayServer.isAuthorized(bare, mapOf("x-token" to ""), ""))
    }

    @Test
    fun `mjpeg part header carries boundary and length`() {
        val header = String(WebDisplayServer.mjpegPartHeader(1234), Charsets.US_ASCII)
        assertTrue(header.startsWith("--${WebDisplayServer.BOUNDARY}\r\n"))
        assertTrue(header.contains("Content-Type: image/jpeg"))
        assertTrue(header.contains("Content-Length: 1234"))
    }

    @Test
    fun `index page embeds escaped token in stream url`() {
        val html = WebDisplayServer.indexHtml("a\"b<c")
        assertTrue(html.contains("/stream?token=a&quot;b&lt;c"))
        assertFalse(html.contains("token=a\"b"))
    }

    @Test
    fun `port and fps sanitize to defaults when out of range`() {
        assertEquals(WebDisplayServer.DEFAULT_PORT, WebDisplayServer.sanitizePort(80))
        assertEquals(WebDisplayServer.DEFAULT_PORT, WebDisplayServer.sanitizePort(99999))
        assertEquals(18081, WebDisplayServer.sanitizePort(18081))
        assertEquals(WebDisplayServer.DEFAULT_FPS, WebDisplayServer.sanitizeFps(0))
        assertEquals(WebDisplayServer.DEFAULT_FPS, WebDisplayServer.sanitizeFps(120))
        assertEquals(10, WebDisplayServer.sanitizeFps(10))
        assertEquals(8, WebDisplayServer.generateToken().length)
    }

    @Test
    fun `serves frame over loopback only with token`() {
        val server = WebDisplayServer(0, "secret")
        server.start()
        try {
            server.publish(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3))
            val ok = httpGet(server.boundPort, "/frame.jpg?token=secret")
            assertTrue(ok.startsWith("HTTP/1.1 200"))
            assertTrue(ok.contains("image/jpeg"))
            val denied = httpGet(server.boundPort, "/frame.jpg")
            assertTrue(denied.startsWith("HTTP/1.1 401"))
            val page = httpGet(server.boundPort, "/?token=secret")
            assertTrue(page.contains("/stream?token=secret"))
        } finally {
            server.close()
        }
    }

    @Test
    fun `bounded line reader caps length`() {
        val ok = ByteArrayInputStream("GET / HTTP/1.1\r\nHost: x\n".toByteArray())
        assertEquals("GET / HTTP/1.1", WebDisplayServer.readBoundedLine(ok, 8192))
        assertEquals("Host: x", WebDisplayServer.readBoundedLine(ok, 8192))
        assertNull(WebDisplayServer.readBoundedLine(ok, 8192))
        val long = ByteArrayInputStream(("GET /" + "a".repeat(9000)).toByteArray())
        try {
            WebDisplayServer.readBoundedLine(long, WebDisplayServer.MAX_REQUEST_LINE_BYTES)
            fail("overlong request line must throw")
        } catch (_: WebDisplayServer.LineTooLongException) {
            // expected
        }
    }

    @Test
    fun `access url and lan host picking`() {
        assertEquals(
            "http://192.168.43.1:18080/?token=abc",
            WebDisplayServer.accessUrl("192.168.43.1", 18080, "abc"),
        )
        assertEquals(
            "192.168.1.5",
            WebDisplayServer.pickLanHost(listOf("10.0.0.2", "192.168.1.5", "127.0.0.1")),
        )
        assertEquals("10.0.0.2", WebDisplayServer.pickLanHost(listOf("172.16.0.2", "10.0.0.2")))
        assertNull(WebDisplayServer.pickLanHost(listOf("127.0.0.1", "169.254.1.1", "junk")))
        assertNull(WebDisplayServer.pickLanHost(emptyList()))
    }

    @Test
    fun `overlong request line gets 414 and client count returns to zero`() {
        val server = WebDisplayServer(0, "secret")
        server.start()
        try {
            Socket("127.0.0.1", server.boundPort).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().write(
                    ("GET /" + "a".repeat(9000) + " HTTP/1.1\r\n\r\n").toByteArray()
                )
                socket.getOutputStream().flush()
                val response = BufferedReader(
                    InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1)
                ).readLine()
                assertTrue(response, response.startsWith("HTTP/1.1 414"))
            }
            awaitClientCount(server, 0)
        } finally {
            server.close()
        }
    }

    @Test
    fun `client limit rejects extra connections`() {
        val server = WebDisplayServer(0, "secret")
        server.start()
        val held = mutableListOf<Socket>()
        try {
            // 占满上限：连上后不发请求，handler 停在读请求行。
            repeat(WebDisplayServer.MAX_CLIENTS) {
                held.add(Socket("127.0.0.1", server.boundPort))
            }
            awaitClientCount(server, WebDisplayServer.MAX_CLIENTS)
            // 超限连接被立即关闭（读到 EOF），不占计数。
            Socket("127.0.0.1", server.boundPort).use { extra ->
                extra.soTimeout = 5_000
                assertEquals(-1, extra.getInputStream().read())
            }
            assertEquals(WebDisplayServer.MAX_CLIENTS, server.clientCount)
        } finally {
            held.forEach { runCatching { it.close() } }
            server.close()
        }
        awaitClientCount(server, 0)
    }

    @Test
    fun `dead stream client is detected without new frames`() {
        val server = WebDisplayServer(0, "secret")
        server.start()
        try {
            // 不 publish 任何帧：死连接只能靠探活发现，不能靠写失败。
            val socket = Socket("127.0.0.1", server.boundPort)
            socket.getOutputStream().write(
                "GET /stream?token=secret HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()
            )
            socket.getOutputStream().flush()
            awaitClientCount(server, 1)
            socket.close()
            awaitClientCount(server, 0)
        } finally {
            server.close()
        }
    }


    @Test
    fun `blocked stream write times out and reclaims client slot`() {
        // 写超时注入小值：客户端连上 MJPEG 后停读，大帧写必然阻塞，
        // watchdog 应关连接回收名额，而不是让死连接占满上限。
        val server = WebDisplayServer(0, "secret", writeTimeoutMs = 400)
        server.start()
        try {
            val socket = Socket()
            socket.receiveBufferSize = 4096
            socket.connect(java.net.InetSocketAddress("127.0.0.1", server.boundPort), 5_000)
            socket.getOutputStream().write(
                "GET /stream?token=<redacted> HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()
            )
            socket.getOutputStream().flush()
            awaitClientCount(server, 1)
            // 16MB 帧远超收发缓冲，客户端不读则服务端写阻塞。
            server.publish(ByteArray(16 * 1024 * 1024) { 0xFF.toByte() })
            awaitClientCount(server, 0)
            socket.close()
        } finally {
            server.close()
        }
    }

    @Test
    fun `close shuts down held stream clients and reclaims slots`() {
        val server = WebDisplayServer(0, "secret")
        server.start()
        val socket = Socket("127.0.0.1", server.boundPort)
        try {
            socket.getOutputStream().write(
                "GET /stream?token=<redacted> HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray()
            )
            socket.getOutputStream().flush()
            awaitClientCount(server, 1)
            // 此前 close 只关监听 socket，MJPEG 连接继续占名额。
            server.close()
            awaitClientCount(server, 0)
        } finally {
            runCatching { socket.close() }
            server.close()
        }
    }

    private fun awaitClientCount(server: WebDisplayServer, expected: Int) {
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline) {
            if (server.clientCount == expected) return
            Thread.sleep(20)
        }
        assertEquals(expected, server.clientCount)
    }

    private fun httpGet(port: Int, path: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write(
                "GET $path HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.US_ASCII)
            )
            socket.getOutputStream().flush()
            val reader = BufferedReader(
                InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1)
            )
            return buildString {
                while (true) {
                    val line = reader.readLine() ?: break
                    append(line).append('\n')
                }
            }
        }
    }
}
