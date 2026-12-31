package io.lite.remote

import android.bluetooth.BluetoothSocketException
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.EOFException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

/** One SPP attempt. The worker owns stages and Wire counters, the reader and watchdog
 * can report a close concurrently. Never include platform messages or packet contents. */
internal class ConnectionTrace(private val log: (String) -> Unit = Journal::record) {
    private companion object { val attempts = AtomicInteger() }
    private val id = attempts.incrementAndGet()
    private val start = System.nanoTime()
    private fun elapsed() = (System.nanoTime() - start) / 1_000_000L
    @Volatile private var stage = "start"
    val setupStage get() = stage.takeUnless { ready }
    private var ready = false
    private var tx = 0L
    private var rx = 0L
    private var lastTx: Long? = null
    private var lastRx: Long? = null

    fun record(event: String) = log("SPP attempt=$id ms=${elapsed()} stage=$stage $event")

    @Synchronized fun sent(count: Int) {
        tx += count
        lastTx = elapsed()
        if (tx == count.toLong()) record("first_write bytes=$count")
    }

    @Synchronized fun received(count: Int) {
        rx += count
        lastRx = elapsed()
        if (rx == count.toLong()) record("first_read bytes=$count")
    }

    @Synchronized private fun traffic(): String {
        val now = elapsed()
        return "txBytes=$tx rxBytes=$rx lastTxAgoMs=${lastTx?.let { now - it } ?: "-"} " +
            "lastRxAgoMs=${lastRx?.let { now - it } ?: "-"}"
    }

    fun closed(reason: String, error: Exception? = null) {
        val detail = if (error == null) "" else " " + describe(error)
        record("closed reason=$reason$detail ${traffic()}")
    }

    fun ready() {
        ready = true
        stage = "ready"
        record("connected ${traffic()}")
    }

    fun <T> step(name: String, stats: Map<String, Long> = emptyMap(), action: () -> T): T {
        val previous = stage
        stage = name
        val since = elapsed()
        if (!ready) record("begin")
        try {
            val result = action()
            if (!ready) record("ok durationMs=${elapsed() - since}")
            return result
        } catch (e: Exception) {
            val frames = if (stats.isEmpty()) "" else " txFrames=${stats["tx"] ?: 0} rxFrames=${stats["rx"] ?: 0}" +
                " crcErrors=${stats["crc_errors"] ?: 0} syncIgnored=${stats["sync_ignored"] ?: 0}" +
                " checks=${stats["checks"] ?: 0} resent=${stats["resent"] ?: 0} requested=${stats["requested"] ?: 0}"
            record("failed durationMs=${elapsed() - since} ${describe(e)} ${traffic()}$frames")
            throw e
        } finally {
            if (ready) stage = previous
        }
    }

    private fun describe(error: Exception): String {
        val reason = when (error) {
            is Rejected -> "status=${error.status}"
            is SocketTimeoutException -> "cause=timeout"
            is EOFException -> "cause=eof"
            is ProtocolError -> "cause=protocol"
            is SecurityException -> "cause=permission"
            is IOException -> if (Build.VERSION.SDK_INT >= 34) socketError(error) else "cause=io"
            else -> "cause=local"
        }
        return "type=${error.javaClass.simpleName} $reason"
    }
}

@RequiresApi(34)
private fun socketError(error: IOException): String {
    val failure = generateSequence<Throwable>(error) { it.cause }.take(4)
        .filterIsInstance<BluetoothSocketException>().firstOrNull() ?: return "cause=io"
    val code = failure.errorCode
    val label = when (code) {
        BluetoothSocketException.BLUETOOTH_OFF_FAILURE -> "bluetooth_off"
        BluetoothSocketException.L2CAP_ACL_FAILURE -> "acl_failure"
        BluetoothSocketException.L2CAP_CLIENT_SECURITY_FAILURE -> "client_security"
        BluetoothSocketException.L2CAP_INSUFFICIENT_AUTHENTICATION -> "authentication"
        BluetoothSocketException.L2CAP_INSUFFICIENT_AUTHORIZATION -> "authorization"
        BluetoothSocketException.L2CAP_INSUFFICIENT_ENCRYPTION -> "encryption"
        BluetoothSocketException.L2CAP_INSUFFICIENT_ENCRYPT_KEY_SIZE -> "key_size"
        BluetoothSocketException.L2CAP_TIMEOUT -> "l2cap_timeout"
        BluetoothSocketException.L2CAP_NO_RESOURCES -> "no_resources"
        BluetoothSocketException.L2CAP_UNKNOWN -> "l2cap_unknown"
        BluetoothSocketException.L2CAP_NO_PSM_AVAILABLE -> "no_psm"
        BluetoothSocketException.L2CAP_INVALID_SOURCE_CID -> "invalid_source_cid"
        BluetoothSocketException.L2CAP_SOURCE_CID_ALREADY_ALLOCATED -> "source_cid_allocated"
        BluetoothSocketException.L2CAP_INVALID_PARAMETERS -> "invalid_parameters"
        BluetoothSocketException.L2CAP_UNACCEPTABLE_PARAMETERS -> "unacceptable_parameters"
        BluetoothSocketException.NULL_DEVICE -> "null_device"
        BluetoothSocketException.UNIX_FILE_SOCKET_CREATION_FAILURE -> "local_socket_creation"
        BluetoothSocketException.UNSPECIFIED -> "unspecified"
        BluetoothSocketException.SOCKET_CLOSED -> "socket_closed"
        BluetoothSocketException.SOCKET_CONNECTION_FAILURE -> "socket_connection"
        BluetoothSocketException.SOCKET_MANAGER_FAILURE -> "socket_manager"
        BluetoothSocketException.RPC_FAILURE -> "rpc"
        else -> "other"
    }
    return "cause=$label androidCode=$code"
}
