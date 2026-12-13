# DashLED

DashLED controls the two camera rings on the Redmi Turbo 5 Max.
Open **Settings → Notifications → Manage → LED apertures** to turn all effects
on or off.

Both rings flash white on each Xiaomi Camera countdown tick (300 ms by default).
The countdown takes priority over notifications, which take priority over app effects.

## Notifications

Turn on **Notification alerts**. If you see **Allow notification access**, tap
it and grant **LED apertures** access in Android settings.

Choose which apps trigger a pulse under **Apps**. Pulses are white by default.
To pick one of seven colors, tap **Default color**.

Both rings pulse three times per alert. A new alert replaces the current pulse.
DashLED skips ongoing notifications, its own notifications, and updates marked
“only alert once.”

## Third-party apps

To let an app play its own effects, enable it under
**Apps allowed to control the ring light**. Notification settings are independent.

[DashLED API (v1) for app developers](API.md)
