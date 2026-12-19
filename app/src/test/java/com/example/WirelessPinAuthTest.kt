package com.example

import com.example.link.LinkRole
import com.example.link.WirelessLinkTransport
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class WirelessPinAuthTest {

    private fun sendJsonFrameAndReadResponse(port: Int, payload: JSONObject): JSONObject {
        Socket("127.0.0.1", port).use { sock ->
            sock.soTimeout = 3000
            val dos = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))
            val dis = DataInputStream(BufferedInputStream(sock.getInputStream()))
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            dos.writeByte(0x01)
            dos.writeInt(bytes.size)
            dos.write(bytes)
            dos.flush()

            val respType = dis.readByte()
            assertEquals("Expected FRAME_JSON (0x01)", 0x01.toByte(), respType)
            val respLen = dis.readInt()
            assertTrue("Response length must be positive", respLen > 0)
            val respBytes = ByteArray(respLen)
            dis.readFully(respBytes)
            return JSONObject(String(respBytes, Charsets.UTF_8))
        }
    }

    @Test
    fun `default transport rejects empty PIN for both HELLO_INVITE_JOIN and HELLO_AUTH`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val peerConnected = AtomicBoolean(false)
        val reverseInviteFired = AtomicBoolean(false)

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = { },
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> peerConnected.set(true) },
            onPeerDisconnected = { },
            onRttUpdated = { },
            onReverseJoinInvitedWithPin = { _, _, _ -> reverseInviteFired.set(true) },
            canAcceptReverseInvite = { true }
        )

        try {
            assertTrue("requirePinAuth must default to true", transport.requirePinAuth)
            val port = transport.startHosting(
                deviceName = "HostPromptDisplay",
                role = LinkRole.PROMPT_DISPLAY,
                pin = "482917",
                projectNameProvider = { "FieldworkProject" },
                preferredPort = 0,
                hasActiveProjectProvider = { false }
            )
            assertTrue("Host must bind a valid TCP port", port > 0)

            val inviteResp = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_INVITE_JOIN")
                    put("pin", "")
                    put("inviterPort", 45123)
                    put("inviterPin", "999999")
                }
            )
            assertEquals("HELLO_REJECT", inviteResp.optString("type"))

            val authResp = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_AUTH")
                    put("pin", "")
                    put("deviceName", "inert-probe")
                    put("protocolVersion", 2)
                }
            )
            assertEquals("HELLO_REJECT", authResp.optString("type"))

            assertFalse("onPeerConnected must not fire on empty PIN", peerConnected.get())
            assertFalse("onReverseJoinInvitedWithPin must not fire on empty PIN", reverseInviteFired.get())
        } finally {
            transport.disconnect(notifyPeer = false)
            scope.cancel()
        }
    }

    @Test
    fun `isPinValid rejects empty expectedPin empty submittedPin and wrong PINs while accepting exact 6-digit PIN`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = { },
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> },
            onPeerDisconnected = { },
            onRttUpdated = { }
        )

        try {
            // Before hosting (expectedPin is empty), requirePinAuth=true must reject both empty and non-empty PINs
            assertFalse("Empty expectedPin must reject empty submittedPin", transport.isPinValid(""))
            assertFalse("Empty expectedPin must reject non-empty submittedPin", transport.isPinValid("482917"))

            val emptyPinPort = transport.startHosting(
                deviceName = "EmptyPinHost",
                role = LinkRole.CONTROLLER,
                pin = "",
                projectNameProvider = { "P" },
                preferredPort = 0
            )
            assertTrue(emptyPinPort > 0)
            assertFalse("Hosting with empty PIN must still reject empty submittedPin", transport.isPinValid(""))
            assertFalse("Hosting with empty PIN must still reject arbitrary submittedPin", transport.isPinValid("123456"))

            val port = transport.startHosting(
                deviceName = "PinHost",
                role = LinkRole.CONTROLLER,
                pin = "482917",
                projectNameProvider = { "P" },
                preferredPort = 0
            )
            assertTrue(port > 0)
            assertFalse("Empty submittedPin must be rejected", transport.isPinValid(""))
            assertFalse("Whitespace submittedPin must be rejected", transport.isPinValid("   "))
            assertFalse("Wrong 6-digit PIN must be rejected", transport.isPinValid("482918"))
            assertFalse("Prefix PIN must be rejected", transport.isPinValid("48291"))
            assertFalse("Longer PIN must be rejected", transport.isPinValid("4829170"))
            assertTrue("Exact 6-digit PIN must be accepted", transport.isPinValid("482917"))
            assertTrue("Exact 6-digit PIN with surrounding spaces must be accepted", transport.isPinValid(" 482917 "))
        } finally {
            transport.disconnect(notifyPeer = false)
            scope.cancel()
        }
    }

    @Test
    fun `repeated failed attempts across HELLO_AUTH and HELLO_INVITE_JOIN trigger lockout and recover after cooldown`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fakeClock = AtomicLong(10_000L)
        val connectedLatch = CountDownLatch(1)
        val reverseInviteFired = AtomicBoolean(false)

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = { },
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> connectedLatch.countDown() },
            onPeerDisconnected = { },
            onRttUpdated = { },
            onReverseJoinInvitedWithPin = { _, _, _ -> reverseInviteFired.set(true) },
            canAcceptReverseInvite = { true }
        ).apply {
            clockMillisProvider = { fakeClock.get() }
            pinLockoutDurationMs = 30_000L
        }

        try {
            val port = transport.startHostingAsync(
                deviceName = "HostLockout",
                role = LinkRole.PROMPT_DISPLAY,
                pin = "482917",
                projectNameProvider = { "FieldworkProject" },
                preferredPort = 0,
                hasActiveProjectProvider = { false }
            )
            assertTrue(port > 0)

            // 5 consecutive failed attempts mixed across HELLO_INVITE_JOIN and HELLO_AUTH
            for (attempt in 1..WirelessLinkTransport.MAX_CONSECUTIVE_PIN_FAILURES) {
                val payload = if (attempt % 2 == 1) {
                    JSONObject().apply {
                        put("type", "HELLO_INVITE_JOIN")
                        put("pin", "11111$attempt")
                        put("inviterPort", 45123)
                        put("inviterPin", "999999")
                    }
                } else {
                    JSONObject().apply {
                        put("type", "HELLO_AUTH")
                        put("pin", "22222$attempt")
                        put("deviceName", "probe-$attempt")
                    }
                }
                val resp = sendJsonFrameAndReadResponse(port, payload)
                assertEquals("HELLO_REJECT", resp.optString("type"))
            }

            assertTrue("Transport must be locked out after 5 consecutive failures", transport.isPinAuthLockedOut())

            // During lockout, even the exact valid PIN must be rejected for both HELLO_INVITE_JOIN and HELLO_AUTH
            val lockedInvite = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_INVITE_JOIN")
                    put("pin", "482917")
                    put("inviterPort", 45123)
                    put("inviterPin", "999999")
                }
            )
            assertEquals("HELLO_REJECT", lockedInvite.optString("type"))
            assertFalse("Reverse invite must not fire while locked out", reverseInviteFired.get())

            val lockedAuth = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_AUTH")
                    put("pin", "482917")
                    put("deviceName", "LegitPeer")
                }
            )
            assertEquals("HELLO_REJECT", lockedAuth.optString("type"))
            assertEquals("Peer must not connect while locked out", 1L, connectedLatch.count)

            // Advance clock past lockout window -> valid PIN succeeds cleanly
            fakeClock.addAndGet(30_001L)
            assertFalse("Lockout must clear once cooldown elapses", transport.isPinAuthLockedOut())

            val acceptedAuth = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_AUTH")
                    put("pin", "482917")
                    put("deviceName", "LegitPeer")
                    put("udpAudioPort", 0)
                }
            )
            assertEquals("HELLO_ACCEPT", acceptedAuth.optString("type"))
            assertTrue("Legitimate peer should connect after cooldown", connectedLatch.await(2, TimeUnit.SECONDS))
        } finally {
            transport.disconnect(notifyPeer = false)
            scope.cancel()
        }
    }

    @Test
    fun `HELLO_INVITE_JOIN with valid 6-digit PIN succeeds and forwards inviterPin`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val inviteLatch = CountDownLatch(1)
        var capturedPort = 0
        var capturedInviterPin = ""

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = { },
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> },
            onPeerDisconnected = { },
            onRttUpdated = { },
            onReverseJoinInvitedWithPin = { _, port, inviterPin ->
                capturedPort = port
                capturedInviterPin = inviterPin
                inviteLatch.countDown()
            },
            canAcceptReverseInvite = { true }
        )

        try {
            val port = transport.startHostingAsync(
                deviceName = "BlankTablet",
                role = LinkRole.PROMPT_DISPLAY,
                pin = "739204",
                projectNameProvider = { "待选字表" },
                preferredPort = 0,
                hasActiveProjectProvider = { false }
            )
            assertTrue(port > 0)

            val resp = sendJsonFrameAndReadResponse(
                port,
                JSONObject().apply {
                    put("type", "HELLO_INVITE_JOIN")
                    put("pin", "739204")
                    put("inviterPort", 45123)
                    put("inviterPin", "618293")
                }
            )
            assertEquals("INVITE_ACK", resp.optString("type"))
            assertTrue("Reverse invite callback must fire on valid PIN", inviteLatch.await(2, TimeUnit.SECONDS))
            assertEquals(45123, capturedPort)
            assertEquals("618293", capturedInviterPin)
        } finally {
            transport.disconnect(notifyPeer = false)
            scope.cancel()
        }
    }

    @Test
    fun `pin lockout is scoped per peer IP and HELLO_INVITE_JOIN rejects invalid inviterPin`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val fakeClock = AtomicLong(20_000L)
        val reverseInviteFired = AtomicBoolean(false)

        val transport = WirelessLinkTransport(
            scope = scope,
            onJsonMessage = { },
            onUdpAudioTelemetry = { _, _, _ -> },
            onPeerConnected = { _, _ -> },
            onPeerDisconnected = { },
            onRttUpdated = { },
            onReverseJoinInvitedWithPin = { _, _, _ -> reverseInviteFired.set(true) },
            canAcceptReverseInvite = { true }
        ).apply {
            clockMillisProvider = { fakeClock.get() }
            pinLockoutDurationMs = 30_000L
        }

        try {
            val port = transport.startHostingAsync(
                deviceName = "HostPerIp",
                role = LinkRole.PROMPT_DISPLAY,
                pin = "739204",
                projectNameProvider = { "P" },
                preferredPort = 0,
                hasActiveProjectProvider = { false }
            )
            assertTrue(port > 0)

            // Exhaust failures from peer A only
            for (i in 1..WirelessLinkTransport.MAX_CONSECUTIVE_PIN_FAILURES) {
                transport.evaluatePinAttempt("00000$i", peerIp = "192.168.1.50")
            }
            assertTrue(transport.isPinAuthLockedOut(peerIp = "192.168.1.50"))
            assertFalse(transport.isPinAuthLockedOut(peerIp = "192.168.1.51"))
            assertEquals(
                WirelessLinkTransport.PinAttemptResult.LOCKED_OUT,
                transport.evaluatePinAttempt("739204", peerIp = "192.168.1.50")
            )
            assertEquals(
                WirelessLinkTransport.PinAttemptResult.ACCEPTED,
                transport.evaluatePinAttempt("739204", peerIp = "192.168.1.51")
            )

            // Empty or non-6-digit inviterPin must be rejected with HELLO_REJECT
            for (badInviterPin in listOf("", "123", "12ab56")) {
                val resp = sendJsonFrameAndReadResponse(
                    port,
                    JSONObject().apply {
                        put("type", "HELLO_INVITE_JOIN")
                        put("pin", "739204")
                        put("inviterPort", 45123)
                        put("inviterPin", badInviterPin)
                    }
                )
                assertEquals("HELLO_REJECT", resp.optString("type"))
            }
            assertFalse("Reverse invite must not fire for invalid inviterPin", reverseInviteFired.get())
        } finally {
            transport.disconnect(notifyPeer = false)
            scope.cancel()
        }
    }
}
