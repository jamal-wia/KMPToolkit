package io.github.jamal_wia.kmptoolkit.uploader

import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertTrue

/**
 * The server's view of whether the client let go of each connection, the same on every host: a leaked socket is
 * invisible to a count of open files (and Windows offers no count of a process's descriptors).
 *
 * [accept] records every connection; [Connection.awaitClientClose] half-closes the server's side (so a client
 * that reads until the server closes still finishes) and then reads until the client's end of stream or reset.
 * The wait is a hang bound: a client that keeps its socket makes [assertAllClosed] fail.
 */
internal class ServerSideSockets {

    private val connections = ConcurrentLinkedQueue<Connection>()

    /** One accepted connection and the thread that serves it. */
    internal class Connection(val socket: Socket) {
        val ended = CountDownLatch(1)

        /** Written before [ended] is counted down, read only after it: the latch publishes it. */
        var clientClosed: Boolean = false

        fun awaitClientClose() {
            try {
                socket.soTimeout = CLOSE_BOUND_MILLIS
                runCatching { socket.shutdownOutput() } // fails only on a socket the client already reset
                val input = socket.getInputStream()
                val buffer = ByteArray(16 * 1024)
                while (input.read(buffer) >= 0) Unit
                clientClosed = true
            } catch (e: SocketTimeoutException) {
                clientClosed = false
            } catch (e: IOException) {
                clientClosed = true // a reset: the client is gone
            } finally {
                ended.countDown()
            }
        }
    }

    /** Serves [server] until it is closed: [handle] runs on the connection's own thread, then the client's close is awaited. */
    fun serve(server: ServerSocket, handle: (Socket) -> Unit) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket: Socket = runCatching { server.accept() }.getOrNull() ?: return@thread
                val connection = Connection(socket)
                connections += connection
                thread(isDaemon = true) {
                    socket.use {
                        try {
                            handle(it)
                        } finally {
                            connection.awaitClientClose()
                        }
                    }
                }
            }
        }
    }

    /**
     * Asserts that the client closed every connection it made to [server]. A last connection of our own marks
     * the end of the accept queue (it is served in order), so none made before this call is still waiting.
     */
    fun assertAllClosed(server: ServerSocket) {
        val marker: Int = Socket(server.inetAddress.takeUnless { it.isAnyLocalAddress } ?: java.net.InetAddress.getLoopbackAddress(), server.localPort)
            .use { it.localPort }
        awaitCondition(CLOSE_BOUND_MILLIS.toLong(), "the server to accept the marker connection") {
            connections.any { it.socket.port == marker }
        }
        val all: List<Connection> = connections.toList()
        all.forEach { connection ->
            assertTrue(
                connection.ended.await(2L * CLOSE_BOUND_MILLIS, TimeUnit.MILLISECONDS),
                "the server never finished with the connection from port ${connection.socket.port}",
            )
        }
        val leaked: List<Int> = all.filterNot { it.clientClosed }.map { it.socket.port }
        assertTrue(leaked.isEmpty(), "${leaked.size} of ${all.size} connections were never closed by the client: ports $leaked")
    }

    private companion object {
        const val CLOSE_BOUND_MILLIS: Int = 60_000
    }
}
