package io.lite.remote

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

@SuppressLint("MissingPermission")
internal fun paired(context: Context, trace: ConnectionTrace): BluetoothDevice {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    if (adapter == null) {
        trace.record("adapter=unavailable")
        throw UserError(context.getString(R.string.bt_unavailable))
    }
    if (!adapter.isEnabled) {
        trace.record("adapter=disabled")
        throw UserError(context.getString(R.string.bt_enable))
    }
    val matches = adapter.bondedDevices.filter {
        it.name?.trim()?.uppercase() in setOf("HIFIMAN-HM901R", "HM901R", "HIFIMAN HM901R")
    }
    trace.record("adapter=enabled pairedMatches=${matches.size}")
    if (matches.isEmpty()) throw UserError(context.getString(R.string.bt_pair))
    return matches.singleOrNull() ?: throw UserError(context.getString(R.string.bt_multiple))
}

@SuppressLint("MissingPermission")
internal class Bluetooth(private val socket: BluetoothSocket, override val trace: ConnectionTrace) : PlayerStream {
    private val watchdog = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private val queue = ArrayBlockingQueue<ByteArray>(256)
    private val closed = AtomicBoolean()

    private fun bounded(seconds: Long, timeout: String, action: () -> Unit) {
        val expired = AtomicBoolean()
        val alarm = try {
            watchdog.schedule({
                expired.set(true)
                close(timeout)
            }, seconds, TimeUnit.SECONDS)
        } catch (_: RejectedExecutionException) { throw IOException("Socket closed") }
        try {
            action()
        } finally {
            alarm.cancel(false)
            if (expired.get()) throw SocketTimeoutException()
        }
    }

    fun connect() {
        trace.step("RFCOMM_CONNECT") { bounded(15, "connect_watchdog") { socket.connect() } }
        val input = trace.step("INPUT_STREAM") { socket.inputStream }
        thread(name = "HM901R receive", isDaemon = true) {
            val chunk = ByteArray(4096)
            try {
                while (!closed.get()) {
                    val n = input.read(chunk)
                    if (n < 0) {
                        close("read_eof")
                        return@thread
                    }
                    if (n == 0) continue
                    trace.received(n)
                    if (!queue.offer(chunk.copyOf(n))) {
                        close("receive_queue_full")
                        return@thread
                    }
                }
            } catch (e: IOException) {
                close("read_error", e)
            } finally { close("reader_exit") }
        }
    }

    override fun send(bytes: ByteArray) {
        try {
            bounded(3, "write_watchdog") { socket.outputStream.write(bytes) }
            trace.sent(bytes.size)
        } catch (e: IOException) {
            close("write_error", e)
            throw e
        }
    }

    override fun receive(timeoutNanos: Long): ByteArray? {
        // Preserve the last complete reply even if the player powers off immediately after sending it.
        val next = queue.poll() ?: if (closed.get()) throw IOException("Socket closed")
            else queue.poll(timeoutNanos, TimeUnit.NANOSECONDS) ?: return null
        if (next.isEmpty()) throw IOException("Socket closed")
        return next
    }

    override fun close() = close("session")

    fun close(reason: String, error: Exception? = null) {
        if (!closed.compareAndSet(false, true)) return
        trace.closed(reason, error)
        watchdog.shutdownNow()
        queue.offer(byteArrayOf())
        runCatching { socket.close() }
    }
}
