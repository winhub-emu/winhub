package com.winhub.hernandez.steamclient

import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * The socket to the bridge library loaded into Steam. Frames both ways:
 * [u32 payload size][u32 command][u32 browser handle][payload], little endian.
 */
class SteamLink(
    private val port: Int,
    private val onState: (String) -> Unit,
    private val onFrame: (cmd: Int, handle: Int, payload: ByteArray) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    @Volatile private var out: OutputStream? = null
    @Volatile private var closed = false
    private var socket: Socket? = null

    fun start() {
        Thread({
            while (!closed) {
                try {
                    val s = Socket()
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress("127.0.0.1", port), 1000)
                    socket = s
                    out = s.getOutputStream()
                    main.post { onState("connected") }
                    read(s.getInputStream())
                } catch (e: Exception) {
                    if (out != null) main.post { onState("lost") }
                }
                out = null
                try { socket?.close() } catch (_: Exception) {}
                if (!closed) Thread.sleep(500)
            }
        }, "blsteam-link").start()
    }

    private fun read(input: InputStream) {
        val din = DataInputStream(input)
        val hdr = ByteArray(12)
        while (!closed) {
            din.readFully(hdr)
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            val size = bb.int; val cmd = bb.int; val handle = bb.int
            if (size < 0 || size > 0x2000000) throw IllegalStateException("frame size $size")
            val payload = ByteArray(size)
            din.readFully(payload)
            main.post { onFrame(cmd, handle, payload) }
        }
    }

    fun send(cmd: Int, handle: Int, payload: ByteArray) {
        val frame = ByteBuffer.allocate(12 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        frame.putInt(payload.size).putInt(cmd).putInt(handle).put(payload)
        if (closed) return
        try {
            writer.execute {
                try { out?.let { it.write(frame.array()); it.flush() } } catch (_: Exception) {}
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    fun close() {
        if (closed) return
        closed = true
        try { writer.execute { try { socket?.close() } catch (_: Exception) {} } } catch (_: Exception) {}
        writer.shutdown()
    }
}
