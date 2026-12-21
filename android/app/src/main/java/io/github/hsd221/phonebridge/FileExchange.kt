package io.github.hsd221.phonebridge

import kotlinx.coroutines.channels.Channel
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** 每个在途块只接受一次应答。手机始终先发帧，接收文件时用空帧索取下一块。 */
internal class FileExchange(id: String, private val sendFrame: (ByteString) -> Boolean, private val maxBytes: Long, private val ensure: () -> Unit) {
    companion object {
        private const val HEADER = 40
        private const val CHUNK = 256 * 1024
        const val MAX_FRAME = HEADER + CHUNK
    }
    private val prefix = id.toByteArray(Charsets.US_ASCII)
    private val replies = Channel<ByteString>(1)
    private var index = 0
    private var size = 0L
    private val digest = MessageDigest.getInstance("SHA-256")

    fun receive(frame: ByteString) {
        if (frame.size < HEADER || !frame.startsWith(prefix)) return
        if (!replies.trySend(frame).isSuccess) replies.close(protocolError())
    }

    private fun protocolError() = ToolFailure("BRIDGE_PROTOCOL_ERROR", text(R.string.err_file_protocol))

    private suspend fun exchange(data: ByteArray, length: Int): ByteString {
        ensure()
        val frame = ByteBuffer.allocate(HEADER + length).put(prefix).putInt(index++).put(data, 0, length).array()
        if (!sendFrame(frame.toByteString())) throw protocolError()
        val reply = replies.receive()
        ensure()
        if (!reply.rangeEquals(0, frame, 0, HEADER)) throw protocolError()
        return reply.substring(HEADER)
    }

    private fun add(data: ByteArray, length: Int) {
        if (size + length > maxBytes) throw ToolFailure("FILE_TOO_LARGE", text(R.string.err_file_too_large))
        digest.update(data, 0, length)
        size += length
    }

    suspend fun send(input: InputStream, expected: Long?) {
        val buffer = ByteArray(CHUNK)
        while (true) {
            ensure()
            val n = input.read(buffer, 0, minOf(CHUNK.toLong(), maxBytes - size + 1).toInt())
            if (n < 0) break
            if (n == 0) throw protocolError()
            add(buffer, n)
            if (exchange(buffer, n).size != 0) throw protocolError()
        }
        if (expected != null && expected != size) throw protocolError()
        if (exchange(buffer, 0).size != 0) throw protocolError()
    }

    suspend fun download(output: OutputStream) {
        val empty = ByteArray(0)
        while (true) {
            val data = exchange(empty, 0).toByteArray()
            if (data.isEmpty()) break
            add(data, data.size)
            output.write(data)
        }
        ensure()
    }

    fun receipt(thumbnail: Thumbnail?): JSONObject = JSONObject()
        .put("sha256", digest.digest().toByteString().hex()).put("sizeBytes", size)
        .put("thumbnail", thumbnail != null).put("width", thumbnail?.width).put("height", thumbnail?.height)
}
