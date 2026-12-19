# e-Tag Remote CCTV — implementation foundation

## Goal

Turn one Android phone into a home camera and another phone into a remote viewer over the public internet. The CCTV module is independent of the existing BLE Tag, Radar, Map, and Guardian modules.

## Current repository audit

- Android app uses Kotlin, Jetpack Compose, minSdk 26, targetSdk 35.
- Firebase Authentication and Cloud Firestore are already dependencies.
- Existing foreground service is declared only as `connectedDevice` and is dedicated to BLE Lost Mode.
- The manifest currently has Internet and notification permissions, but no Camera, microphone, camera foreground-service, or microphone foreground-service permissions.
- There is no camera capture pipeline, WebRTC implementation, signaling protocol, TURN configuration, remote viewer, recording store, or motion detection yet.
- The current Firebase location source is not a CCTV signaling implementation and must not be reused as an insecure generic signaling channel.

## Architecture decision

### 1. Device roles

- **Camera device**: explicitly enters Camera mode while the app is visible, obtains camera/microphone permissions, starts a user-visible camera foreground service, and publishes a WebRTC stream.
- **Viewer device**: pairs with the camera using a one-time pairing code/QR, authenticates, subscribes to an authorized camera session, and renders the remote stream.
- A device can be paired to multiple viewers only after the owner explicitly authorizes each viewer.

### 2. Remote transport

- Use WebRTC for low-latency audio/video.
- Use Firebase Auth + Firestore as the initial signaling/control plane only: short-lived offer/answer and ICE candidate documents, device presence, pairing state, and session metadata.
- Use STUN for connectivity discovery and a TURN relay for networks where direct peer-to-peer connectivity fails. TURN credentials must be short-lived and issued by a trusted backend; never ship permanent TURN secrets in the APK.
- WebRTC media is encrypted in transit by DTLS-SRTP. Firestore security rules must enforce owner/device membership and prevent arbitrary reads or writes.

### 3. Android lifecycle and privacy

- Camera/microphone capture must be started by an explicit user action while the app is visible. Android's camera/microphone foreground-service restrictions must be respected; do not promise silent auto-start after reboot or arbitrary background launch.
- The camera service must show an ongoing notification with a clear Stop action. Camera/microphone privacy indicators remain controlled by Android.
- If permission is revoked, the camera service stops and presence changes to offline.
- Handle process death, network changes, thermal pressure, low battery, and camera-in-use errors. Reconnect with bounded exponential backoff.
- A persistent charging/Wi-Fi connection improves uptime but does not guarantee 24/7 availability; Android/OEM battery management and thermal protection can still stop or throttle work.

### 4. Recording and motion events

- First milestone: local recording on the camera device with explicit storage quota, retention policy, and playback list.
- Next milestone: motion detection and push notifications. Motion alerts must not upload continuous video by default.
- Audio monitoring is opt-in and clearly indicated on both devices.
- Recording indicators and controls must remain visible; no covert recording mode.

## Delivery milestones

1. **Foundation (this branch)**: isolate the CCTV module, document transport/security/lifecycle contracts, and preserve all existing BLE behavior.
2. **Local camera proof**: CameraX preview + explicit camera service lifecycle + local recording on the camera device.
3. **Pairing/signaling**: authenticated device pairing, Firestore rules/schema, session expiry, and presence.
4. **Remote WebRTC**: live video first, then optional audio, STUN/TURN fallback, reconnect and viewer controls.
5. **Reliability**: motion alerts, storage retention, network-loss handling, thermal/battery status, and two-phone field testing.

## Security invariants

- No public unauthenticated camera streams.
- No permanent shared pairing secret or TURN credential embedded in source or APK.
- Pairing codes are single-use, short-lived, and rate-limited.
- Only explicitly paired owner/viewer identities can access signaling documents.
- Camera/microphone use is explicit, visible, and stoppable from the notification.
- Firestore rules are deny-by-default for CCTV collections.

## Not implemented yet

This document is an engineering foundation, not a working CCTV feature. No camera capture, remote stream, pairing UI, recording, notifications, or server-side TURN credential issuance is implemented by this commit. Those require code and device/network testing in the milestones above.
