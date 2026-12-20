# e-Tag Remote CCTV — STUN-only foundation

## Runtime architecture
- Firebase Authentication identifies camera owner and viewer.
- Firestore stores pairing, request/session metadata, SDP and ICE candidates. Video media travels directly between peers through WebRTC when the network permits.
- Pairing uses a single-use QR token. Revocation retains a tombstone so both endpoints can observe it; re-pairing requires a fresh QR token.
- Camera foreground service owns the camera peer; viewer screen owns the viewer peer. Both close local WebRTC peers when the pair is revoked.
- Firestore rules block new requests, SDP writes and ICE access after revocation.
- ICE uses public STUN discovery endpoints only. No TURN server, TURN credential, Cloud Function deployment or paid relay service is required by the Android connection path.

## STUN-only connectivity limits
- STUN discovers public address mappings; it does not relay audio or video.
- Direct peer connectivity is best-effort. Symmetric NAT, carrier-grade NAT combinations, restrictive firewalls and some mobile networks can prevent a direct path.
- If a direct ICE path cannot be established, the call may fail. This is an expected limitation of the no-TURN decision, not proof that Firestore signaling is broken.
- The app must report connection failure clearly and must not claim that STUN guarantees connectivity across different networks.

## Revocation contract
- Owner changes the pair document to `revoked`; it is retained as a tombstone.
- The tombstone closes authorization for new requests, session negotiation and ICE exchange.
- Both endpoints can read the tombstone; listeners close local WebRTC peers and release media resources.
- Owner closes active sessions and scrubs stored SDP.
- A new QR token is required to pair the same viewer again.

## Lifecycle contract
- Camera streaming starts only after explicit foreground user action and remains owned by a camera foreground service with a persistent Stop notification.
- Viewer streaming is owned by the viewer screen lifecycle and closes on Stop or screen disposal.
- Process death terminates the local peer; session expiry is the stale-session bound. A new request creates a new session rather than reusing stale SDP.
- Android/OEM power management, thermal limits and network transitions can still interrupt a session; this is not a 24/7 uptime guarantee.

## Verification gate
CI builds the Android APK and runs Firestore Emulator security tests and JVM tests. Automated checks do not replace physical two-device validation.
Field validation must cover same-Wi-Fi direct connection, different Wi-Fi/mobile networks, relay absence, revocation during active video, service stop, app navigation, process death, permission denial and network switching.
