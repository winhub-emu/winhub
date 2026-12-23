package com.winhub.hernandez.steamclient

import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads Steam's web files for the WebView. Paths are the ones Steam names (inside its Linux
 * environment). When the environment lives in this app's storage they are read directly from
 * [hostRoot]; otherwise they are asked from the bridge's file port.
 */
class SteamFiles(private val hostRoot: File?, private val filePort: Int) {
    class Opened(val stream: InputStream, val length: Long)

    fun open(guestPath: String): Opened? {
        if (guestPath.contains("/../")) return null
        if (hostRoot != null) {
            val f = File(hostRoot, guestPath.trimStart('/'))
            return if (f.isFile) Opened(FileInputStream(f), f.length()) else null
        }
        return try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", filePort), 2000)
            s.getOutputStream().apply { write((guestPath + "\n").toByteArray()); flush() }
            val din = DataInputStream(s.getInputStream())
            val lb = ByteArray(8); din.readFully(lb)
            val len = ByteBuffer.wrap(lb).order(ByteOrder.LITTLE_ENDIAN).long
            if (len < 0) { s.close(); null } else Opened(din, len)
        } catch (e: Exception) { null }
    }
}
