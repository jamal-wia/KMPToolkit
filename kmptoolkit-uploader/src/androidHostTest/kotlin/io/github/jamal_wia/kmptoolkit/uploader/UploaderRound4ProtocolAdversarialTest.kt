package io.github.jamal_wia.kmptoolkit.uploader

import io.github.jamal_wia.kmptoolkit.testsupport.TestHost
import io.github.jamal_wia.kmptoolkit.testsupport.PathSyntax
import androidx.work.ExistingWorkPolicy
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random
import io.github.jamal_wia.kmptoolkit.testsupport.TestFs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Round 4 (lifecycle chaos, resource starvation, contract lawyer) against the pieces that need no WorkManager: the
 * hand-off ledger as a protocol under real threads, the journal against files it cannot trust, and the multipart body
 * against empty parts. Every thread is joined with a bound, every loop is capped.
 */
class UploaderRound4ProtocolAdversarialTest {

    private val cleanup = mutableListOf<File>()
    private val servers = mutableListOf<ServerSocket>()

    @AfterTest
    fun cleanUp() {
        servers.forEach { runCatching { it.close() } }
        cleanup.forEach { it.deleteRecursively() }
    }

    private fun tempDir(): File = Files.createTempDirectory("uploader-r4-").toFile().also { cleanup += it }

    // --- the ledger as a protocol -----------------------------------------------------------------------------

    @Test
    fun `a hand-off in the replaced-job window is kept and leaves nothing that blocks the lease re-hand`() {
        val ledger = UploadHandOffLedger()
        // A finished serving; the engine's retry arrives and replaces it while A still unwinds.
        ledger.jobStarted("a")
        assertEquals(UploadHandOffLedger.Finish.FINISHED, ledger.finishServing("a", ledger.handOffsSeen("a"), false))
        assertEquals(ExistingWorkPolicy.REPLACE, ledger.policyForHandOff("a"))
        // B starts and closes before A's finally has run: two active jobs, so B leaves the item open.
        ledger.jobStarted("a")
        assertEquals(UploadHandOffLedger.Finish.LEFT_OPEN, ledger.finishServing("a", ledger.handOffsSeen("a"), false))
        // A third hand-off in that window is KEEP (WorkManager may still list B as running and drop it).
        assertEquals(ExistingWorkPolicy.KEEP, ledger.policyForHandOff("a"))
        ledger.jobEnded("a")
        ledger.jobEnded("a")
        // Nothing is left behind: the lease re-hand sees no entry and enqueues like a first hand-off.
        assertEquals(null, ledger.entry("a"))
        assertEquals(ExistingWorkPolicy.KEEP, ledger.policyForHandOff("a"))
    }

    private fun journalOn(root: File): Pair<OutcomeJournal, AndroidOutcomeStorage> {
        val storage = AndroidOutcomeStorage(File(root, "outcomes"), File(root, "partial"))
        return OutcomeJournal(storage) to storage
    }

    @Test
    fun `a failed rename after a good write leaves no partial file and reports the outcome as unprotected`() {
        val root: File = tempDir()
        val (journal, _) = journalOn(root)
        File(root, "outcomes").mkdirs()
        File(root, "partial").mkdirs()
        val outcomes = File(root, "outcomes")
        // A Windows ACL does not stop a file being renamed into a directory: there a directory has the entry's name.
        val windows: Boolean = TestHost.pathSyntax == PathSyntax.WINDOWS
        val inTheWay = File(outcomes, "item-1")
        val restore: AutoCloseable = if (windows) {
            inTheWay.mkdirs()
            AutoCloseable { inTheWay.delete() }
        } else {
            TestFs.makeUnwritable(outcomes)
        }
        try {
            val recorded: Boolean = journal.record("item-1", UploadResponse(201, emptyMap(), ByteArray(10), false))
            assertFalse(recorded, "a directory the rename cannot enter must not report the answer as journaled")
        } finally {
            restore.close()
        }
        assertEquals(emptyList(), File(root, "partial").listFiles()?.map { it.name }.orEmpty(), "partial file leaked")
        assertEquals(emptyList(), outcomes.listFiles()?.map { it.name }.orEmpty())
    }

    @Test
    fun `an unwritable leftovers directory reports the outcome as unprotected without throwing`() {
        val root: File = tempDir()
        val (journal, _) = journalOn(root)
        File(root, "outcomes").mkdirs()
        val partial = File(root, "partial").apply { mkdirs() }
        val restore: AutoCloseable = TestFs.makeUnwritable(partial)
        try {
            assertFalse(journal.record("item-1", UploadResponse(201, emptyMap(), ByteArray(10), false)))
        } finally {
            restore.close()
        }
        assertEquals(null, File(root, "outcomes").listFiles()?.firstOrNull())
    }

    @Test
    fun `a sweep over hundreds of damaged entries and one good one settles the good one and deletes the damage`() {
        val root: File = tempDir()
        val (journal, _) = journalOn(root)
        assertTrue(journal.record("item-good", UploadResponse(201, emptyMap(), ByteArray(3), false), attemptStamp = 1))
        val dir = File(root, "outcomes")
        val random = Random(4)
        repeat(400) { index -> File(dir, "bad-$index").writeBytes(ByteArray(random.nextInt(64)) { random.nextInt(256).toByte() }) }
        val settled = mutableListOf<String>()

        kotlinx.coroutines.runBlocking {
            kotlinx.coroutines.withTimeout(20_000) {
                journal.sweep { id, _, _, _ ->
                    settled += id
                    JournalSettleOutcome.LANDED
                }
            }
        }

        assertEquals(listOf("item-good"), settled)
        assertEquals(emptyList(), dir.listFiles()?.map { it.name }.orEmpty())
    }

    // --- multipart framing ---------------------------------------------------------------------------------------

    private fun serveOnceCapturing(captured: java.util.concurrent.atomic.AtomicReference<ByteArray>): ServerSocket {
        val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) }
        servers += server
        thread(isDaemon = true) {
            val socket: Socket = runCatching { server.accept() }.getOrNull() ?: return@thread
            socket.use {
                it.soTimeout = 20_000
                val raw = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                val input = it.getInputStream()
                while (true) {
                    val read: Int = runCatching { input.read(buffer) }.getOrDefault(-1)
                    if (read < 0) break
                    raw.write(buffer, 0, read)
                    val tail: String = String(raw.toByteArray().takeLast(8).toByteArray(), Charsets.ISO_8859_1)
                    if (tail.endsWith("0\r\n\r\n")) break
                }
                captured.set(raw.toByteArray())
                it.getOutputStream().write("HTTP/1.1 201 Created\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".encodeToByteArray())
                it.getOutputStream().flush()
            }
        }
        return server
    }

    /** The request's body with the chunked framing removed, read to the first zero-size chunk. */
    private fun dechunk(raw: ByteArray): Pair<String, String> {
        val text = String(raw, Charsets.ISO_8859_1)
        val headEnd: Int = text.indexOf("\r\n\r\n")
        val head: String = text.substring(0, headEnd)
        var position: Int = headEnd + 4
        val body = StringBuilder()
        while (true) {
            val lineEnd: Int = text.indexOf("\r\n", position)
            val size: Int = text.substring(position, lineEnd).trim().toInt(16)
            position = lineEnd + 2
            if (size == 0) break
            body.append(text, position, position + size)
            position += size + 2
        }
        return head to body.toString()
    }

    @Test
    fun `empty text values and empty file parts between full ones keep the body whole`() {
        val dir: File = tempDir()
        val empty = File(dir, "empty.bin").apply { writeBytes(ByteArray(0)) }
        val three = File(dir, "three.txt").apply { writeText("abc") }
        val captured = java.util.concurrent.atomic.AtomicReference<ByteArray>()
        val server: ServerSocket = serveOnceCapturing(captured)
        val request = UploadRequest(
            url = "http://127.0.0.1:${server.localPort}/u",
            fields = listOf(
                UploadField.Text("a", ""),
                UploadField.File("f", "e.bin", "application/octet-stream", empty.path),
                UploadField.Text("", "x"),
                UploadField.File("g", "z.txt", "text/plain", three.path),
                UploadField.Text("z", ""),
            ),
        )

        val outcome: MultipartOutcome = performMultipartUploadCapturing(request, 5_000, 5_000)

        assertEquals(UploadResult.Completed(201), outcome.result)
        val (head, body) = dechunk(captured.get())
        val boundary: String = Regex("boundary=(\\S+)").find(head)!!.groupValues[1]
        val expected: String = "--$boundary\r\nContent-Disposition: form-data; name=\"a\"\r\n\r\n\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"f\"; filename=\"e.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"\"\r\n\r\nx\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"g\"; filename=\"z.txt\"\r\nContent-Type: text/plain\r\n\r\nabc\r\n" +
            "--$boundary\r\nContent-Disposition: form-data; name=\"z\"\r\n\r\n\r\n" +
            "--$boundary--\r\n"
        assertEquals(expected, body)
    }

    @Test
    fun `a file that grows while it is sent never reports more than whole progress`() {
        val dir: File = tempDir()
        val growing = File(dir, "grow.bin").apply { writeBytes(ByteArray(1000)) }
        val captured = java.util.concurrent.atomic.AtomicReference<ByteArray>()
        val server: ServerSocket = serveOnceCapturing(captured)
        val grown = AtomicBoolean(false)
        val fractions = mutableListOf<Float>()
        val request = UploadRequest(
            url = "http://127.0.0.1:${server.localPort}/u",
            fields = listOf(UploadField.Text("a", "b"), UploadField.File("f", "g.bin", "application/octet-stream", growing.path)),
        )

        val outcome: MultipartOutcome = performMultipartUploadCapturing(
            request, 5_000, 5_000,
            onWholePercent = { fraction ->
                synchronized(fractions) { fractions += fraction }
                // The first progress signal arrives while the file is being read: append to it now.
                if (grown.compareAndSet(false, true)) growing.appendBytes(ByteArray(200_000))
            },
        )

        assertEquals(UploadResult.Completed(201), outcome.result)
        synchronized(fractions) {
            assertTrue(fractions.all { it in 0f..1f }, "progress left 0..1: $fractions")
            assertTrue(fractions.zipWithNext().all { (a, b) -> b >= a }, "progress went backwards: $fractions")
        }
    }

    private fun answerWith(raw: String): ServerSocket {
        val server = ServerSocket().apply { bind(InetSocketAddress(InetAddress.getLoopbackAddress(), 0)) }
        servers += server
        thread(isDaemon = true) {
            val socket: Socket = runCatching { server.accept() }.getOrNull() ?: return@thread
            socket.use {
                it.soTimeout = 20_000
                val input = it.getInputStream()
                val buffer = ByteArray(8192)
                var tail = ""
                while (!tail.endsWith("0\r\n\r\n")) {
                    val read: Int = runCatching { input.read(buffer) }.getOrDefault(-1)
                    if (read < 0) break
                    tail = (tail + String(buffer, 0, read, Charsets.ISO_8859_1)).takeLast(16)
                }
                it.getOutputStream().write(raw.encodeToByteArray())
                it.getOutputStream().flush()
            }
        }
        return server
    }

    @Test
    fun `a redirect that sends a body keeps it or says it lost it`() {
        val server: ServerSocket = answerWith("HTTP/1.1 302 Found\r\nLocation: /elsewhere\r\nContent-Length: 5\r\nConnection: close\r\n\r\nmoved")
        val request = UploadRequest(url = "http://127.0.0.1:${server.localPort}/u", fields = listOf(UploadField.Text("a", "b")))

        val outcome: MultipartOutcome = performMultipartUploadCapturing(request, 5_000, 5_000)

        val response: UploadResponse = outcome.response ?: fail("no response captured")
        assertTrue(String(response.body()) == "moved" || response.isBodyTruncated, "body ${String(response.body())}, truncated=${response.isBodyTruncated}")
    }
}
