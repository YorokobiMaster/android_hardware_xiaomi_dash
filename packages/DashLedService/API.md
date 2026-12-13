# DashLED API (v1)

Use `setFrame()` for steady colors and custom animations, or `playBreath()`
for hardware pulses.

## Getting started

### Setup

1. Copy the four [AIDL files](aidl/me/sandai/dashled/aidl/) to
   `src/main/aidl/me/sandai/dashled/aidl/` in your app module.
2. Enable AIDL in Gradle: `android { buildFeatures { aidl = true } }`.
3. Copy [DashLedClient.kt](client/src/me/sandai/dashled/client/DashLedClient.kt)
   into your Kotlin source set. This helper also works from Java.
   Skip it if you [use AIDL directly](#aidl-reference).

Add these manifest entries. The `CLIENT` flag lists your app in DashLED settings.

```xml
<!-- Inside <manifest> -->
<uses-permission android:name="me.sandai.dashled.permission.CONTROL" />
<queries>
    <package android:name="me.sandai.dashled" />
</queries>

<!-- Inside <application> -->
<meta-data android:name="me.sandai.dashled.CLIENT" android:value="true" />
```

### Connect and request access

Bind once per activity or foreground service. Use a serial background executor
(`worker`) for callbacks and synchronous calls.

```kotlin
val led = DashLedClient(activity, worker) { client, state ->
    val info = if (state == DashLedClient.State.CONNECTED) client.getInfo() else null
    activity.runOnUiThread { updateControls(info) }
}
led.bind()
```

With `CONTROL`, `getInfo()` works before the user grants access. In
`updateControls`, enable **Light** only when connected and both flags are true:

- `granted`: the user enabled your app under **Apps allowed to control the ring light**.
- `masterEnabled`: **Use LED apertures** is on.

If either switch is off, offer a settings button that calls
`DashLedClient.openSettings(activity)`. If still connected on return,
call `getInfo()` on the worker again and refresh the controls.

### Light the ring

Tap **Light** to set zones 0 and 1 to red and zones 2 and 3 to blue:

```kotlin
lightButton.setOnClickListener {
    worker.execute {
        led.openSession()
        led.setFrame(intArrayOf(Color.RED, Color.RED, Color.BLUE, Color.BLUE), 96)
    }
}
```

Reuse the session for other effects. `led.clear()` stops the effect but keeps
the session open. When the activity or service ends, call `led.close()` to
close the session and unbind.

## Zones and colors

Approximate positions with the phone upright, back facing you and flash on the right:

| Position | Left | Right |
| --- | --- | --- |
| Upper | Zone 3 | Zone 0 |
| Lower | Zone 2 | Zone 1 |

Each zone lights **both rings**. Colors on the same side blend heavily, so
the example uses one color per side. Red and blue still blend across both rings.

Pass four Android colors in zone order (0–3). DashLED copies the arrays on
submission and uses only the low 24 bits (RGB) of each color.

## Effects

Run these examples on a worker with an open session.

### Static frames

Light only zone 0 in white:

```kotlin
led.setFrame(IntArray(4) { Color.WHITE }, intArrayOf(96, 0, 0, 0))
```

Pass four brightness levels (0–255) or one shared value with the helper.
A black frame still holds the ring. Use `clear()` to let another app take over.

### Hardware breathing

Pulse both rings red three times:

```kotlin
led.playBreath(IntArray(4) { Color.RED }, 96, 1500, 3)
```

Zones can differ in color but pulse together, starting at zero brightness.

| Parameter | Meaning |
| --- | --- |
| `peakBrightness` | Maximum brightness, 1–255. |
| `periodMs` | One full cycle, 340–16,680 ms. |
| `repeatCount` | Total cycles, 1–255, or 0 (`IDashLedSession.REPEAT_FOREVER`) to run indefinitely. |

DashLED rounds to the nearest symmetric hardware cycle, breaking ties upward.
Here, 1,500 ms becomes 1,620 ms.

### Custom animations

Fade from red to blue over one second. Compute each frame from elapsed time
so a late tick skips ahead. DashLED keeps only the latest pending frame.

```kotlin
val tick = led.getInfo().minFrameIntervalMs.toLong()
val start = SystemClock.elapsedRealtime()
while (true) {
    val ms = (SystemClock.elapsedRealtime() - start).coerceAtMost(1000L)
    val blue = (255 * ms / 1000).toInt()
    led.setFrame(IntArray(4) { Color.rgb(255 - blue, 0, blue) }, 96)
    if (ms == 1000L) break
    Thread.sleep(tick)
}
```

The loop leaves the rings blue. Call `clear()` to release them. Stop streaming
before closing the client. Schedule long timers in your app; binding does not
keep the CPU awake.

## Sessions and priority

Apps with the same UID share a grant and a session. A successful `openSession()`
replaces the session with an empty one. A failed call leaves it intact.
The session ends if the user revokes access or the client token dies.

**Camera countdown > notification > app.** Among apps, the latest submission
wins. A successful call confirms acceptance, not visibility.

When your app regains the ring:

- **Static frame:** DashLED restores the last frame.
- **Continuous breathing:** The cycle restarts.
- **Finite breathing:** DashLED plays only the whole cycles that still fit
  before the deadline, at the original speed.

Finite playback time counts from the first hardware start, or from submission
if the effect was hidden before it could start. Interruptions and the master
switch never pause this timer.

`DISCONNECTED` ends the session. On reconnect, check `getInfo()` and reopen
only if the user still wants the effect. `UNAVAILABLE` means the binding
failed or ended.

## AIDL reference

Bind with `Intent("me.sandai.dashled.BIND").setPackage("me.sandai.dashled")`
and `BIND_AUTO_CREATE`. Convert the binder with `IDashLed.Stub.asInterface(binder)`.
To open app access settings, use action `me.sandai.dashled.action.SETTINGS`
with the same package.

### Interfaces

| Type in `me.sandai.dashled.aidl` | Contract |
| --- | --- |
| [IDashLed](aidl/me/sandai/dashled/aidl/IDashLed.aidl) | `getInfo()` returns status. Once authorized, call `openSession(clientToken)` with a non-null `Binder()` created in your process. |
| [DashLedInfo](aidl/me/sandai/dashled/aidl/DashLedInfo.aidl) | `apiVersion` = 1, `zoneCount` = 4, `minFrameIntervalMs` = 50, plus independent `granted` and `masterEnabled` flags. |
| [IDashLedSession](aidl/me/sandai/dashled/aidl/IDashLedSession.aidl) | `setFrame(frame)`, `playBreath(colors, peakBrightness, periodMs, repeatCount)`, `clear()`, `close()`. |
| [DashLedFrame](aidl/me/sandai/dashled/aidl/DashLedFrame.aidl) | `colors` and `brightness` are both `int[4]`. |

Keep the binding and token alive. Call `close()` before unbinding. If another
client stays bound, dropping the proxy or unbinding alone can leave your
session active.

You can repeat `clear()` while the session is open. If the user revokes access,
`clear()` throws `IllegalStateException`, but the owner can still call `close()`
repeatedly.

### Errors

| Exception | Cause |
| --- | --- |
| `IllegalArgumentException` | Invalid input. The current effect stays intact. |
| `SecurityException` | Missing `CONTROL`, a session owned by another UID, or no grant when opening a session or submitting an effect. |
| `IllegalStateException` | Submitting or clearing an effect before opening a session or after it closes or gets replaced. In `DashLedClient`: `getInfo()` or `openSession()` while disconnected, or `bind()` after `close()`. |
| `RemoteException` | Lost connection to the service. |
| `ActivityNotFoundException` | `openSettings()` could not find the settings activity. |
