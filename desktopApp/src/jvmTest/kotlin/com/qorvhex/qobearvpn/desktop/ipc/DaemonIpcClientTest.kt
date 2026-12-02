package com.qorvhex.qobearvpn.desktop.ipc

import com.qorvhex.qobearvpn.model.ConnectionPhase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DaemonIpcClientTest {
    @Test
    fun `ping status stats logs and connect round-trip JSON`() {
        val seenRequests = mutableListOf<String>()
        val transport = object : IpcTransport {
            override fun request(jsonLine: String): String {
                seenRequests += jsonLine
                val req = Json.parseToJsonElement(jsonLine).jsonObject
                val id = req["id"]!!.jsonPrimitive.content
                return when (req["cmd"]!!.jsonPrimitive.content) {
                    "ping" -> """{"id":"$id","ok":true,"platform":"windows","version":"1.0.0"}"""
                    "connect" -> """{"id":"$id","ok":true,"state":"CONNECTING"}"""
                    "status" -> """{"id":"$id","ok":true,"state":"CONNECTED","server_ip":"1.2.3.4","tun_ip":"10.8.0.2","region":"iran","dpi_bypass":true,"error":"","profile_id":"nl-free-79"}"""
                    "stats" -> """{"id":"$id","ok":true,"bytes_in":1234,"bytes_out":567,"uptime_ms":8900}"""
                    "logs" -> """{"id":"$id","ok":true,"next_seq":3,"entries":[{"seq":2,"ts_ms":1000,"level":"INFO","tag":"OVPN","msg":"Connected"}]}"""
                    "disconnect" -> """{"id":"$id","ok":true,"state":"DISCONNECTED"}"""
                    else -> """{"id":"$id","ok":false,"error":"unknown"}"""
                }
            }
        }

        val client = DaemonIpcClient(transport)
        val ping = client.ping()
        assertEquals("windows", ping.platform)
        assertEquals("1.0.0", ping.version)

        val connectState = client.connect(
            DaemonConnectRequest(
                config = "client\nremote 1.2.3.4 1194",
                username = "user",
                password = "pass",
                region = "iran",
                dpiBypass = true,
                lanBypass = true,
                dns = listOf("1.1.1.1", "1.0.0.1"),
                assetsDir = "D:/code/bearvpn/app/src/main/assets",
                profileId = "nl-free-79",
                autoReconnect = true,
            )
        )
        assertEquals("CONNECTING", connectState)

        val connectJson = Json.parseToJsonElement(seenRequests[1]).jsonObject
        assertEquals("iran", connectJson["region"]!!.jsonPrimitive.content)
        assertTrue(connectJson["dpi_bypass"]!!.jsonPrimitive.boolean)
        assertTrue(connectJson["auto_reconnect"]!!.jsonPrimitive.boolean)
        assertEquals("nl-free-79", connectJson["profile_id"]!!.jsonPrimitive.content)
        assertEquals(2, connectJson["dns"]!!.jsonArray.size)

        val st = client.status()
        assertEquals("CONNECTED", st.state)
        assertEquals("1.2.3.4", st.serverIp)
        assertEquals("10.8.0.2", st.tunIp)
        assertEquals("nl-free-79", st.profileId)

        val stats = client.stats()
        assertEquals(1234L, stats.bytesIn)
        assertEquals(567L, stats.bytesOut)

        val logs = client.logs(since = 1)
        assertEquals(3L, logs.nextSeq)
        assertEquals(1, logs.entries.size)
        assertEquals("Connected", logs.entries[0].msg)

        assertEquals("DISCONNECTED", client.disconnect())
    }

    @Test
    fun `throws DaemonIpcException when ok is false`() {
        val transport = object : IpcTransport {
            override fun request(jsonLine: String): String =
                """{"id":"1","ok":false,"error":"AUTH_FAILED"}"""
        }
        val client = DaemonIpcClient(transport)
        val ex = assertFailsWith<DaemonIpcException> {
            client.status()
        }
        assertEquals("AUTH_FAILED", ex.message)
    }

    @Test
    fun `maps daemon state strings to ConnectionPhase`() {
        assertEquals(ConnectionPhase.CONNECTED, DaemonIpcTunnelEngine.mapDaemonState("CONNECTED"))
        assertEquals(ConnectionPhase.CONNECTING, DaemonIpcTunnelEngine.mapDaemonState("connecting"))
        assertEquals(ConnectionPhase.RECONNECTING, DaemonIpcTunnelEngine.mapDaemonState("RECONNECTING"))
        assertEquals(ConnectionPhase.DISCONNECTING, DaemonIpcTunnelEngine.mapDaemonState("DISCONNECTING"))
        assertEquals(ConnectionPhase.ERROR, DaemonIpcTunnelEngine.mapDaemonState("ERROR"))
        assertEquals(ConnectionPhase.DISCONNECTED, DaemonIpcTunnelEngine.mapDaemonState("DISCONNECTED"))
        assertEquals(ConnectionPhase.DISCONNECTED, DaemonIpcTunnelEngine.mapDaemonState("UNKNOWN"))
    }
}
