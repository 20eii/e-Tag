# e-Tag

Standalone Android application for BLE tag discovery, proximity radar, location mapping, and Guardian/Lost Mode.

## Modules
- **M1 — BLE Tag:** advertise this device as a tag and scan for nearby tags.
- **M2 — Radar & Guardian:** smooth RSSI readings, map proximity zones, and monitor device safety signals.
- **M3 — Map:** display current and last-known tag locations with synchronization.
- **M4 — Lost Mode:** foreground monitoring service and persistent alert notifications.

## Status
Initial Android/Jetpack Compose app shell. BLE flows, permissions, persistence, location synchronization, and foreground-service behavior remain to be implemented and tested on physical devices.

## Build
Open in Android Studio with JDK 17 and run the `:app` configuration.
