# e-Tag

Standalone Android application for BLE tag discovery, proximity radar, Firebase location sync, Guardian telemetry and Lost Mode.

## Modules
- **M1 — BLE Tag:** compact service-UUID advertisement and filtered BLE scan; two-phone discovery and RSSI display.
- **M2 — Radar:** EMA-smoothed RSSI, proximity zones and explicitly approximate distance estimates.
- **M3 — Map/Firebase:** location permission and Firebase project configuration are required before live map sync can be enabled. No Firebase project credentials are committed.
- **M4 — Guardian/Lost Mode:** foreground connected-device service, persistent notification and periodic Bluetooth/network/GPS/battery checks.

## Build
Open with Android Studio, JDK 17 and Android SDK 35. Or run `gradle :app:assembleDebug` with Gradle 8.9+.

## Required real-device verification
1. Install on two Android phones. Grant Nearby devices permissions on Android 12+ (and location permission for legacy Android).
2. Phone A: tap **MULAI JADI TAG**. Phone B: tap **MULAI CARI TAG**. Confirm the service UUID match and changing RSSI while moving.
3. Compare Radar zones while approaching/moving away. RSSI distance is an estimate, not UWB-grade ranging.
4. Configure a Firebase project and add its `google-services.json` before testing Firestore map synchronization.
5. Start Lost Mode and verify its ongoing notification, Guardian state changes and BLE advertising while screen is locked.

## Configuration boundary
Firebase credentials and Google Maps API keys are intentionally not fabricated or committed. Live Firestore map sync cannot be certified until the owner's Firebase project is connected.
