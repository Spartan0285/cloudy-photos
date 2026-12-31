package com.adam.photoframe.airplay

import java.net.Socket

/** Close accepted clients too, including accepts racing with session shutdown. */
internal class SessionClients {
    private val sockets = mutableSetOf<Socket>()
    private var closed = false

    @Synchronized fun add(socket: Socket): Boolean {
        if (!closed) return sockets.add(socket)
        runCatching { socket.close() }
        return false
    }

    @Synchronized fun release(socket: Socket) {
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    @Synchronized fun close() {
        closed = true
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}
