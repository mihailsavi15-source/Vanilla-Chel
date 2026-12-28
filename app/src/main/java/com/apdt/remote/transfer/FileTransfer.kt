package com.apdt.remote.transfer

import android.util.Base64
import com.apdt.remote.ble.ApdtBleManager
import com.apdt.remote.ble.ConnectionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.zip.CRC32

/**
 * Uploads a file phone -> device over the BLE serial link, driving the firmware's
 * "storage bput" command: each chunk is sent as one base64 line and the device ACKs it
 * before the next is sent (stop-and-wait, so the device never buffers more than one chunk).
 * A dropped BLE fragment leaves the device without a terminating newline, so no ACK comes
 * and the step times out instead of silently corrupting the file; the final size+CRC check
 * is the last line of defence.
 */
class ApdtFileTransfer(
    private val ble: ApdtBleManager,
    private val scope: CoroutineScope
) {
    private companion object {
        const val CHUNK = 4096 // raw bytes per chunk; its base64 fits the device decode buffer
        const val READY_TIMEOUT = 8_000L
        const val ACK_TIMEOUT = 12_000L
        const val DONE_TIMEOUT = 12_000L
    }

    private val _progress = MutableStateFlow(0f) // 0..1, or -1 for indeterminate
    val progress: StateFlow<Float> = _progress.asStateFlow()

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    // Every "BPUT ..." reply the device sends lands here; the transfer coroutine consumes
    // them one per step, in lock-step with its requests.
    private val replies = Channel<String>(Channel.UNLIMITED)
    private var job: Job? = null

    /** Called by the activity for each console line decoded from the device's TX stream. */
    fun onConsoleLine(line: String) {
        if (line.startsWith("BPUT")) replies.trySend(line)
    }

    /** Cancels an in-flight transfer (e.g. the connection dropped). */
    fun cancel() {
        job?.cancel()
        job = null
        if (_busy.value) {
            _busy.value = false
            _status.value = "Transfer cancelled"
        }
    }

    fun start(fs: String, devicePath: String, totalSize: Long, openStream: () -> InputStream?) {
        if (_busy.value) return
        _busy.value = true
        _progress.value = if (totalSize > 0) 0f else -1f
        _status.value = "Starting..."
        job = scope.launch {
            val ok = runCatching { upload(fs, devicePath, totalSize, openStream) }
            _busy.value = false
            ok.onFailure {
                if (ble.state.value == ConnectionState.CONNECTED) ble.sendLine("BPUT ABORT")
                _status.value = "Failed: ${it.message ?: "error"}"
            }
        }
    }

    private suspend fun upload(fs: String, devicePath: String, totalSize: Long, openStream: () -> InputStream?) {
        require(ble.state.value == ConnectionState.CONNECTED) { "not connected" }
        val path = if (devicePath.startsWith("/")) devicePath else "/$devicePath"

        // Discard any stale replies from a previous attempt before starting.
        while (replies.tryReceive().isSuccess) { /* drain */ }

        ble.sendLine("storage bput $fs $path")
        val ready = await(READY_TIMEOUT) ?: error("device did not respond")
        if (!ready.startsWith("BPUT READY")) error(ready.removePrefix("BPUT ").trim())

        val stream = openStream() ?: error("cannot open file")
        val crc = CRC32()
        var sent = 0L
        stream.use { input ->
            val buf = ByteArray(CHUNK)
            while (true) {
                if (!scope.isActive) error("cancelled")
                val n = fillChunk(input, buf)
                if (n <= 0) break
                crc.update(buf, 0, n)
                ble.sendLine(Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
                val ack = await(ACK_TIMEOUT) ?: error("no response after ${sent} bytes")
                if (!ack.startsWith("BPUT ACK")) error(ack.removePrefix("BPUT ").trim())
                sent += n
                if (totalSize > 0) _progress.value = (sent.toFloat() / totalSize).coerceIn(0f, 1f)
                _status.value = "Sending ${humanBytes(sent)}" +
                    if (totalSize > 0) " / ${humanBytes(totalSize)}" else ""
            }
        }

        val crcHex = (crc.value and 0xFFFFFFFFL).toString(16)
        ble.sendLine("BPUT END $sent $crcHex")
        val done = await(DONE_TIMEOUT) ?: error("no confirmation")
        if (done.startsWith("BPUT OK")) {
            _progress.value = 1f
            _status.value = "Done - ${humanBytes(sent)} sent to $path"
        } else {
            error(done.removePrefix("BPUT ").trim())
        }
    }

    private suspend fun await(timeoutMs: Long): String? =
        withTimeoutOrNull(timeoutMs) { replies.receive() }

    /** Reads up to buf.size bytes, looping because InputStream.read may return early. */
    private fun fillChunk(input: InputStream, buf: ByteArray): Int {
        var off = 0
        while (off < buf.size) {
            val r = input.read(buf, off, buf.size - off)
            if (r < 0) break
            off += r
        }
        return off
    }

    private fun humanBytes(n: Long): String = when {
        n >= 1024 * 1024 -> "%.1f MB".format(n / 1024.0 / 1024.0)
        n >= 1024 -> "%.1f KB".format(n / 1024.0)
        else -> "$n B"
    }
}
