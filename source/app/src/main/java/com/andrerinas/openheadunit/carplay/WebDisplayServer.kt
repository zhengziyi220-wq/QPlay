package com.andrerinas.openheadunit.carplay

import java.io.BufferedInputStream
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 局域网 Web 显示的 HTTP 核心：把主屏最新一帧 JPEG 以 MJPEG 推给浏览器。
 *
 * 帧来源不在这里：[WebDisplayController] 用 PixelCopy 采样主屏 Surface、
 * 经已有 `com.shilapi.xcertplay.web.ImageFrameEncoder` 编 JPEG 后 [publish] 进来。
 * 本类只管 HTTP：`/` 页面、`/stream` MJPEG、`/frame.jpg` 单帧，全部要 token。
 *
 * 鉴权：`?token=` 或 `Authorization: Bearer` 或 `X-Token` 头，常量时间比较。
 * 这是明文 HTTP，只应在车机热点/局域网内用 —— 开关默认关，文案里必须写清。
 */
class WebDisplayServer(
    private val port: Int,
    private val token: String,
    /** 单次写阻塞上限：超限关连接回收名额（见 watchdog）。测试可注入小值。 */
    private val writeTimeoutMs: Long = DEFAULT_WRITE_TIMEOUT_MS,
    private val log: (String) -> Unit = {},
) : Closeable {

    /** 最新一帧；[seq] 单调递增，MJPEG 客户端靠它等新帧。 */
    class Frame(val jpeg: ByteArray, val seq: Long)

    /** 请求行/头行超过长度上限。 */
    class LineTooLongException : Exception("line too long")

    @Volatile
    private var latest: Frame? = null
    private var seq = 0L
    private val frameLock = Object()
    private val closed = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    @Volatile
    var boundPort: Int = -1
        private set

    private val clients = AtomicInteger(0)

    /** 一个已占名额的连接。[writeStartedAtMillis] 非 0 表示正阻塞在写上。 */
    private class ClientState(val socket: Socket) {
        @Volatile
        var writeStartedAtMillis: Long = 0L
    }

    // 已占名额的连接登记表：close() 要能关掉全部 client（此前只关监听
    // socket，已连上的 MJPEG 连接在服务关闭后仍占名额、继续写帧），
    // watchdog 也靠它找写阻塞超时的连接。ConcurrentHashMap 的 keySet
    // 是 API 24+，用 map 本身登记。
    private val clientStates = java.util.concurrent.ConcurrentHashMap<Socket, ClientState>()

    /** 当前连接数（accept 线程与各 client 线程并发增减，必须原子）。 */
    val clientCount: Int get() = clients.get()

    /** 发布一帧（编码线程调用）。 */
    fun publish(jpeg: ByteArray) {
        synchronized(frameLock) {
            latest = Frame(jpeg, ++seq)
            frameLock.notifyAll()
        }
    }

    fun hasFrame(): Boolean = latest != null

    /** 绑定并开始接受连接；端口被占时抛异常，调用方负责降级提示。 */
    fun start() {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        serverSocket = socket
        boundPort = socket.localPort
        acceptThread = Thread({ acceptLoop(socket) }, "qplay-web-display").apply {
            isDaemon = true
            start()
        }
        Thread({ writeWatchdog() }, "qplay-web-watchdog").apply {
            isDaemon = true
            start()
        }
        log("WebDisplay: listening on 0.0.0.0:$boundPort (token required)")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { serverSocket?.close() }
        // 关掉全部已连 client：只关监听 socket 的话，MJPEG 长连接会继续
        // 占着名额写帧，clientCount 永不归零、采样也停不下来。关 socket
        // 能打断阻塞中的读/写，各 client 线程在 finally 里回收名额。
        clientStates.keys.forEach { runCatching { it.close() } }
        synchronized(frameLock) { frameLock.notifyAll() }
    }

    /**
     * 写阻塞看门狗：Socket 写没有超时（soTimeout 只管读），浏览器停读/
     * 断网半开时 MJPEG 写帧会无限阻塞，名额（上限 [MAX_CLIENTS]）被
     * 死连接占满且永不回收。周期检查每个连接的写开始时刻，超
     * [writeTimeoutMs] 就关 socket 打断写，finally 回收名额。
     * 静止画面无帧可写时 writeStartedAtMillis 为 0，不误杀活连接
     * （那条路径靠 streamMjpeg 的探活读发现断开）。
     */
    private fun writeWatchdog() {
        val intervalMs = (writeTimeoutMs / 2).coerceIn(50L, 1_000L)
        while (!closed.get()) {
            try {
                Thread.sleep(intervalMs)
            } catch (_: InterruptedException) {
                return
            }
            val now = System.currentTimeMillis()
            for (state in clientStates.values) {
                val startedAt = state.writeStartedAtMillis
                if (startedAt != 0L && now - startedAt > writeTimeoutMs) {
                    log("WebDisplay: closing client with blocked write " +
                        "(${now - startedAt}ms > ${writeTimeoutMs}ms)")
                    runCatching { state.socket.close() }
                }
            }
        }
    }

    /** 带写阻塞计时的写：watchdog 靠 [ClientState.writeStartedAtMillis] 判定。 */
    private fun writeGuarded(state: ClientState, out: OutputStream, vararg chunks: ByteArray) {
        state.writeStartedAtMillis = System.currentTimeMillis()
        try {
            for (chunk in chunks) out.write(chunk)
            out.flush()
        } finally {
            state.writeStartedAtMillis = 0L
        }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!closed.get()) {
            val client = try {
                socket.accept()
            } catch (e: Exception) {
                if (!closed.get()) log("WebDisplay: accept failed (${e.message})")
                return
            }
            // 连接数上限在 accept 处原子占位：超限直接关，不起线程。
            // MJPEG 每连接一条线程+持续写帧，无上限时局域网内可被刷爆。
            if (clients.incrementAndGet() > MAX_CLIENTS) {
                clients.decrementAndGet()
                log("WebDisplay: rejected client over limit $MAX_CLIENTS from ${client.inetAddress}")
                runCatching { client.close() }
                continue
            }
            val state = ClientState(client)
            clientStates[client] = state
            if (closed.get()) {
                // accept 与 close 竞态：close 已扫过登记表，这个连接要自己退。
                clientStates.remove(client)
                clients.decrementAndGet()
                runCatching { client.close() }
                return
            }
            Thread({ handle(client, state) }, "qplay-web-client").apply { isDaemon = true; start() }
        }
    }

    private fun handle(client: Socket, state: ClientState) {
        try {
            client.soTimeout = READ_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val out = client.getOutputStream()
            // 请求行/头行都有长度上限：无上限 readLine 可被一行超长数据撑爆内存。
            val requestLine = try {
                readBoundedLine(input, MAX_REQUEST_LINE_BYTES)
            } catch (_: LineTooLongException) {
                respondText(state, out, 414, "URI Too Long", "request line too long")
                return
            } ?: return
            val headers = HashMap<String, String>()
            while (true) {
                val line = try {
                    readBoundedLine(input, MAX_HEADER_LINE_BYTES)
                } catch (_: LineTooLongException) {
                    respondText(state, out, 431, "Request Header Fields Too Large", "header too long")
                    return
                } ?: break
                if (line.isEmpty()) break
                if (headers.size >= MAX_HEADERS) {
                    respondText(state, out, 431, "Request Header Fields Too Large", "too many headers")
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            val request = parseRequest(requestLine)
            if (request == null) {
                respondText(state, out, 400, "Bad Request", "bad request")
                return
            }
            if (!isAuthorized(request, headers, token)) {
                respondText(state, out, 401, "Unauthorized", "token required")
                log("WebDisplay: rejected unauthorized ${request.path} from ${client.inetAddress}")
                return
            }
            when (request.path) {
                "/" -> respondHtml(state, out, token)
                "/frame.jpg" -> {
                    val frame = latest
                    if (frame == null) respondText(state, out, 503, "Service Unavailable", "no frame yet")
                    else respondJpeg(state, out, frame.jpeg)
                }
                "/stream" -> streamMjpeg(client, state, out, input)
                else -> respondText(state, out, 404, "Not Found", "not found")
            }
        } catch (e: Exception) {
            // 浏览器关页/断网是常态，不刷错误日志。
            log("WebDisplay: client ended (${e.javaClass.simpleName})")
        } finally {
            clientStates.remove(client)
            clients.decrementAndGet()
            // 优雅关闭：先 FIN 再排空对端残余字节，直接 close 可能 RST 掉已发响应。
            // 排空有字节/时长上限：对端持续发数据时无上限排空会一直占着线程
            // （名额已先回收，这里防的是线程被拖住不退）。
            runCatching {
                client.shutdownOutput()
                client.soTimeout = 200
                val input = client.getInputStream()
                val buffer = ByteArray(1024)
                var drained = 0
                val deadline = System.currentTimeMillis() + DRAIN_TIMEOUT_MS
                while (drained < DRAIN_MAX_BYTES &&
                    System.currentTimeMillis() < deadline
                ) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    drained += n
                }
            }
            runCatching { client.close() }
        }
    }

    private fun streamMjpeg(client: Socket, state: ClientState, out: OutputStream, input: InputStream) {
        client.soTimeout = 0
        writeGuarded(
            state, out,
            ("HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n" +
                "Cache-Control: no-cache, no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
        )
        var lastSeq = -1L
        while (!closed.get()) {
            // 只等一个周期就出来探活：首帧还没来 / 画面静止时也不能无限等，
            // 否则死连接永远不被发现（见下）。
            val frame = synchronized(frameLock) {
                val current = latest
                if (!closed.get() && (current == null || current.seq == lastSeq)) {
                    frameLock.wait(FRAME_WAIT_MS)
                }
                latest
            }
            if (frame == null || frame.seq == lastSeq) {
                // 无新帧时也要探活：浏览器关页后若画面静止、一直不写帧，
                // 写失败永远不会发生，死连接会占着 clientCount 让采样停不下来。
                if (!probeAlive(client, input)) return
                continue
            }
            lastSeq = frame.seq
            writeGuarded(
                state, out,
                mjpegPartHeader(frame.jpeg.size),
                frame.jpeg,
                "\r\n".toByteArray(Charsets.US_ASCII),
            )
        }
    }

    /**
     * MJPEG 长连接探活：短超时试读 1 字节。超时=对端还连着（浏览器不会
     * 主动发数据）；EOF/异常=已断开。读到的杂字节直接丢弃。
     */
    private fun probeAlive(client: Socket, input: InputStream): Boolean {
        return try {
            client.soTimeout = PROBE_TIMEOUT_MS
            input.read() >= 0
        } catch (_: SocketTimeoutException) {
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { client.soTimeout = 0 }
        }
    }

    private fun respondText(state: ClientState, out: OutputStream, code: Int, reason: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        writeGuarded(
            state, out,
            ("HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                .toByteArray(Charsets.US_ASCII),
            bytes,
        )
    }

    private fun respondJpeg(state: ClientState, out: OutputStream, jpeg: ByteArray) {
        writeGuarded(
            state, out,
            ("HTTP/1.1 200 OK\r\nContent-Type: image/jpeg\r\n" +
                "Content-Length: ${jpeg.size}\r\nCache-Control: no-cache, no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
            jpeg,
        )
    }

    private fun respondHtml(state: ClientState, out: OutputStream, token: String) {
        val bytes = indexHtml(token).toByteArray(Charsets.UTF_8)
        writeGuarded(
            state, out,
            ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
                "Content-Length: ${bytes.size}\r\nCache-Control: no-cache, no-store\r\n" +
                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII),
            bytes,
        )
    }

    data class Request(val method: String, val path: String, val query: Map<String, String>)

    companion object {
        const val BOUNDARY = "qplayframe"
        /** MJPEG/HTTP 并发连接上限（够几个浏览器标签页，防局域网刷连接）。 */
        const val MAX_CLIENTS = 4
        const val MAX_REQUEST_LINE_BYTES = 8 * 1024
        const val MAX_HEADER_LINE_BYTES = 8 * 1024
        const val MAX_HEADERS = 64
        /** 单次写阻塞上限：正常帧写远小于此，超限即判定对端停读/半开。 */
        const val DEFAULT_WRITE_TIMEOUT_MS = 10_000L
        private const val DRAIN_MAX_BYTES = 64 * 1024
        private const val DRAIN_TIMEOUT_MS = 1_000L
        private const val READ_TIMEOUT_MS = 10_000
        private const val FRAME_WAIT_MS = 1_000L
        private const val PROBE_TIMEOUT_MS = 10

        /**
         * 读一行（\n 结尾，剥 \r），超过 [maxBytes] 抛 [LineTooLongException]，
         * 流在行首即 EOF 返回 null，行中 EOF 返回已读部分。
         */
        fun readBoundedLine(input: InputStream, maxBytes: Int): String? {
            val buffer = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) {
                    return if (buffer.size() == 0) null
                    else String(buffer.toByteArray(), Charsets.US_ASCII).trimEnd('\r')
                }
                if (b == '\n'.code) {
                    return String(buffer.toByteArray(), Charsets.US_ASCII).trimEnd('\r')
                }
                buffer.write(b)
                if (buffer.size() > maxBytes) throw LineTooLongException()
            }
        }

        /** 设置页显示/复制用的完整访问地址（含 token，只在本机 UI 出现）。 */
        fun accessUrl(host: String, port: Int, token: String): String =
            "http://$host:$port/?token=$token"

        /**
         * 从本机 IPv4 候选里挑局域网地址：优先 192.168/16（车机热点/家用路由
         * 最常见），其次 10/8、172.16/12，其它非回环非链路本地最后。
         * 无可用候选返回 null，调用方显示占位文案。
         */
        fun pickLanHost(candidates: List<String>): String? {
            fun score(host: String): Int {
                val parts = host.split('.').mapNotNull { it.toIntOrNull() }
                if (parts.size != 4 || parts.any { it !in 0..255 }) return -1
                return when {
                    parts[0] == 127 || parts[0] == 0 -> -1
                    parts[0] == 169 && parts[1] == 254 -> -1
                    parts[0] == 192 && parts[1] == 168 -> 3
                    parts[0] == 10 -> 2
                    parts[0] == 172 && parts[1] in 16..31 -> 1
                    else -> 0
                }
            }
            return candidates.filter { score(it) >= 0 }.maxByOrNull { score(it) }
        }

        /** 解析请求行 `GET /stream?token=x HTTP/1.1`；非法返回 null。 */
        fun parseRequest(requestLine: String): Request? {
            val parts = requestLine.trim().split(Regex("\\s+"))
            if (parts.size < 2 || parts[0] != "GET") return null
            val target = parts[1]
            if (!target.startsWith("/")) return null
            val qIndex = target.indexOf('?')
            val path = if (qIndex >= 0) target.substring(0, qIndex) else target
            val query = HashMap<String, String>()
            if (qIndex >= 0) {
                target.substring(qIndex + 1).split('&').forEach { pair ->
                    if (pair.isEmpty()) return@forEach
                    val eq = pair.indexOf('=')
                    val key = if (eq >= 0) pair.substring(0, eq) else pair
                    val value = if (eq >= 0) pair.substring(eq + 1) else ""
                    query[urlDecode(key)] = urlDecode(value)
                }
            }
            return Request(parts[0], path, query)
        }

        /** token 三选一：query / Bearer / X-Token。空 token 永不放行（防误配裸奔）。 */
        fun isAuthorized(request: Request, headers: Map<String, String>, token: String): Boolean {
            if (token.isEmpty()) return false
            val presented = request.query["token"]
                ?: headers["x-token"]
                ?: headers["authorization"]?.removePrefix("Bearer ")?.trim()
                ?: return false
            return MessageDigest.isEqual(
                presented.toByteArray(Charsets.UTF_8),
                token.toByteArray(Charsets.UTF_8),
            )
        }

        fun mjpegPartHeader(jpegSize: Int): ByteArray =
            ("--$BOUNDARY\r\nContent-Type: image/jpeg\r\n" +
                "Content-Length: $jpegSize\r\n\r\n").toByteArray(Charsets.US_ASCII)

        fun indexHtml(token: String): String =
            "<!DOCTYPE html><html lang=\"zh\"><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>QPlay Web 显示</title>" +
                "<style>body{margin:0;background:#000}img{width:100vw;height:100vh;object-fit:contain}</style>" +
                "</head><body><img src=\"/stream?token=${htmlEscape(token)}\" alt=\"QPlay\"></body></html>"

        const val DEFAULT_PORT = 18080
        const val DEFAULT_FPS = 15

        fun sanitizePort(value: Int): Int = if (value in 1024..65535) value else DEFAULT_PORT

        fun sanitizeFps(value: Int): Int = if (value in 1..30) value else DEFAULT_FPS

        fun generateToken(random: java.security.SecureRandom = java.security.SecureRandom()): String {
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            return buildString(8) { repeat(8) { append(alphabet[random.nextInt(alphabet.length)]) } }
        }

        private fun urlDecode(value: String): String =
            runCatching { URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)

        private fun htmlEscape(value: String): String = value
            .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace("\"", "&quot;")
    }
}
