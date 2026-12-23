package com.winhub.hernandez.store

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** A binary VDF map: ordered entries whose values are [BNode], [String], [Int] (int32) or [BRaw] (kept as read). */
internal class BNode {
    val entries: MutableList<Pair<String, Any>> = ArrayList()

    fun get(key: String): Any? = entries.firstOrNull { it.first.equals(key, true) }?.second
    fun node(key: String): BNode? = get(key) as? BNode

    /** Replaces the value of [key] (matched without case) in place, or adds it at the end. */
    fun set(key: String, value: Any) {
        val i = entries.indexOfFirst { it.first.equals(key, true) }
        if (i >= 0) entries[i] = entries[i].first to value else entries.add(key to value)
    }
}

/** A value of a type this reader does not interpret, written back byte for byte. */
internal class BRaw(val type: Int, val bytes: ByteArray)

/** Steam's binary VDF (shortcuts.vdf): 0x00 map, 0x01 string, 0x02 int32, 0x08 end of map; other types kept raw. */
internal object BinaryVdf {
    fun parse(bytes: ByteArray): BNode? {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val root = BNode()
        return if (readMap(b, root)) root else null
    }

    private fun readMap(b: ByteBuffer, node: BNode): Boolean {
        while (b.hasRemaining()) {
            val type = b.get().toInt() and 0xff
            if (type == 0x08) return true
            val key = readString(b) ?: return false
            when (type) {
                0x00 -> {
                    val child = BNode()
                    if (!readMap(b, child)) return false
                    node.entries.add(key to child)
                }
                0x01 -> node.entries.add(key to (readString(b) ?: return false))
                0x02 -> {
                    if (b.remaining() < 4) return false
                    node.entries.add(key to b.int)
                }
                0x03, 0x04, 0x06 -> node.entries.add(key to BRaw(type, take(b, 4) ?: return false))
                0x07, 0x0A -> node.entries.add(key to BRaw(type, take(b, 8) ?: return false))
                0x05 -> {
                    // UTF-16 string up to and including its two-byte terminator.
                    val start = b.position()
                    var end = -1
                    while (b.remaining() >= 2) {
                        if (b.short.toInt() == 0) { end = b.position(); break }
                    }
                    if (end < 0) return false
                    val raw = ByteArray(end - start)
                    b.position(start)
                    b.get(raw)
                    node.entries.add(key to BRaw(type, raw))
                }
                else -> return false
            }
        }
        // A file may end without the final end-of-map byte.
        return true
    }

    private fun take(b: ByteBuffer, n: Int): ByteArray? {
        if (b.remaining() < n) return null
        return ByteArray(n).also { b.get(it) }
    }

    private fun readString(b: ByteBuffer): String? {
        val start = b.position()
        while (b.hasRemaining()) {
            if (b.get().toInt() == 0) {
                val len = b.position() - start - 1
                val raw = ByteArray(len)
                b.position(start)
                b.get(raw)
                b.get() // terminator
                return String(raw, Charsets.UTF_8)
            }
        }
        return null
    }

    fun toBytes(root: BNode): ByteArray {
        val out = ByteArrayOutputStream()
        writeMap(root, out)
        out.write(0x08)
        return out.toByteArray()
    }

    private fun writeMap(node: BNode, out: ByteArrayOutputStream) {
        for ((key, value) in node.entries) {
            when (value) {
                is BNode -> {
                    out.write(0x00); writeString(key, out)
                    writeMap(value, out)
                    out.write(0x08)
                }
                is String -> { out.write(0x01); writeString(key, out); writeString(value, out) }
                is Int -> {
                    out.write(0x02); writeString(key, out)
                    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array())
                }
                is BRaw -> { out.write(value.type); writeString(key, out); out.write(value.bytes) }
            }
        }
    }

    private fun writeString(s: String, out: ByteArrayOutputStream) {
        out.write(s.toByteArray(Charsets.UTF_8))
        out.write(0)
    }
}
