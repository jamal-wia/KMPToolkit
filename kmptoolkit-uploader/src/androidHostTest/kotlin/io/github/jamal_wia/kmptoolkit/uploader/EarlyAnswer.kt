package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import java.net.Socket

/**
 * Called by a test server that has answered before reading the whole request, right before it closes. A Windows
 * close with unread data resets the connection, and the Windows stack then throws away what the client had already
 * received, the answer included, so there is nothing a client could report. On a Windows host the server therefore
 * ends its side and takes the rest of the body; elsewhere it closes with the body unread.
 */
internal fun Socket.finishEarlyAnswer() {
    if (TestHost.pathSyntax == PathSyntax.POSIX) return
    soTimeout = 20_000 // hang bound only
    shutdownOutput()
    val sink = ByteArray(64 * 1024)
    runCatching { while (getInputStream().read(sink) >= 0) Unit }
}
