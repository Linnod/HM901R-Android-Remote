package io.lite.remote

import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException

// Only these messages and fixed error descriptions are shown to the user.
// Platform exception messages may contain identifiers and raw transport data.
internal class UserError(message: String) : Exception(message)

internal fun connectionMessage(error: Exception, connecting: Boolean, linkOpen: Boolean, stage: String? = null): String {
    val timeout = error is SocketTimeoutException || error is TimeoutException
    return when {
        error is UnconfirmedRoute -> "Could not confirm the output and gain. Reconnect and check the volume."
        error is SecurityException -> "Allow Nearby devices access in Android settings to connect to HM901R."
        error !is IOException && !timeout -> "Remote could not process the player state. Reconnect and check the player."
        !connecting && timeout -> "No confirmation from HM901R. The result is unknown. Check the player before trying again."
        !connecting -> "Connection lost. Check the player before trying again."
        stage != null && error is ProtocolError -> "Unexpected HM901R reply during $stage. Check the firmware version."
        stage != null && timeout -> "Bluetooth connected. HM901R timed out during $stage."
        stage != null -> "Bluetooth connection closed during $stage. See the app log for details."
        error is ProtocolError -> "Unexpected reply from HM901R. Check that Remote and the player firmware are up to date."
        timeout && linkOpen -> "Bluetooth connected, but HM901R did not respond in time. Try connecting again."
        timeout -> "Bluetooth connection timed out. Check that HM901R is on and nearby."
        linkOpen -> "The connection closed before setup finished. Try connecting again."
        else -> "Cannot connect. Check the HM901R pairing in Android and close other apps connected to the player."
    }
}
