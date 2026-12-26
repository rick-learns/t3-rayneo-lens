package com.ricklearns.neon.protocol

import com.ricklearns.neon.link.BleAuthenticator
import com.ricklearns.neon.link.PausedPages
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun framedStreamHandlesNoiseCrcFragmentationAndAck() {
        assertEquals(0x31c3, Crc16Xmodem.compute("123456789".toByteArray()))
        val frame = RayneoFrame(0x0d, 0xffff, byteArrayOf(8, 9), flags = 1, address = 23, slices = byteArrayOf(3, 4))
        val data = FrameCodec.encode(frame)
        val bad = data.copyOf().apply { this[lastIndex]++ }
        val stream = byteArrayOf(13, 7) + bad + data + FrameCodec.encode(FrameCodec.acknowledgement(frame))
        for (mtu in listOf(1, 3, 23, 100)) {
            val decoder = FrameCodec.StreamDecoder()
            val frames = FrameCodec.segment(stream, mtu).flatMap(decoder::append)
            assertEquals(2, frames.size)
            assertEquals(23, frames[0].address)
            assertArrayEquals(frame.slices, frames[0].slices)
            assertArrayEquals(frame.payload, frames[0].payload)
            assertEquals(65535, frames[1].sequence)
            assertTrue(frames[1].acknowledgement)
        }
    }

    @Test fun envelopeAndPairingBoundaries() {
        val payload = byteArrayOf(1, 2, 3, 4, 5, 6)
        val encoded = Pairing.encode(17, listOf(17 to payload))
        assertArrayEquals(payload, Pairing.fields(encoded)[17])
        assertEquals("01:02:03:04:05:06", BleAuthenticator.manufacturerAddress(byteArrayOf(6) + payload))
        assertNull(BleAuthenticator.manufacturerAddress(payload))
        val fallback = ByteArray(6) { 42 }
        assertArrayEquals(payload, BleAuthenticator.pairedPhone(ByteArray(7) + payload, fallback))
        assertArrayEquals(fallback, BleAuthenticator.pairedPhone(ByteArray(13), fallback))
        assertThrows(IllegalArgumentException::class.java) { BleAuthenticator.pairedPhone(ByteArray(12), fallback) }
        assertArrayEquals(payload, Pairing.phoneId("ffff010203040506"))
        assertThrows(IllegalArgumentException::class.java) { Pairing.fields(encoded.copyOf(5)) }
        assertThrows(IllegalArgumentException::class.java) { Proto.read(byteArrayOf(10, 2, 0)) }
        assertThrows(IllegalArgumentException::class.java) { Proto.read(ByteArray(11) { -1 }) }
        assertThrows(IllegalArgumentException::class.java) { Command(9, Envelope(3)).frame(1) }
        val gate = BleIdentityGate()
        assertFalse(gate.mtuReady())
        assertTrue(gate.servicesReady())
        assertTrue(gate.mtuReady())
        assertFalse(gate.mtuReady())
    }

    private fun parse(business: Int, type: Int, json: String = "", audio: ByteArray? = null) =
        EventParser.parse(RayneoFrame(business, 12, Envelope(type, json, audio).encode()))

    @Test fun onlyNativeAssistantAudioRoutesToVoice() {
        assertEquals(GlassesEvent.Wake(false), parse(13, 1))
        assertEquals(GlassesEvent.Wake(true), parse(13, 11))
        assertEquals(GlassesEvent.AssistantExit, parse(13, 8))
        assertNull(parse(13, 3))
        val packet = ByteArray(240) { it.toByte() }
        assertArrayEquals(packet, (parse(13, 3, audio = packet) as GlassesEvent.Audio).packet)
        assertNull(parse(0x17, 4, audio = packet))
        assertNull(parse(0x13, 4, audio = packet))
        assertEquals(GlassesEvent.Status(100, 4, null), parse(15, 1, """{"generalStatus":{"battery":111,"brightness":4}}"""))
        assertEquals(GlassesEvent.Status(61, null, "abc"), parse(9, 1, """{"BatteryLevel":61,"OsVersion":"abc"}"""))
    }

    @Test fun pausedPageCloseIsOncePerSidPerConnection() {
        fun page(sid: String) = parse(0x17, 11, """{"sid":"$sid","state":"paused"}""")
        assertNull(page("null"))
        assertNull(page(""))
        assertNull(parse(0x17, 11, """{"sid":"a","state":"active"}"""))
        repeat(2) {
            val pages = PausedPages()
            for (sid in listOf("a", "b")) {
                val paused = page(sid) as GlassesEvent.Paused
                val command = checkNotNull(pages.closeOnce(paused))
                assertEquals(0x17, command.business)
                assertEquals(3, command.envelope.type)
                assertEquals(sid, Json.parseToJsonElement(command.envelope.json).jsonObject.string("sid"))
                assertNull(pages.closeOnce(paused))
            }
        }
    }

    @Test fun nativeAnswerAndNotificationShapes() {
        val answer = Commands.assistantAnswer("turn", "device", "query", "answer")
        assertEquals(0x0d, answer.business)
        val wire = answer.frame(65536)
        assertEquals(0, wire.sequence)
        val envelope = Envelope.decode(wire.payload)
        assertEquals(32, envelope.type)
        val body = Json.parseToJsonElement(envelope.json).jsonObject
        assertEquals("turn", body.string("sid"))
        assertEquals("answer", body["answer"]!!.jsonObject.string("text"))
        assertTrue(body["answer"]!!.jsonObject["isFinal"]!!.jsonPrimitive.boolean)
        val commands = listOf(Commands.notificationSwitch(true), Commands.notification("Neon", "body"))
        assertTrue(commands.all { it.business == 0x15 && it.envelope.audio?.size == 0 })
        assertEquals(listOf(18, 2), commands.map { it.envelope.type })
    }
}
