# Mesh-Link — Prioritized Remediation Roadmap

**Roadmap Date:** 2026-12-22 12:10 IST  
**Companion Audit Report:** [MESH_LINK_COMPLETE_PROJECT_AUDIT_20261222_1210.md](file:///Users/durgaprasadml/Developer/Mesh-Link/docs/audit/MESH_LINK_COMPLETE_PROJECT_AUDIT_20261222_1210.md)  
**Scope:** Full remediation plan for all **69 confirmed issues** (**16 P0**, **26 P1**, **18 P2**, **9 P3**) identified through source-code inspection, automated testing, and physical-device wireless verification.  

---

## 1. All Confirmed Issues Grouped by Priority

### P0 — Critical Blockers (16 Issues — Must Fix Before Any Beta or Public Release)
- **`ML-P0-01`**: Automatic peer verification & async MITM key-overwrite race in `KeyExchangeHandler` / `TrustManager` / `SessionManager`
- **`ML-P0-02`**: Public-key possession treated as cryptographic verification (even for `BLOCKED`/`REVOKED` peers) in `UserRepositoryImpl`
- **`ML-P0-03`**: Behavioral trust score (`>60` / 11 packets) auto-promoting `DISCOVERED → VERIFIED` in `TrustManager`
- **`ML-P0-04`**: Missing/bypassed v2 AAD checks (`IncomingPacketDispatcher`, `CorePacketDispatcher`, `WifiSocketTransport`, `VoiceTransport`, `VideoTransport`)
- **`ML-P0-05`**: Unauthenticated BLE Stage A SOS announcement (unkeyed 16-bit SHA-256) shown as `Verified Sender`
- **`ML-P0-06`**: Stage B SOS allows unsigned bypass & self-signed key spoofing as `Verified Sender` + profile overwrite (`BroadcastHandler`)
- **`ML-P0-07`**: Silent plaintext transmission fallback & unicast cleartext fan-out in `WifiSocketTransport.sendPacket()`
- **`ML-P0-08`**: `RetryCoordinator` & `RetryWorker` re-sending `LOCATION`, `IMAGE`, `VOICE`, `SOS` as `PacketType.TEXT` over BLE (live-confirmed corruption + false `DELIVERED` ACKs)
- **`ML-P0-09`**: `TransferCache` path traversal via unsanitized remote `packet.transferId`
- **`ML-P0-10`**: Unauthenticated `BEACON` profile/route/Wi-Fi connect poisoning & local profile/photo overwrite (`BeaconHandler`, `UserRepositoryImpl`, `ProfileSyncManager`)
- **`ML-P0-11`**: `BluetoothGattServer` `DeadObjectException` 1 ms infinite spin loop & unrecovered GATT server after BT crash/toggle (live-confirmed on Device B)
- **`ML-P0-12`**: Infinite tight offline retry loop (`DeliveryTracker ↔ RetryCoordinator ↔ MeshRouter`) on `PacketFailed`
- **`ML-P0-13`**: Local `"Loud Alarm"` violating SOS reqs #6–8 (siren, infinite vibration, full-screen lockscreen takeover) & `EmergencyAlarmActivity` frame-1 self-finish
- **`ML-P0-14`**: `VoiceTransport.sendVoiceFrame()` missing `mimeType` causing silent BLE fallback (violates strict Wi-Fi Direct-only audio rule)
- **`ML-P0-15`**: Setting profile photo creates shadow `"User"` row in Room overwriting local display name & forcing `"Mesh Peer"` on all peers
- **`ML-P0-16`**: `Clear Media Cache` permanently deleting active SOS emergency camera photos as orphans (`SettingsViewModel` / `CacheManager`)

### P1 — High Priority (26 Issues — Required for Stable Release Candidate)
- **`ML-P1-01`**: RAM-only replay watermarks & static `sessionId` resetting on restart
- **`ML-P1-02`**: `TrustManager` duplicate-fingerprint remote DoS blocking legitimate victims + uncanonicalized cache keys
- **`ML-P1-03`**: Weak KDF (unsalted bare SHA-256 without HKDF or directional TX/RX key separation)
- **`ML-P1-04`**: Stale cached keys after rotation/import, replayable `SESSION_REKEY`, 60 s rekey storm & Keystore/software key desync
- **`ML-P1-05`**: Shared `MasterKey.DEFAULT_MASTER_KEY_ALIAS` wipe bricking SQLCipher DB + API 26/27 `NoSuchMethodError` crash in `KeystoreManagerImpl`
- **`ML-P1-06`**: `android:allowBackup="true"` bricking restored SQLCipher DB, leaking unencrypted media/SOS photos/drafts, & `file_paths.xml` exposing entire `filesDir`
- **`ML-P1-07`**: Broken SQLCipher `PRAGMA rekey` migration permanently falling back to plaintext legacy passphrase
- **`ML-P1-08`**: Release-build logcat leaks (raw GPS coords, Wi-Fi Direct WPA passphrase, usernames, plaintext payloads) & broken `mesh_` regex
- **`ML-P1-09`**: BLE GATT dual-role double TX, shared MTU collision, double `KEY_EXCHANGE` on `Ready`, watchdog buffer UAF, unscheduled backoff retry & `disconnect()+close()` leak
- **`ML-P1-10`**: Foreign `0xFFFF` BLE acceptance, `SmartConnectionPolicy` reset every 2 s, `PeerScoreCalculator` floor `20`, uncapped connections & `app_id` churn
- **`ML-P1-11`**: Wi-Fi Direct 4 s `/proc/net/arp` SELinux denial, broken GO→Client TCP, destructive `isTcpPortReachable` probe, socket overwrite assassination, full-file `synchronized(stream)` deadlock & unpaired SOS photo crash
- **`ML-P1-12`**: Routing split-brain (`RoutingTable` always empty vs `RouteCache`), dropped `excludeHop` echo loops (67/36 s live), broken Store-and-Forward, 100 Hz busy-poll & 10 s SOS queue freeze
- **`ML-P1-13`**: SOS 3 s GPS timeout canceling cache fallback, 5 s dual-camera timeout dropping both photos, stuck BLE SOS advertising, false `SENT` status, cold Wi-Fi 10 s race & BLE thumbnail leak
- **`ML-P1-14`**: Android 12–17 background FGS crashes (`BootCompletedReceiver` `QUICKBOOT_POWERON`, `MeshRecoveryWorker`, `MeshLinkApp`, broken `scheduleRestart()`), no-op `pauseMesh()` & no-op Doze policies
- **`ML-P1-15`**: Severe soak CPU/memory drain (82.5% CPU on Device A): Notification 8001 storm, Main-thread O(N) `TelemetryStore.size`, 15 s advertiser restarts, unbounded `BufferPool` & per-frame GPU shaders
- **`ML-P1-16`**: `MessageStateMachine` blocking retry from `PERMANENT_FAILURE`, 4 uncoordinated retry drivers & non-chat packet CAS `null` spam
- **`ML-P1-17`**: Android 12+ Approximate Location permission deadlock & API 31+/33+ `neverForLocation` contradiction silently disabling BLE/Wi-Fi Direct
- **`ML-P1-18`**: Cold-start notification deep-link `NavHost` crash (`MainActivity`)
- **`ML-P1-19`**: Broadcast not connectionless, false `SENT` with 0 peers, >500-byte UTF-8 JSON crash & 10-minute duplicate drop
- **`ML-P1-20`**: `ImageCompressor` EXIF 90° rotation bug, `cacheDir` sent-image storage, unhandled `SecurityException`, `assembleAndVerify()` race & blank checksum bypass
- **`ML-P1-21`**: Custom Camera/Gallery profile photos always overridden by `avatar_01` & R8 stripping `avatar_02..50` in release
- **`ML-P1-22`**: Production release exposing `"Simulate Fatal Crash"` & unconsented Firebase Analytics/Crashlytics telemetry
- **`ML-P1-23`**: Outdated `targetSdk = 34`, restricted Play Store permissions & external release signing verification
- **`ML-P1-24`**: `MeshPacketParser` dropping 7 fields & lacking `protocolVersion`
- **`ML-P1-25`**: Automated test suite OOM crash + 5 failing unit tests & Detekt failure (20 smells / 36 weighted issues)
- **`ML-P1-26`**: `LocationProvider` GPS listener leak, discarded `bestIntermediate` fix & wall-clock staleness/missing accuracy ceiling

### P2 — Medium Priority (18 Issues)
`ML-P2-01` (Identity self-signature & 32-bit IDs), `ML-P2-02` (Profile photo sync chat bubble pollution), `ML-P2-03` (`VoiceRecorder` 60 s drop + `VoicePlayer` thread race + AudioFocus), `ML-P2-04` (`TransferManager` cancel/resume/scheduler/cache bugs), `ML-P2-05` (`UserDao` `LIMIT 1` + `ProfileViewModel` photo removal), `ML-P2-06` (`clearPassphrase=false` + stale `_delegate` + `exportSchema=false`), `ML-P2-07` (Fake/stubbed/ignored Settings screens), `ML-P2-08` (Blank `SearchBar` + Landing skip race), `ML-P2-09` (Nearby multi-hop tap + stale names + lying Home `"Connected"` pill), `ML-P2-10` (ChatDetail/MediaViewer UX, delete confirms, SOS photo wipe, `VoiceRecorder` leak), `ML-P2-11` (SOS TalkBack, `cancelSos()`, `112`, Stage A→B transaction, dup notifications), `ML-P2-12` (Runtime radio unmounting `MainAppScaffold`, mandatory Camera/Notif gates, silent Mic denial), `ML-P2-13` (UTF-16 `?` emoji avatar, `"Nearby Devic..."` truncation, `<48 dp` targets, contrast, font compounding), `ML-P2-14` (Unhandled `CoroutineScope`s, I/O on `Default`, Main-thread `File.exists()` & N+1 DB), `ML-P2-15` (~90 dead/orphaned files + unbounded `emergency/` receive sinks), `ML-P2-16` (Location retry `"Me"` & missing notification), `ML-P2-17` (`TextMessageHandler` keyword drop & `CacheManager` dir mismatch), `ML-P2-18` (Wi-Fi P2P `null` `ChannelListener`, blind single-peer fallback, dead GO cleanup).

### P3 — Low Priority (9 Issues)
`ML-P3-01` (Duplicate configs/managers & dead DI), `ML-P3-02` (Missing DB indexes/FKs, empty migrations `1→7`, stale `DATABASE_VERSION`), `ML-P3-03` (Wrong hardcoded `1.4.0` version & status chips), `ML-P3-04` (Missing dark splash theme, hardcoded dark pills, unused resources, zero localization), `ML-P3-05` (Compiler warnings & God-class refactoring), `ML-P3-06` (Duplicate `SettingsViewModel`, duplicate receiver, unsafe `Activity` cast, tab back arrows), `ML-P3-07` (Non-reactive `BleTransportImpl`, stale `BatteryAwareNetworking`, dead `DistanceEstimator` tiers), `ML-P3-08` (Overlapping enums, mutable `data class` fields), `ML-P3-09` (Tautological unit tests & missing Room/instrumentation tests).

---

## 2. Recommended Implementation Order & Dependencies

### Dependency Graph Between Fixes

```mermaid
flowchart TD
    P105["ML-P1-05: Isolated MasterKeys & API 26 Guard"] --> P107["ML-P1-07: SQLCipher changePassword() Migration"]
    P105 --> P106["ML-P1-06: Disable OS Backup & Scope FileProvider"]
    P124["ML-P1-24: MeshPacketParser Versioning & Full Fields"] --> P004["ML-P0-04: Mandatory v2 AAD & Media AAD"]
    P124 --> P119["ML-P1-19: Broadcast Timestamps & Byte Limit"]
    P001["ML-P0-01: Remove Auto-Verify & Sync Trust Check"] --> P002["ML-P0-02: Remove Key-Possession = Verified"]
    P003["ML-P0-03: Remove Trust-Score Auto-Promotion"] --> P002
    P001 --> P102["ML-P1-02: Fix Duplicate-Fingerprint DoS"]
    P001 --> P103["ML-P1-03: HKDF-SHA256 Directional Keys"]
    P103 --> P101["ML-P1-01: Persistent Replay Watermarks / Fresh Session"]
    P101 --> P004
    P101 --> P104["ML-P1-04: Fix Key Rotation & Rekey Validation"]
    P002 --> P006["ML-P0-06: Pinned-Key Stage B SOS Verification"]
    P006 --> P005["ML-P0-05: Unauthenticated Stage A Guard"]
    P007["ML-P0-07: Fail-Closed Wi-Fi Encryption"] --> P111["ML-P1-11: Wi-Fi Socket Multiplexing & Remove ARP Poll"]
    P004 --> P111
    P011["ML-P0-11: Fix DeadObjectException Spin & pauseMesh()"] --> P109["ML-P1-09: BLE Role/MTU Separation & Serialized Queues"]
    P110["ML-P1-10: BLE Magic Filter, Cap & Backoff Fix"] --> P109
    P109 --> P112["ML-P1-12: Unify RouteCache, ExcludeHop & Signal Queue"]
    P109 --> P115["ML-P1-15: Kill Notif 8001 Storm, Main O(N) & GPU Churn"]
    P012["ML-P0-12: Stop Offline Tight Retry Loop"] --> P116["ML-P1-16: Single Retry Engine & Fix PERMANENT_FAILURE"]
    P116 --> P008["ML-P0-08: Type-Aware Retry Dispatch"]
    P126["ML-P1-26: Fix LocationProvider Timeout & Leak"] --> P113["ML-P1-13: Fix SOS GPS/Camera Timeouts & Adv Stop"]
    P111 --> P113
    P005 --> P113
    P009["ML-P0-09: TransferCache Path Traversal"] --> P120["ML-P1-20: EXIF Rotation, filesDir & Checksum Enforcement"]
    P015["ML-P0-15: Fix Profile Photo Shadow User Row"] --> P121["ML-P1-21: Fix Custom Avatars & R8 Keep Rules"]
    P013["ML-P0-13: Remove SOS Alarm/Fullscreen Violations"] --> P123["ML-P1-23: targetSdk 35/36 & Play Store Permissions"]
    P114["ML-P1-14: Fix Android 14-17 FGS & BootReceiver"] --> P123
    P117["ML-P1-17: Fix Permission Deadlock & neverForLocation"] --> P123
```

### Exact Sequential Implementation Order (Top-to-Bottom)
1. **Security & Data-Safety Containment (Immediate):** `ML-P0-09` (path traversal) → `ML-P0-16` (SOS photo deletion) → `ML-P1-08` (strip release GPS/WPA logs) → `ML-P1-05` (isolated MasterKeys + API 26 guard) → `ML-P1-06` (`allowBackup=false` + `file_paths.xml`) → `ML-P1-07` (SQLCipher `changePassword()`) → `ML-P1-22` (hide prod crash button & gate Firebase).
2. **Protocol, Trust & Cryptography Overhaul:** `ML-P1-24` (`MeshPacketParser` v2 schema) → `ML-P0-01` + `ML-P0-03` + `ML-P0-02` + `ML-P1-02` (trust/verification separation & sync checks) → `ML-P1-03` (HKDF) → `ML-P1-01` (persistent replay state) → `ML-P0-04` (mandatory v2 AAD + media AAD) → `ML-P1-04` (key rotation & rekey hardening) → `ML-P0-07` (Wi-Fi fail-closed encryption) → `ML-P0-10` (beacon/profile self-overwrite guard).
3. **BLE, Wi-Fi Direct, Routing & Performance Stabilization:** `ML-P0-11` (`DeadObjectException` + real `pauseMesh()`) → `ML-P1-10` (BLE ADV magic header, backoff preservation, connection cap) → `ML-P1-09` (single-role BLE TX, separate client/server MTU/state, serialized fragmentation, safe callbacks) → `ML-P1-11` (remove `/proc/net/arp` & TCP probe, frame-level Wi-Fi mux, socket lifecycle) → `ML-P1-12` (remove empty `RoutingTable`, preserve `excludeHop`, fix S&F, remove 100 Hz poll & 10 s SOS block) → `ML-P1-15` (throttle Notif 8001, off-Main `TelemetryStore`, bounded `BufferPool` + `onTrimMemory`, idle canvas pause) → `ML-P1-14` (fix `BootCompletedReceiver`, `MeshRecoveryWorker`, `scheduleRestart()`, Doze policy, remove `MeshRelayService`).
4. **Messaging, Retry, Location, Media, Voice & SOS Reliability:** `ML-P0-12` + `ML-P1-16` + `ML-P0-08` (unified type-aware retry engine + `PERMANENT_FAILURE` fix) → `ML-P0-14` (`VOICE_FRAME` Wi-Fi-only guard) → `ML-P1-26` (`LocationProvider` cleanup & `bestIntermediate`) → `ML-P0-05` + `ML-P0-06` + `ML-P0-13` + `ML-P1-13` (complete SOS security, compliance, GPS/camera timeouts, cold Wi-Fi, stopped BLE adv) → `ML-P1-20` (EXIF rotation, `filesDir/mesh_media`, `assembleAndVerify` lock, strict checksums) → `ML-P1-19` (Broadcast byte validation, timestamps, error handling) → `ML-P0-15` + `ML-P1-21` (fix profile shadow `"User"` row & custom/R8 avatars).
5. **Permissions, Navigation, UI Completeness & Release Readiness:** `ML-P1-17` (fix Approximate Location deadlock & `neverForLocation`) → `ML-P1-18` (cold-start notification deep-link buffer) → `ML-P2-01`–`ML-P2-18` (QR/fingerprint verification UI or clear unverified UX, remove/wire fake settings, fix SearchBar/TalkBack/touch targets/emoji avatar/dead sinks) → `ML-P1-23` (`targetSdk 35/36`, AGP 8.5.1+, Play Store permissions, release signing) → `ML-P1-25` (fix all tests, OOM executor, Detekt) → `ML-P3-01`–`ML-P3-09` (cleanup & refactoring).

---

## 3. High-Risk Changes Requiring Special Care

1. **Keystore `MasterKey` Separation (`ML-P1-05`) & SQLCipher Key Migration (`ML-P1-07`):** Existing installs store `mesh_db_config_enc`, `mesh_peer_keys`, `mesh_peer_signing_keys`, and `mesh_identity_prefs` encrypted under `MasterKey.DEFAULT_MASTER_KEY_ALIAS`. Migrating to isolated aliases must read from the legacy alias, copy to a newly aliased file, verify readability, and only then retire the old file — never delete `DEFAULT_MASTER_KEY_ALIAS` while any store still uses it.
2. **Protocol & Crypto Wire Format Upgrades (`ML-P0-01`, `ML-P0-04`, `ML-P1-03`, `ML-P1-24`):** Introducing HKDF directional keys, mandatory `"v2|"` AAD, signed `senderId` in `KEY_EXCHANGE`, and `protocolVersion` in `MeshPacketParser` will break wire interoperability with older beta APKs unless version negotiation (`v3` → `v4`) is implemented cleanly (or a coordinated clean-break protocol bump is accepted pre-GA).
3. **Room Schema Migration for Replay Watermarks & Local User Deduplication (`ML-P1-01`, `ML-P0-15`):** Adding replay state columns/tables and merging duplicate `(canonical8Char, name="User")` + `(mesh-UUID, realName)` rows requires an explicit Room `Migration(13, 14)` tested with `MigrationTestHelper` and `exportSchema = true` (never enable `fallbackToDestructiveMigration`).
4. **BLE ADV Magic Header (`ML-P1-10`):** Adding magic bytes inside the 31-byte legacy BLE advertisement payload must stay within Android's strict 31-byte primary ADV limit (e.g., 2-byte Company/Magic + 1-byte version + 8-byte canonical ID + 1-byte capabilities + 16-byte service UUID in scan response, or 16-bit service UUID in primary ADV).
5. **Unpaired SOS Responder Media Transfer (`ML-P1-11`, `ML-P1-13`):** Allowing nearby unverified/unpaired responders to retrieve Stage B SOS photos over Wi-Fi Direct without silently disabling encryption for 1:1 chats requires a dedicated **ECDSA-signed SOS bundle** (verified against embedded key -> displayed explicitly as `"Unverified Sender"` unless pinned & verified) or an ephemeral unauthenticated ECDH session strictly scoped to SOS retrieval.
6. **`targetSdk = 35/36` Upgrade (`ML-P1-23`):** Triggers mandatory Android 15 edge-to-edge enforcement across all Compose screens (`enableEdgeToEdge()`, window insets padding), strict `BOOT_COMPLETED` FGS restrictions, and `foregroundServiceType` enforcement.

---

## 4. Suggested Test Cases for Every P0 and P1 Fix

| Issue ID | Concrete Automated & Integration Test Cases |
|---|---|
| **ML-P0-01** | (1) `KeyExchangeHandler` with new peer -> `TrustEntity.verificationStatus == NOT_VERIFIED`, `trustLevel == DISCOVERED`; (2) Changed key for existing peer -> synchronous rejection BEFORE `storePeerPublicKey()` is ever called; (3) Mutated `senderId`/`displayName` -> ECDSA verify fails & packet dropped. |
| **ML-P0-02** | `UserRepositoryImpl.isPeerCryptographicallyVerified()` returns `false` for TOFU-only key, `false` for `BLOCKED` peer with stored key, `false` for `REVOKED` peer with stored key, and `true` ONLY when `VerificationStatus.VERIFIED && !isBlockedOrRevoked() && hasPinnedSigningKey`. |
| **ML-P0-03** | Call `increaseTrustScore(peer, 1)` 100 times on `DISCOVERED` peer -> assert `trustLevel == DISCOVERED` and `isPeerVerified() == false`. |
| **ML-P0-04** | (1) Send `encrypted=true` packet lacking `"v2|"` to `IncomingPacketDispatcher` -> dropped, handler never invoked; (2) `generateAad()` returns `null` for blocked peer -> `CorePacketDispatcher` returns failure without transmitting; (3) Tamper `chunkIndex` or `offset` in Wi-Fi media chunk -> GCM `AEADBadTagException`. |
| **ML-P0-05** | `receiveSosAnnouncement()` with known verified peer ID -> persisted Stage A placeholder ALWAYS tagged unauthenticated / never `isSenderVerified == true` until signed Stage B matches pinned key. |
| **ML-P0-06** | `BroadcastHandler.receiveSosMessage()`: (1) unsigned SOS -> rejected or quarantined as unverified (never `Verified Sender`); (2) self-signed with non-pinned key -> never `Verified Sender`; (3) mutated `message`/`senderName` -> signature verification fails; (4) `saveOrUpdatePeerProfile` never called on unauthenticated SOS. |
| **ML-P0-07** | `WifiSocketTransport.sendPacket()` with missing peer key and `REQUIRED` policy -> returns error, `0` bytes written to `OutputStream`; unicast packet with 2 connected IP streams writes ONLY to resolved `peerHostsByMeshId[targetId]`. |
| **ML-P0-08** | Queue `TEXT`, `LOCATION`, `IMAGE`, `VOICE`, and `SOS` rows in `QUEUED` -> run `RetryCoordinator` & `RetryWorker` -> verify `TextMessageHandler` invoked ONLY for `TEXT`, `LocationMessageHandler` for `LOCATION`, `TransferManager` Wi-Fi-only for `VOICE`, zero `PacketType.TEXT` emitted for non-text rows. |
| **ML-P0-09** | `TransferCache` given `transferId` values `"../db"`, `"a/b"`, `"..\\x"`, `""` -> throws `IllegalArgumentException` or writes strictly inside `stagingDir.canonicalFile`. |
| **ML-P0-10** | (1) Incoming `BEACON`/`KEY_EXCHANGE`/`SOS`/`image/webp` with `senderId == localCanonicalId` -> rejected, local user row & photo untouched; (2) Unsolicited `image/webp` with no pending hash -> rejected by `ProfilePhotoManager`; (3) Unauthenticated `BEACON` with `reqWifiConnect=true` -> ignored. |
| **ML-P0-11** | Mock `BluetoothGattServer.notifyCharacteristicChanged()` throwing `DeadObjectException` -> `GattNotificationManager` immediately aborts queue, nulls `gattServer`, emits server-reset event without retrying; `pauseMesh()` stops scanner/advertiser/watchdog/GATT server. |
| **ML-P0-12** | Emit `PacketFailed` while `connectedPeers` is empty -> assert `RetryCoordinator` schedules `0` immediate retries (`delayMs > 0` or waits for reconnect event); verify no loop over 1 s virtual clock. |
| **ML-P0-13** | Verify `AndroidManifest.xml` omits `USE_FULL_SCREEN_INTENT`, `DISABLE_KEYGUARD`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `EmergencyAlarmActivity`, `EmergencyAlarmService`; `SosScreen` has no siren/fullscreen trigger. |
| **ML-P0-14** | `TransportPolicy.shouldAllowBleFallback(PacketType.VOICE_FRAME, payloadSize = 100, mimeType = null)` returns `false`; `IntelligentTransportManager` with `preferredTransport = "BLE"` refuses BLE for `VOICE_FRAME` and `audio/*` (case-insensitive). |
| **ML-P0-15** | `setupProfile("Alice")` followed by `notifyProfilePhotoUpdated(...)` and `updateProfile("Alice2")` -> Room `users` contains exactly ONE local row with `name == "Alice2"` (no `"User"` shadow row), and `KeyExchangeHandler` includes `"Alice2"`. |
| **ML-P0-16** | Persist SOS `MessageEntity` with `mediaPath = "{\"front\":\"/files/sos_media/f.jpg\",\"rear\":\"/files/sos_media/r.jpg\"}"` -> run `clearMediaCache()` -> assert both files still exist on disk. |
| **ML-P1-01** | Persist session counters in in-memory Room DB, recreate `SessionManager`, replay previous `v2|` packet -> rejected as replay; verify fresh peer packet accepted without trust penalty. |
| **ML-P1-02** | Register Alice (`fpA`), submit forged `KEY_EXCHANGE` from `attackerId` with `fpA` -> Alice stays unblocked (`!BLOCKED`), `attackerId` is rejected/blocked; verify `TrustManager` canonicalizes all method args. |
| **ML-P1-03** | Derive keys for `(A, B)` and `(B, A)` -> assert `A.txKey == B.rxKey`, `A.rxKey == B.txKey`, and `A.txKey != A.rxKey`; verify `A` cannot decrypt its own reflected ciphertext. |
| **ML-P1-04** | (1) `rotateIdentityKeys()` clears `derivedKeys` & `SessionManager`; (2) Replay identical `SESSION_REKEY` or out-of-order `nextKv` -> rejected; (3) Advance virtual clock 60 min after rekey -> only 1 rekey triggered (not 60). |
| **ML-P1-05** | Robolectric `@Config(sdk = [26, 27])` test calling `KeystoreManagerImpl.encrypt/decrypt` passes without `NoSuchMethodError`; failing `peerKeyStore` does not delete SQLCipher's `MasterKey` alias. |
| **ML-P1-06** | Assert merged release manifest has `android:allowBackup="false"`, `data_extraction_rules.xml` excludes all domains, and `FileProvider.getUriForFile()` rejects `filesDir/datastore/...`. |
| **ML-P1-07** | Create legacy-passphrase SQLCipher DB in `androidTest`, run `DatabaseSecurityManager.getDatabasePassphrase()`, verify `KEY_MIGRATION_STATE == MIGRATED`, legacy pref deleted, DB reopens with derived key. |
| **ML-P1-08** | With `LOGGING_ENABLED = false`, assert `MeshLogger.i/w/e` emit 0 Logcat calls; test `PrivacyLogInterceptor.redact()` on `mesh-1234abcd-...`, `lat=12.3456`, `passPhrase=secret12`, and colon-hex fingerprints. |
| **ML-P1-09** | Unit tests for separate client/server MTU tables, single `KEY_EXCHANGE` across `Connected + Ready`, generation-token ignoring late `onCharacteristicWrite` after watchdog, and delayed backoff flush execution. |
| **ML-P1-10** | Reject foreign `0xFFFF` scan record without Mesh magic/UUID; preserve `SUSPENDED` backoff across subsequent ADVs; cap active GATT clients at 5 and close non-Mesh devices lacking `MSG_CHAR_UUID`. |
| **ML-P1-11** | Verify zero `/proc/net/arp` reads; run two simultaneous `WifiSocketTransport` streams + `sendPacket()` on loopback TCP sockets without deadlock or timeout; verify replaced socket does not kill replacement. |
| **ML-P1-12** | 3-node test (`A ↔ B ↔ C`): Beacon from B advertises A & C from `RouteCache`; flooded packet from A forwarded by B to C ONLY (`excludeHop = A`), 0 echoes to A; S&F triggers when only sender connected; 0 busy-poll wakeups when queue empty. |
| **ML-P1-13** | (1) Indoor SOS with slow GPS -> falls back to cached fix within timeout (never `null` if cached exists); (2) Slow rear camera -> front photo preserved & compressed; (3) `resetSos()` calls `stopSosAdvertising()`; (4) `status == SENT` only after real Wi-Fi ACK; (5) 0 BLE thumbnails for SOS. |
| **ML-P1-14** | `BootCompletedReceiver` ignores `QUICKBOOT_POWERON`; `MeshRecoveryWorker` never calls `startForegroundService()` in background; `pauseMesh()` stops all radios & watchdog; `AdaptiveMeshPowerManager` reduces scan/beacon cadence in Doze. |
| **ML-P1-15** | Emit 50 `scannedDevices` updates with same `size == 2` -> `NotificationManager.notify(8001)` called once; `BufferPool` enforces total byte cap & releases on `onTrimMemory()`; `TelemetryStore` size check is O(1). |
| **ML-P1-16** | `MessageStateMachine` allows explicit user retry from `PERMANENT_FAILURE` and `EXPIRED` → `QUEUED`; `RetryWorker.doWork()` suspends until retries complete; `DeliveryTracker` ignores non-chat packet IDs. |
| **ML-P1-17** | Grant `COARSE` only (deny `FINE`) on API 31+ -> no deadlock; deny Location + grant BT/Nearby Wi-Fi on API 33+ -> `BluetoothPermissionCheckerImpl` & `WifiP2pPermissionHandler` return `true`. |
| **ML-P1-18** | Cold-start `MainActivity` with chat notification `Intent` extras -> lands cleanly in `ChatDetailScreen` after `StartupState.MAIN_APP` without crash. |
| **ML-P1-19** | Send 500-emoji broadcast in `BroadcastViewModel` -> validation error shown (no crash); send `"Hello"` twice 5 s apart -> both delivered; 0 peers connected -> error shown, not `SENT`. |
| **ML-P1-20** | Compress JPEG with EXIF `ORIENTATION_ROTATE_90` -> output bitmap upright; concurrent final chunks -> single `assembleAndVerify()` execution; blank SHA-256 -> transfer rejected; sent file persisted in `filesDir/mesh_media`. |
| **ML-P1-21** | `UserAvatarImage` with `content://` URI invokes `AsyncImage` (not `avatar_01`); release R8 APK smoke test loads `avatar_01` through `avatar_50`. |
| **ML-P1-22** | Production release build hides Developer Options & crash simulator; Firebase Analytics collection disabled until opt-in. |
| **ML-P1-23** | `./gradlew :app:bundleProductionRelease :app:lintProductionRelease` passes with `targetSdk >= 35` and zero restricted-permission lint warnings. |
| **ML-P1-24** | `MeshPacketParser.fromJson(toJson(packet))` round-trips all fields (`transport`, `timestamp`, `protocolVersion`, etc.), rejects unknown `PacketType`, handles JSON `null`. |
| **ML-P1-25** | Full `./gradlew :app:testProductionDebugUnitTest :app:detekt` completes all 190+ test files with 0 failures, 0 OOMs, and 0 Detekt issues. |
| **ML-P1-26** | `LocationProvider` removes GPS listener if `NETWORK_PROVIDER` throws; returns `bestIntermediate` on timeout; uses monotonic `elapsedRealtimeNanos` and rejects `accuracy > 250 m`. |

---

## 5. Physical-Device Testing Requirements (Post-Fix Release Gate)

Before approving any release candidate, re-execute ALL tests on **at least 3 physical Android devices across >=2 OEMs (including Android 12, 14, and 15/16/17)** plus an **Android 8.0/8.1 (API 26/27) smoke device/emulator**:
1. **PHY-01–PHY-03 (Discovery & Username):** Confirm actual usernames (including after setting/changing custom profile photos) appear within `<5 s`, 0 foreign `0xFFFF` connections, 0 `"Mesh Peer"` regressions, stable `app_id`.
2. **PHY-04–PHY-06 & PHY-11 (Text & Background):** Bidirectional A↔B + burst + backgrounded + screen-off Doze reception within `<5 s` with notifications and accurate `✓✓` ACKs.
3. **PHY-07 (Location):** Both direct and delayed-retry location sends render interactive `LocationMessageCard` with `Open in Maps` and **zero raw coordinates in `adb logcat`**.
4. **PHY-08 (Voice Notes A→B & B→A):** Verify Wi-Fi Direct ONLY (zero BLE fallback), 60 s auto-stop saves/sends cleanly, playback works with AudioFocus, **zero WPA passphrase in `adb logcat`**.
5. **PHY-09 (Images — Small, Large, Portrait Camera, Interrupted/Resumed):** Upright EXIF orientation, SHA-256 verified, survives `Clear Media Cache`.
6. **PHY-10 & PHY-12 (Process Death, BT Toggle & Reconnection):** `am force-stop` + BT OFF→ON + Wi-Fi OFF→ON recovery with 0 `DeadObjectException` loops and intact replay protection.
7. **PHY-13–PHY-15 (Cold & Warm Wi-Fi SOS + Spoofing Test):** Cold Wi-Fi Stage B arrives reliably with GPS + compressed front & rear photos; `Return to Safe` stops BLE SOS advertising immediately; forged/unsigned/unpinned SOS rejected or clearly marked `"Unverified Sender"`; zero siren/prolonged vibe/forced fullscreen.
8. **3-Device Out-of-Range Relay (`A ↔ B ↔ C`):** Direct A↔B, Direct B↔C, relayed A↔C through B (text only, 0 echo loops, 0 multi-hop SOS forwarding), plus peer disappearance/recovery.
9. **PHY-16 (60-Minute Soak Under Mixed Traffic):** Screen-off & active soak confirming `<5%` idle CPU, zero memory/swap leak, zero SELinux AVC denials, zero `GattNotificationManager` watchdog storms, and responsive text/SOS during concurrent media transfer.

---

## 6. Release Blockers Summary

**Hard Release Blockers (Must ALL be resolved before Beta/GA):**
- All **16 P0 issues** (`ML-P0-01` through `ML-P0-16`).
- All **26 P1 issues** (`ML-P1-01` through `ML-P1-26`).
- Play Store external prerequisites: valid release keystore/Play App Signing, live Privacy Policy URL, accurate Data Safety form, and `targetSdk >= 35/36` compliance.

---

## 7. Recommended Remediation Phases & Exit Criteria

### Phase 0 — Immediate Safety & Data-Loss Containment (Week 1)
- **Issues:** `ML-P0-09`, `ML-P0-16`, `ML-P0-13`, `ML-P0-14`, `ML-P1-05`, `ML-P1-06`, `ML-P1-07`, `ML-P1-08`, `ML-P1-22`.
- **Exit Criteria:** Zero path traversal; `Clear Media Cache` preserves SOS photos; SOS siren/fullscreen permissions & components removed; `VOICE_FRAME` strictly blocked from BLE; API 26/27 emulator boots cleanly; `allowBackup="false"`; SQLCipher `changePassword()` migration passes instrumentation test; release logcat emits 0 GPS coords/WPA passphrases; production crash button hidden & Firebase opt-in gated.

### Phase 1 — Cryptography, Identity & Trust Foundation (Weeks 2–3)
- **Issues:** `ML-P1-24`, `ML-P0-01`, `ML-P0-02`, `ML-P0-03`, `ML-P0-04`, `ML-P0-05`, `ML-P0-06`, `ML-P0-07`, `ML-P0-10`, `ML-P0-15`, `ML-P1-01`, `ML-P1-02`, `ML-P1-03`, `ML-P1-04`, `ML-P2-01`, `ML-P2-02`, `ML-P2-05`, `ML-P2-06`.
- **Exit Criteria:** Zero automatic verification paths; `isPeerCryptographicallyVerified()` requires explicit out-of-band verification; mandatory v2 AAD + media AAD + HKDF directional keys + persistent replay watermarks; pinned-key Stage B SOS auth (including negative `PHY-15` spoof test passing in debug harness); Wi-Fi Direct fails closed on missing key; profile photo no longer creates `"User"` shadow row or pollutes chat; security regression suite 100% green.

### Phase 2 — Wireless Transport, Routing & Background Stabilization (Weeks 4–5)
- **Issues:** `ML-P0-11`, `ML-P0-12`, `ML-P1-09`, `ML-P1-10`, `ML-P1-11`, `ML-P1-12`, `ML-P1-14`, `ML-P1-15`, `ML-P1-16`, `ML-P0-08`, `ML-P2-14`, `ML-P2-18`.
- **Exit Criteria:** `PHY-01`–`PHY-06`, `PHY-10`–`PHY-12`, and `PHY-16` (60-minute physical soak on >=2 OEMs) ALL PASS with `<5%` idle CPU, `0` `DeadObjectException` loops, `0` SELinux `/proc/net/arp` denials, `0` Notification 8001 storms, `0` echo routing loops, clean BT OFF→ON recovery, reliable background text delivery with notifications, and type-safe retry engine (`PERMANENT_FAILURE` manual retry works).

### Phase 3 — SOS, Location, Media, Voice & Broadcast Reliability (Week 6)
- **Issues:** `ML-P1-13`, `ML-P1-19`, `ML-P1-20`, `ML-P1-26`, `ML-P2-03`, `ML-P2-04`, `ML-P2-11`, `ML-P2-16`, `ML-P2-17`.
- **Exit Criteria:** Cold-Wi-Fi & warm-Wi-Fi `PHY-13`/`PHY-14` PASS (GPS + compressed upright front/rear photos arrive via Wi-Fi Direct only; `Return to Safe` stops BLE SOS adv; TalkBack can trigger SOS); `PHY-07` Location renders `LocationMessageCard` even after retry; `PHY-08` Voice Notes PASS both A→B and B→A (including 60 s auto-stop); `PHY-09` Images upright & checksum-verified; Broadcast passes >500-byte multibyte & repeat-text tests.

### Phase 4 — Permissions, UI/UX Polish, Dead-Code Pruning & Release Gate (Weeks 7–8)
- **Issues:** `ML-P1-17`, `ML-P1-18`, `ML-P1-21`, `ML-P1-23`, `ML-P1-25`, `ML-P2-07`, `ML-P2-08`, `ML-P2-09`, `ML-P2-10`, `ML-P2-12`, `ML-P2-13`, `ML-P2-15`, and `ML-P3-01`–`ML-P3-09`.
- **Exit Criteria:** All fake/stubbed Settings screens either wired to real persistence/runtime or removed; QR/fingerprint verification UI implemented (or unverified badges made unambiguous); Approximate Location deadlock & cold-start deep-link crash fixed; custom avatars + R8 `avatar_01..50` verified in minified release AAB; ~90 dead/orphaned files & unbounded `emergency/` sinks removed or quarantined; `targetSdk >= 35/36` + 16 KB release AAB verified; `./gradlew :app:testProductionDebugUnitTest :app:detekt :app:lintProductionRelease :app:bundleProductionRelease` 100% green; full 3-device physical acceptance matrix signed off.
