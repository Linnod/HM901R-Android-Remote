# HM901R Remote for Android

Android controller for the HiFiMAN HM901R running Native 2.0 with Player API v1. The player handles audio, library and queue. Kotlin uses Bluetooth Classic SPP.
System WebView runs the bundled UI. Only online artwork needs Internet access.

## Build and verification

Use SDK 37 (ANDROID_HOME or sdk.dir in local.properties), Build Tools 36.0.0, JDK 17+ (21+ for Android 17 tests) and Node.js 24 for UI tests. First build needs Internet.

```powershell
.\gradlew.bat assembleDebug assembleRelease test lintDebug lintRelease
node --test tests/phone.mjs tests/audio.mjs
```

Both apps require Android 8.0+ with System WebView 114+ and keep separate data.
[Debug](app/build/outputs/apk/debug/app-debug.apk) updates `io.lite.remote` with this PC’s debug key.
[Release](app/build/outputs/apk/release/app-release.apk) installs as `io.lite.remote.release`.
Back up `local/signing/` securely for updates. It holds `release.p12` (alias `hm901r`) and `keystore.properties` (`password` for store and key). Without the properties file, Release builds unsigned.

## Connect

1. Pair one HM901R in Android Bluetooth settings. Close other SPP clients.
2. Allow Nearby devices and notifications when prompted. The app connects on launch. Tap the record to retry. Check pairing and close the Windows remote
   if Bluetooth opens but setup fails.
3. The service stays active while connected. With playback or a queue, the
   notification becomes a media card. Android can show details, artwork, controls and seeking on the lock screen, subject to system settings. Tap to open Remote.
   Disconnect via the notification or the Bluetooth icon in **Now playing**.
   Music continues. A manual disconnect suspends reconnects. After an unexpected
   loss the UI retries every ten seconds while visible. On return it checks
   the active connection or retries immediately if the connection was lost.
   Check the player before repeating any unconfirmed action.

The controller follows the English Windows UI. Android notifications and permission guidance use the phone's English or Russian locale.

## Library and playback

**Check the level before starting playback. Disconnect headphones, line out and
amplifiers before testing gain or output.** Volume 0 can still be audible.
The media session follows the player (0–64). Android routes background keys. In Remote, each press changes one step and shows the slider even in Settings.
Its dots open **Settings → Audio** and hide on subpages. Volume changes on release.
Tap gain or output to switch immediately. The highlight confirms the selection.
If the keys or card adjust phone volume, enable **Sync phone media volume** (off by
default). Pausing or disconnecting restores the previous level if the phone output
and linked volume are unchanged. During playback, **Volume keys with screen off**
(on by default on OnePlus with sync enabled) plays silence on the phone when the
screen is off to help route the keys. This may use more battery.

Tap the mini-player title or swipe up for **Now playing**. Swipe right for the library
or left for the queue. Swipe down on the cover or record to restore the previous list,
search and scroll position. The library opens on launch or if the queue is unavailable.
Swipe down on the header or tap **Now playing** for the device menu. Swipe up
or tap the arrow to close, right for the library or left for the queue.

- **Download library** continues in the background while connected. After a
  disconnect it resumes for the same device, API and library version. A successful
  download keeps the current library and up to two previous copies per player
  and API on the phone. Use **Settings → Library → Reload from player** to start over.
  The player sends only folders and track metadata. Album folders including
  multi-disc sets, lists, players and media cards share artwork saved on the phone.
  Missing artwork leaves the original icons and spinning record.
- **Settings → Album artwork** defaults to Wi-Fi lookup of visible and playing
  albums by artist and title on Deezer, MusicBrainz and Wikimedia Commons.
  **Auto** saves the first match locally. **Cover background** blurs it behind playback.
- Tap to zoom in Now playing. Hold the cover, record or album thumbnail to search,
  retry or choose artwork. **Photos**, **Vinyl** and manual choices
  survive library rebuilds. A photo you choose finishes saving even if you leave
  the gallery. A newer choice for that album takes priority. Swipe right or press Back to exit.
- Open **Google Images** or **Yandex Images** and share an image or link with **HM901R Remote**.
  Images up to 12 MB apply immediately. Confirm page previews first. HTTPS downloads
  follow **Download artwork** and **Wi-Fi only**. The album stays selected for one hour
  or until you close the gallery. Otherwise tap **Shared image** in the desired album.
- Use **Build library on player** for a missing library or **Full library update**
  after card edits. Confirming stops playback. A rebuild resets the queue and
  position and starts a download. Cancelling keeps the old library and queue.
- Swipe across the list or tabs to move between Folders, Artists, Albums and
  Tracks. Swipe right from Folders or left from Tracks to return to Now playing.
  Swiping left on the library mini-player also opens Now playing from any tab.
  Each tab keeps its path, search and scroll position when you switch tabs.
  Lists load as you scroll. Playback highlights the track without scrolling.
  Swipe long paths horizontally and tap a parent to return to your place.
- In the library or queue, pull down on the header or at the top of the list to
  search. Swipe up on the search field or press Back to close it.
- Tap a library track to replace the queue from the visible list. Long-press
  a track, folder, artist or album and tap Play to queue just that selection.
  Folders include all subfolders. With shuffle off, playback follows ascending player
  IDs within the selection. Sorting changes only the display.
- Tap the mini-player's queue counter to open the queue. Swipe either way across
  the queue to open Now playing or tap the mini-player's library icon to browse.
  Tap an entry to play that occurrence, including in shuffled queues with
  duplicates. Queue browsing and search require a matching cache. On return the
  app checks one page and keeps search results if the queue appears unchanged.
  It checks other cached pages as you browse or select a result.
- In the expanded player, tap the title to locate the track, drag the timeline
  to seek and tap duration to switch to remaining time. Back closes the current
  panel or folds Now playing into the mini-player. The timeline and Android
  media card wait for the player's playing event or a confirmed playing
  snapshot. Selecting a track or acknowledging Resume does not start the clock.

## Settings and diagnostics

The gear on the connection screen opens **Settings** with **Theme** and **App log**. Under **App log**, choose **Share** or **Clear**. Clearing removes both local log files after confirmation and preserves exported copies.
For all settings, tap **Now playing** or swipe down from its header, then tap **Settings**.
Swipe right to go back one level. The waveform returns directly to Now playing.
Visual preferences save immediately on the phone. In player settings with a
**Save** button, **Cancel** and **Back** discard unsaved changes. Pull down at the top and release to reload player settings (discarding edits) or refresh the sleep timer.

- **Font size** has separate sliders for library and queue rows, the player
  and mini-player (80–140% each), and interface text (80–120%). Tap the small
  or large A to adjust by 5 percentage points. **Reset font sizes** restores 100%.
- **Track display** offers three lines each for the library and queue (shared)
  and Now playing. Hold and drag a line to move it. Tap it to select fields or
  hide it. **Font, color & order** sets separators, order, color, weight, italics
  and base size (8–48 px before scaling). Changes are immediate. Undo also reverses Reset.
- **Battery → Style** sets the level source, indicator and color thresholds. **Allow charging** applies immediately and shows the confirmed state. **Advanced Stats** shows live readings and registers.
- **Battery → Battery history** works during playback. Pull down at the top of either tab and release to refresh both histories. A full-screen record stays visible until the batch is ready. **Load older readings** extends the active tab. Pause playback and choose **Clear history…** to permanently remove both histories from the player, even after an index error. Confirm with **Delete all readings**.
  The app sets UTC on connection. **Discharge** shows local time across power cycles. Tap a measured point for its time. ≈ marks an estimate from the battery timer within a continuous run. Undated readings follow recording order. Smooth lines break at restarts, gaps, resets and clock reversals. **Current** scales to the loaded readings and always includes zero, with orange shading below for discharge and green above for charging.
  **Health** plots usable capacity and estimated cell capacity against charge cycles. Select full-charge readings under similar conditions. From the fourth, changes in estimated cell capacity use the median of the first three.
  Pinch any graph to zoom all three plots in the tab. Drag horizontally to pan, tap to select a reading or double-tap to see the full range. Refreshing clears selections and zoom. **First reading after battery replacement** splits a series until you close history. Gaps, resets, profile changes and decreasing cycles also split series.
- **Player LEDs** controls gain, output and USB DAC indication separately. Each defaults to two seconds on change. Choose Off or continuous indication,
  or set a shared duration of 1, 2, 3, 5 or 10 seconds. Charging and library
  rebuild LEDs have separate switches. The blue Bluetooth LED is independent.
- **Buttons** groups presses by key. Power supports only short-press mapping. **Hold** shows a lock on the mini-player and Now playing when active.
- **Playback** controls Previous, seeking and reshuffle.
- **DAC mode** shows the player's saved selection for local PCM. Tap to apply and save.
  **OS** is standard oversampling (default). **1× SRC** keeps the nominal rate using hardware SRC
  and falls back to OS at unsupported rates including 88.2 kHz. **NOS** is direct and may produce
  pulses near digital zero. DSD, radio and USB input are unaffected. The player may reopen the
  track at the same position. After a lost reply, reconnect and check the selection before retrying.
- **Power → Power saving** controls energy saving when playback pauses or stops.
  The player waits 10 seconds by default. Choose 0–3600 seconds (0 starts immediately)
  or turn the switch off. This setting requires Native with the seven-byte playback
  settings record. The sleep timer and idle shutdown are independent.
- Startup settings control volume, gain, output and queue restoration.
- The header slides below device actions. Tap the battery for a summary and its gear for **Battery** settings.
- **Device info** shows the firmware CRC in parentheses in Settings and on the detail screen.
  Native versions use only `firmware_version`. Packages 1 and 2 mean 1.0 and 2.0. Packages 201–9999 encode major × 100 + minor (201 → 2.1, 210 → 2.10). Other numbers display as decimal padded to at least four digits.
  View clocks, CPU, memory, card and Bluetooth stats. Save the current, previous or crash journal with the Android document picker.
  **App log → Share** includes SPP setup stages, timings, byte counts, disconnects, battery history status and the player installation ID. Nothing is sent automatically.
- Restart and Power off require confirmation. A staged update may install at the next boot. Firmware transfer is available at the session API only.
  There is no firmware upload screen.

## Implementation

- [Activity](app/src/main/java/io/lite/remote/MainActivity.kt) connects the local [UI](app/src/main/assets/index.html) to the [service](app/src/main/java/io/lite/remote/RemoteService.kt).
- [Wire](app/src/main/java/io/lite/remote/Wire.kt) repairs transfers. [API](app/src/main/java/io/lite/remote/Api.kt) validates replies and events.
- [Session](app/src/main/java/io/lite/remote/Session.kt) coordinates commands without replaying uncertain writes. It reads DAC mode on connection, foreground sync and [editor](app/src/main/assets/js/dac-mode.js) entry.
- [PlayerAudio](app/src/main/java/io/lite/remote/PlayerAudio.kt) handles volume, gain and output. [DeviceSettings](app/src/main/java/io/lite/remote/DeviceSettings.kt) handles settings, timers and diagnostics.
- [Catalog](app/src/main/java/io/lite/remote/Catalog.kt) downloads on the service worker. [CatalogStore](app/src/main/java/io/lite/remote/CatalogStore.kt) verifies zlib, metadata and folders before cache replacement.
- [Queue](app/src/main/java/io/lite/remote/Queue.kt) resolves pages against the cache. The [library model](app/src/main/assets/js/catalog-model.js) indexes tracks, groups albums and restores navigation. [Sorting](app/src/main/assets/js/catalog-sort.js) controls display order. [Connection](app/src/main/assets/js/connection.js) handles polling and reconnects.
- [Tests](app/src/test/java/io/lite/remote) use byte vectors, in-memory peers and Robolectric. Verify pairing, timing, WebView and vendor power restrictions on hardware.
