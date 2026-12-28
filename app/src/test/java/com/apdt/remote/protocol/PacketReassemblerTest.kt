package com.apdt.remote.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PacketReassemblerTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val info = bytes(0xAA, 8, 99, 1, 0x40, 0, 0xAA, 3) // 320x170: 0xAA inside the payload
    private val fill = bytes(0xAA, 5, 0, 0xFF, 0xFF)

    private fun run(stream: ByteArray, chunk: Int): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        val r = PacketReassembler { out += it }
        stream.toList().chunked(chunk).forEach { r.feed(it.toByteArray()) }
        return out
    }

    @Test
    fun splitsMixedStreamAtAnyChunkSize() {
        val stream = "# ".toByteArray() + info + "text\r\n# ".toByteArray() + fill + info
        for (chunk in 1..stream.size) {
            val out = run(stream, chunk)
            assertEquals("chunk $chunk", 3, out.size)
            assertArrayEquals(info, out[0])
            assertArrayEquals(fill, out[1])
            assertArrayEquals(info, out[2])
        }
    }

    @Test
    fun resyncsAfterGarbage() {
        val out = run(bytes(0xAA, 200, 3, 0xAA, 9, 77, 0xAA, 1) + fill, 4)
        assertEquals(1, out.size)
        assertArrayEquals(fill, out[0])
    }
}

class PacketReassemblerConsoleTest {
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
    private val fill = bytes(0xAA, 5, 0, 0xFF, 0xFF)

    @Test
    fun separatesConsoleTextFromPackets() {
        val packets = mutableListOf<ByteArray>()
        val console = StringBuilder()
        val r = PacketReassembler { packets += it }
        r.onConsole = { console.append(String(it, Charsets.US_ASCII)) }

        // A draw packet, then a device reply line, then another packet - all interleaved
        // in one TX stream the way the firmware actually sends them.
        val stream = fill + "BPUT ACK 4096\n".toByteArray() + fill + "# ".toByteArray()
        for (chunk in stream.toList().chunked(3)) r.feed(chunk.toByteArray())

        assertEquals(2, packets.size)
        assertEquals("BPUT ACK 4096\n# ", console.toString())
    }
}
