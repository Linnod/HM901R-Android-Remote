package io.lite.remote

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocketException
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37])
class BluetoothTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val adapter get() = app.getSystemService(BluetoothManager::class.java).adapter
    private val device get() = adapter.getRemoteDevice("00:11:22:33:44:55")
    private val lines = CopyOnWriteArrayList<String>()
    private val trace = ConnectionTrace { lines.add(it) }
    private fun socket() = device.createRfcommSocketToServiceRecord(UUID.randomUUID())

    @Test fun androidFailureCodeSurvivesWithoutExceptionText() {
        val socket = socket()
        val code = BluetoothSocketException.L2CAP_INSUFFICIENT_AUTHENTICATION
        shadowOf(socket).setConnectException(BluetoothSocketException(code, "private ${device.address}"))
        socket.close() // Robolectric throws the configured exception when connecting a closed socket.
        Bluetooth(socket, trace).use { bt ->
            assertThrows(IOException::class.java) { bt.connect() }
        }
        assertTrue(lines.any { "stage=RFCOMM_CONNECT failed" in it && "cause=authentication androidCode=$code" in it })
        assertTrue(lines.none { "private" in it || device.address in it })
    }

    @Test fun readerEofDuringSyncRetainsStageAndByteCountsAcrossCleanup() {
        val socket = socket()
        val shadow = shadowOf(socket)
        val attempt = ConnectionTrace {
            lines.add(it)
            if ("first_write" in it) shadow.inputStreamFeeder.close()
        }
        Bluetooth(socket, attempt).use { bt ->
            bt.connect()
            val player = Player(Wire(bt))
            assertThrows(IOException::class.java) { player.open() }
            player.close()
        }
        val closed = lines.single { "closed reason=" in it }
        assertTrue(closed, "stage=SYNC closed reason=read_eof" in closed)
        assertTrue(lines.any { "stage=SYNC failed" in it && "txBytes=34 rxBytes=0" in it && "txFrames=1 rxFrames=0" in it })
        assertTrue(lines.none { "GET_DEVICE_INFO" in it })
    }

    @Test @Config(sdk = [28])
    fun lastReplyIsStillDeliveredAndLocalCloseIsRecordedOnlyOnce() {
        val socket = socket()
        Bluetooth(socket, trace).use { bt ->
            bt.connect()
            shadowOf(socket).inputStreamFeeder.apply { write(byteArrayOf(1, 2, 3)); flush() }
            assertArrayEquals(byteArrayOf(1, 2, 3), bt.receive(TimeUnit.SECONDS.toNanos(2)))
            bt.close("notification_disconnect")
            assertThrows(IOException::class.java) { bt.receive(0) }
        }
        val closed = lines.single { "closed reason=" in it }
        assertTrue("reason=notification_disconnect" in closed && "rxBytes=3" in closed)
    }

    @Test fun lateSystemEventsOnlyDescribeTheSelectedDevice() {
        val events = BluetoothEvents()
        events.target = device to trace
        fun report(action: String, peer: BluetoothDevice) = events.onReceive(app, Intent(action)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, peer)
            .putExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_BREDR))
        report(BluetoothDevice.ACTION_ACL_CONNECTED, adapter.getRemoteDevice("00:11:22:33:44:66"))
        assertTrue(lines.isEmpty())
        report(BluetoothDevice.ACTION_ACL_CONNECTED, device)
        trace.closed("read_eof")
        report(BluetoothDevice.ACTION_ACL_DISCONNECTED, device)
        events.stop(app)
        report(BluetoothDevice.ACTION_ACL_CONNECTED, device)
        assertEquals(3, lines.size)
        assertTrue(lines.first().endsWith("system acl_connected transport=classic"))
        assertTrue(lines.last().endsWith("system acl_disconnected transport=classic"))
        assertTrue(lines.none { device.address in it })
    }

    @Test fun pairingAndAdapterChangesReportOnlyStructuredFields() {
        val events = BluetoothEvents()
        events.target = device to trace
        events.onReceive(app, Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE, BluetoothDevice.BOND_BONDED)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE))
        events.onReceive(app, Intent(BluetoothDevice.ACTION_KEY_MISSING)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_LOSS_REASON, BluetoothDevice.BOND_LOSS_REASON_BREDR_AUTH_FAILURE))
        events.onReceive(app, Intent(android.bluetooth.BluetoothAdapter.ACTION_STATE_CHANGED)
            .putExtra(android.bluetooth.BluetoothAdapter.EXTRA_STATE, android.bluetooth.BluetoothAdapter.STATE_TURNING_OFF))
        assertEquals(listOf("bond from=paired to=none", "key_missing bondLossReason=1", "adapter=turning_off"),
            lines.map { it.substringAfter("system ") })
    }
}
