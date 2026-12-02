package com.qorvhex.qobearvpn.desktop.ipc

import com.sun.jna.platform.win32.Kernel32
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.atomic.AtomicLong

interface IpcTransport {
    fun request(jsonLine: String): String
}

class DaemonIpcException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class DaemonPingResult(
    val platform: String,
    val version: String,
)

data class DaemonConnectRequest(
    val config: String,
    val username: String,
    val password: String,
    val region: String,
    val dpiBypass: Boolean,
    val lanBypass: Boolean,
    val ipv6Block: Boolean = true,
    val dnsLeakProtection: Boolean = true,
    val dns: List<String> = emptyList(),
    val assetsDir: String = "",
    val profileId: String = "",
    val autoReconnect: Boolean = true,
)

data class DaemonStatusResult(
    val state: String,
    val serverIp: String = "",
    val tunIp: String = "",
    val region: String = "",
    val dpiBypass: Boolean = false,
    val error: String = "",
    val profileId: String = "",
)

data class DaemonStatsResult(
    val bytesIn: Long = 0L,
    val bytesOut: Long = 0L,
    val uptimeMs: Long = 0L,
)

data class DaemonLogEntry(
    val seq: Long,
    val tsMs: Long,
    val level: String,
    val tag: String,
    val msg: String,
)

data class DaemonLogsResult(
    val nextSeq: Long,
    val entries: List<DaemonLogEntry>,
)

/**
 * Line-delimited JSON IPC client talking to `qobear-daemon`:
 * - Windows: Named Pipe `\\.\pipe\qobear-vpn`
 * - macOS / Linux: Unix Domain Socket `/var/run/qobear.sock`
 */
class DaemonIpcClient(
    private val transport: IpcTransport = defaultTransport(),
) {
    private val seq = AtomicLong(1L)

    fun ping(): DaemonPingResult {
        val obj = call("ping") {}
        return DaemonPingResult(
            platform = obj.str("platform"),
            version = obj.str("version"),
        )
    }

    fun connect(req: DaemonConnectRequest): String {
        val obj = call("connect") {
            put("config", req.config)
            put("username", req.username)
            put("password", req.password)
            put("region", req.region)
            put("dpi_bypass", req.dpiBypass)
            put("lan_bypass", req.lanBypass)
            put("ipv6_block", req.ipv6Block)
            put("dns_leak_protection", req.dnsLeakProtection)
            put("auto_reconnect", req.autoReconnect)
            if (req.profileId.isNotBlank()) {
                put("profile_id", req.profileId)
            }
            put("dns", buildJsonArray { req.dns.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            if (req.assetsDir.isNotBlank()) {
                put("assets_dir", req.assetsDir)
            }
        }
        return obj.str("state")
    }

    fun disconnect(): String {
        val obj = call("disconnect") {}
        return obj.str("state")
    }

    fun status(): DaemonStatusResult {
        val obj = call("status") {}
        return DaemonStatusResult(
            state = obj.str("state"),
            serverIp = obj.str("server_ip"),
            tunIp = obj.str("tun_ip"),
            region = obj.str("region"),
            dpiBypass = obj["dpi_bypass"]?.jsonPrimitive?.booleanOrNull ?: false,
            error = obj.str("error"),
            profileId = obj.str("profile_id"),
        )
    }

    fun stats(): DaemonStatsResult {
        val obj = call("stats") {}
        return DaemonStatsResult(
            bytesIn = obj["bytes_in"]?.jsonPrimitive?.longOrNull ?: 0L,
            bytesOut = obj["bytes_out"]?.jsonPrimitive?.longOrNull ?: 0L,
            uptimeMs = obj["uptime_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
        )
    }

    fun logs(since: Long, limit: Int = 100): DaemonLogsResult {
        val obj = call("logs") {
            put("since", since)
            put("limit", limit)
        }
        val nextSeq = obj["next_seq"]?.jsonPrimitive?.longOrNull ?: since
        val entries = (obj["entries"] as? JsonArray)?.mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            DaemonLogEntry(
                seq = item["seq"]?.jsonPrimitive?.longOrNull ?: 0L,
                tsMs = item["ts_ms"]?.jsonPrimitive?.longOrNull ?: 0L,
                level = item.str("level"),
                tag = item.str("tag"),
                msg = item.str("msg"),
            )
        }.orEmpty()
        return DaemonLogsResult(nextSeq = nextSeq, entries = entries)
    }

    private inline fun call(
        cmd: String,
        crossinline builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
    ): JsonObject {
        val id = seq.getAndIncrement().toString()
        val payload = buildJsonObject {
            put("id", id)
            put("cmd", cmd)
            builder()
        }.toString()

        val rawResponse = try {
            transport.request(payload)
        } catch (e: DaemonIpcException) {
            throw e
        } catch (e: Exception) {
            throw DaemonIpcException("IPC request '$cmd' failed: ${e.message}", e)
        }

        val parsed = runCatching { Json.parseToJsonElement(rawResponse).jsonObject }.getOrElse { e ->
            throw DaemonIpcException("Malformed IPC JSON response for '$cmd': ${e.message}", e)
        }
        val ok = parsed["ok"]?.jsonPrimitive?.booleanOrNull ?: false
        if (!ok) {
            val err = parsed.str("error").ifBlank { "Daemon returned ok=false for '$cmd'" }
            throw DaemonIpcException(err)
        }
        return parsed
    }

    private fun JsonObject.str(key: String): String =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull.orEmpty()

    companion object {
        const val WINDOWS_PIPE_PATH = "\\\\.\\pipe\\qobear-vpn"
        const val UNIX_SOCKET_PATH = "/var/run/qobear.sock"

        fun defaultTransport(): IpcTransport {
            val os = System.getProperty("os.name").orEmpty().lowercase()
            return if (os.contains("win")) {
                WindowsNamedPipeTransport(WINDOWS_PIPE_PATH)
            } else {
                UnixDomainSocketTransport(UNIX_SOCKET_PATH)
            }
        }
    }
}

class WindowsNamedPipeTransport(
    private val pipePath: String = DaemonIpcClient.WINDOWS_PIPE_PATH,
    private val waitTimeoutMs: Int = 2000,
) : IpcTransport {
    override fun request(jsonLine: String): String {
        val deadline = System.currentTimeMillis() + waitTimeoutMs
        while (true) {
            try {
                RandomAccessFile(pipePath, "rw").use { pipe ->
                    val outBytes = (jsonLine + "\n").toByteArray(Charsets.UTF_8)
                    pipe.write(outBytes)
                    val buffer = ByteArrayOutputStream()
                    while (true) {
                        val b = pipe.read()
                        if (b == -1) break
                        if (b == '\n'.code) break
                        if (b != '\r'.code) buffer.write(b)
                    }
                    val resp = buffer.toByteArray().toString(Charsets.UTF_8).trim()
                    if (resp.isEmpty()) {
                        throw DaemonIpcException("Empty response from daemon pipe")
                    }
                    return resp
                }
            } catch (e: DaemonIpcException) {
                throw e
            } catch (e: FileNotFoundException) {
                val remaining = (deadline - System.currentTimeMillis()).toInt()
                if (remaining > 0 && runCatching { Kernel32.INSTANCE.WaitNamedPipe(pipePath, remaining.coerceAtMost(500)) }.getOrDefault(false)) {
                    continue
                }
                throw DaemonIpcException("Cannot reach QobearVPN daemon service ($pipePath): ${e.message}", e)
            } catch (e: Exception) {
                throw DaemonIpcException("Cannot reach QobearVPN daemon service ($pipePath): ${e.message}", e)
            }
        }
    }
}

class UnixDomainSocketTransport(
    private val socketPath: String = DaemonIpcClient.UNIX_SOCKET_PATH,
) : IpcTransport {
    private val lock = Any()

    override fun request(jsonLine: String): String = synchronized(lock) {
        try {
            val addr = UnixDomainSocketAddress.of(socketPath)
            SocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.connect(addr)
                val outBuf = ByteBuffer.wrap((jsonLine + "\n").toByteArray(Charsets.UTF_8))
                while (outBuf.hasRemaining()) {
                    channel.write(outBuf)
                }
                val readBuf = ByteBuffer.allocate(4096)
                val acc = ByteArrayOutputStream()
                while (true) {
                    readBuf.clear()
                    val n = channel.read(readBuf)
                    if (n <= 0) break
                    readBuf.flip()
                    var foundNewline = false
                    while (readBuf.hasRemaining()) {
                        val b = readBuf.get().toInt() and 0xFF
                        if (b == '\n'.code) {
                            foundNewline = true
                            break
                        }
                        if (b != '\r'.code) acc.write(b)
                    }
                    if (foundNewline) break
                }
                val resp = acc.toByteArray().toString(Charsets.UTF_8).trim()
                if (resp.isEmpty()) {
                    throw DaemonIpcException("Empty response from daemon socket")
                }
                resp
            }
        } catch (e: DaemonIpcException) {
            throw e
        } catch (e: Exception) {
            throw DaemonIpcException("Cannot reach QobearVPN daemon socket ($socketPath): ${e.message}", e)
        }
    }
}
