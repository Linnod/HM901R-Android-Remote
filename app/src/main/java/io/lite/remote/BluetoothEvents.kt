package io.lite.remote

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/** Android may report link loss after the socket has already reached EOF. Keep
 * listening for the selected device until the next attempt or service shutdown. */
internal class BluetoothEvents : BroadcastReceiver() {
    @Volatile var target: Pair<BluetoothDevice, ConnectionTrace>? = null
    private var registered = false

    fun start(context: Context) {
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 36) {
                addAction(BluetoothDevice.ACTION_KEY_MISSING)
                addAction(BluetoothDevice.ACTION_ENCRYPTION_CHANGE)
            }
        }
        try {
            // Protected system broadcasts can originate in the Bluetooth service.
            ContextCompat.registerReceiver(context, this, filter, ContextCompat.RECEIVER_EXPORTED)
            registered = true
        } catch (e: SecurityException) {
            Journal.failure("Bluetooth events", e)
        }
    }

    fun stop(context: Context) {
        target = null
        if (registered) context.unregisterReceiver(this)
        registered = false
    }

    override fun onReceive(context: Context, intent: Intent) {
        val (device, trace) = target ?: return
        fun number(key: String) = intent.getIntExtra(key, -1)
        fun bond(key: String) = when (number(key)) {
            BluetoothDevice.BOND_NONE -> "none"
            BluetoothDevice.BOND_BONDING -> "pairing"
            BluetoothDevice.BOND_BONDED -> "paired"
            else -> "unknown"
        }
        if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
            val state = when (number(BluetoothAdapter.EXTRA_STATE)) {
                BluetoothAdapter.STATE_OFF -> "off"
                BluetoothAdapter.STATE_TURNING_OFF -> "turning_off"
                BluetoothAdapter.STATE_ON -> "on"
                BluetoothAdapter.STATE_TURNING_ON -> "turning_on"
                else -> return
            }
            trace.record("system adapter=$state")
            return
        }
        if (IntentCompat.getParcelableExtra(intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) != device) return
        val event = when (intent.action) {
            BluetoothDevice.ACTION_ACL_CONNECTED -> "acl_connected"
            BluetoothDevice.ACTION_ACL_DISCONNECT_REQUESTED -> "acl_disconnect_requested"
            BluetoothDevice.ACTION_ACL_DISCONNECTED -> "acl_disconnected"
            BluetoothDevice.ACTION_BOND_STATE_CHANGED -> "bond from=${bond(BluetoothDevice.EXTRA_PREVIOUS_BOND_STATE)}" +
                " to=${bond(BluetoothDevice.EXTRA_BOND_STATE)}"
            BluetoothDevice.ACTION_KEY_MISSING -> if (Build.VERSION.SDK_INT >= 36 &&
                Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1) {
                "key_missing bondLossReason=${number(BluetoothDevice.EXTRA_BOND_LOSS_REASON)}"
            } else "key_missing"
            BluetoothDevice.ACTION_ENCRYPTION_CHANGE -> if (Build.VERSION.SDK_INT >= 36) {
                val enabled = BluetoothDevice.EXTRA_ENCRYPTION_ENABLED
                "encryption status=${number(BluetoothDevice.EXTRA_ENCRYPTION_STATUS)}" +
                    if (intent.hasExtra(enabled)) " enabled=${intent.getBooleanExtra(enabled, false)}" else ""
            } else return
            else -> return
        }
        val transport = if (Build.VERSION.SDK_INT < 33) "" else when (number(BluetoothDevice.EXTRA_TRANSPORT)) {
            BluetoothDevice.TRANSPORT_BREDR -> " transport=classic"
            BluetoothDevice.TRANSPORT_LE -> " transport=le"
            else -> ""
        }
        trace.record("system $event$transport")
    }
}
