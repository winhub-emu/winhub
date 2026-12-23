package com.winhub.hernandez.steamclient

import java.io.ByteArrayOutputStream

/** Just enough protobuf for the handful of browser-link messages the Kotlin side handles itself. */
class PbWriter {
    private val out = ByteArrayOutputStream()

    private fun varint(v: Long) {
        var x = v
        while (true) {
            if (x and 0x7FL.inv() == 0L) { out.write(x.toInt()); return }
            out.write(((x and 0x7F) or 0x80).toInt())
            x = x ushr 7
        }
    }

    fun u(field: Int, v: Long) = apply { varint((field.toLong() shl 3)); varint(v) }
    fun b(field: Int, v: Boolean) = u(field, if (v) 1 else 0)
    fun bytes(field: Int, v: ByteArray) = apply { varint((field.toLong() shl 3) or 2); varint(v.size.toLong()); out.write(v) }
    fun s(field: Int, v: String) = bytes(field, v.toByteArray(Charsets.UTF_8))
    fun m(field: Int, v: PbWriter) = bytes(field, v.done())
    fun done(): ByteArray = out.toByteArray()
}

class PbField(val n: Int, val wire: Int, val v: Long, val b: ByteArray?) {
    val str: String get() = String(b ?: ByteArray(0), Charsets.UTF_8)
}

object Pb {
    fun parse(buf: ByteArray): List<PbField> {
        val r = ArrayList<PbField>()
        var p = 0
        fun varint(): Long {
            var s = 0; var x = 0L
            while (p < buf.size) {
                val c = buf[p++].toInt() and 0xFF
                x = x or ((c and 0x7F).toLong() shl s)
                if (c < 0x80) break
                s += 7
            }
            return x
        }
        while (p < buf.size) {
            val t = varint().toInt()
            val n = t ushr 3
            when (t and 7) {
                0 -> r.add(PbField(n, 0, varint(), null))
                1 -> { if (p + 8 > buf.size) return r; r.add(PbField(n, 1, 0, buf.copyOfRange(p, p + 8))); p += 8 }
                2 -> { val l = varint().toInt(); if (l < 0 || p + l > buf.size) return r; r.add(PbField(n, 2, 0, buf.copyOfRange(p, p + l))); p += l }
                5 -> { if (p + 4 > buf.size) return r; r.add(PbField(n, 5, 0, buf.copyOfRange(p, p + 4))); p += 4 }
                else -> return r
            }
        }
        return r
    }

    fun List<PbField>.u(n: Int, def: Long = 0): Long = firstOrNull { it.n == n && it.wire == 0 }?.v ?: def
    fun List<PbField>.s(n: Int): String = firstOrNull { it.n == n && it.wire == 2 }?.str ?: ""
}
