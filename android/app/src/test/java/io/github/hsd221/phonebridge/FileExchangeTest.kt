package io.github.hsd221.phonebridge

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

class FileExchangeTest {
    private val id = "a2d659a5-8669-46c4-993d-f0508b6e922d"
    private fun frame(index: Int, vararg bytes: Byte) = ByteBuffer.allocate(40 + bytes.size)
        .put(id.toByteArray(Charsets.US_ASCII)).putInt(index).put(bytes).array().toByteString()

    private fun exchange(limit: Long, ensure: () -> Unit = {}, reply: (ByteString) -> ByteString): FileExchange {
        lateinit var transfer: FileExchange
        transfer = FileExchange(id, { transfer.receive(reply(it)); true }, limit, ensure)
        return transfer
    }

    private fun denied(code: String, action: suspend () -> Unit) {
        val error = assertThrows(ToolFailure::class.java) { runBlocking { withTimeout(3000) { action() } } }
        assertEquals(code, error.code)
    }

    @Test fun binaryFramesAndReceiptsRoundTripAtTheExactLimit() = runBlocking {
        withTimeout(3000) {
            val data = ByteArray(256 * 1024 + 13) { it.toByte() }
            val size = data.size.toLong()
            val frames = mutableListOf<ByteString>()
            val upload = exchange(size) { packet ->
                assertEquals(frame(frames.size), packet.substring(0, 40))
                frames.add(packet)
                packet.substring(0, 40)
            }
            upload.send(data.inputStream(), size)
            assertEquals(listOf(256 * 1024, 13, 0), frames.map { it.size - 40 })
            var index = 0
            val download = exchange(size) { request ->
                assertEquals(frame(index), request)
                frames[index++]
            }
            val output = ByteArrayOutputStream()
            download.download(output)
            assertEquals(frames.size, index)
            assertArrayEquals(data, output.toByteArray())
            val hash = MessageDigest.getInstance("SHA-256").digest(data).toByteString().hex()
            for (transfer in listOf(upload, download)) {
                val receipt = transfer.receipt(null)
                assertEquals(size, receipt.getLong("sizeBytes"))
                assertEquals(hash, receipt.getString("sha256"))
                assertFalse(receipt.getBoolean("thumbnail"))
            }
        }
    }

    @Test fun sizeIsEnforcedBeforeSendingOrWritingAnOversizedBlock() {
        val input = ByteArray(10).inputStream()
        val upload = exchange(3) { error("Oversized data reached the wire") }
        denied("FILE_TOO_LARGE") { upload.send(input, null) }
        assertEquals(6, input.available())
        val output = ByteArrayOutputStream()
        val download = exchange(3) { if (it == frame(0)) frame(0, 1, 2) else frame(1, 3, 4) }
        denied("FILE_TOO_LARGE") { download.download(output) }
        assertArrayEquals(byteArrayOf(1, 2), output.toByteArray())
    }

    @Test fun unexpectedSequenceOrDataInAnAcknowledgmentFailsClosed() {
        for (reply in listOf(frame(1), frame(0, 42))) {
            denied("BRIDGE_PROTOCOL_ERROR") { exchange(5) { reply }.send(byteArrayOf(1).inputStream(), 1) }
        }
    }

    @Test fun revocationWhileWaitingDiscardsTheReplyBeforeWritingIt() {
        val tool = "phone_file_transfer"
        var policy = AccessPolicy(tools = setOf(tool))
        val download = exchange(5, { policy.requireTool(tool) }) {
            policy = AccessPolicy()
            frame(0, 42)
        }
        val output = ByteArrayOutputStream()
        denied("CAPABILITY_DENIED") { download.download(output) }
        assertEquals(0, output.size())
    }

    @Test fun cancellingDuringAcknowledgmentWaitStopsTheUpload() = runBlocking {
        var packets = 0
        val upload = FileExchange(id, { packets++; true }, 10) {}
        val job = launch(start = CoroutineStart.UNDISPATCHED) { upload.send(byteArrayOf(42).inputStream(), 1) }
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, packets)
    }
}
