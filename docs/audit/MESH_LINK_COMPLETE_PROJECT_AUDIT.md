# MESH-LINK — COMPLETE PROJECT AUDIT

**Repository:** `/Users/durgaprasadml/Developer/Mesh-Link`  
**Git Branch / HEAD:** `july30-ui` (`970ce27`) with **45 modified files** (`M`) and **5 untracked entries** (`??`) preserved untouched  
**Audit Date:** 2026-11-13  
**Audit Type:** Read-only full-stack technical audit (source code, architecture, security, database, networking, UI/UX, build/compatibility, test suite, and repo artifacts)  

> **Verification Scope Note:** No source code, build configuration, or existing reports were modified. Unit tests (`:app:testProductionDebugUnitTest --offline`) and APK 16 KB alignment checks were executed directly. Detekt and Android Lint failed in offline mode due to missing cached artifacts, and **0 Android devices/emulators** were attached via `adb`, so runtime hardware features (BLE GATT, Wi-Fi Direct P2P, GPS, CameraX, VoiceRecorder/Player playback, notifications, instrumentation tests, and Macrobenchmark) remain **unverified on physical hardware**.

---

## 1. Executive Summary

Mesh-Link is an ambitious offline Android mesh-messaging and emergency SOS application built over Bluetooth Low Energy (BLE GATT + advertising/scanning), Wi-Fi Direct TCP sockets, SQLCipher-encrypted Room persistence, and Jetpack Compose Material 3 UI. However, **the codebase is currently NOT production-ready** and exhibits a sharp divide between its engineering documentation/claims and its actual implementation.

Key high-level findings:

1. **Critical Security & Trust Bypasses (`P0`):**
   - `KeyExchangeHandler` immediately promotes peers to `TrustLevel.VERIFIED` and `VerificationStatus.VERIFIED` (`KeyExchangeHandler.kt:121-143, 264-284`) on any self-asserted BLE `KEY_EXCHANGE` packet without out-of-band fingerprint or QR confirmation (`Trust/` QR verification is completely unwired).
   - `TrustManager` auto-promotes `DISCOVERED -> VERIFIED` once score exceeds `60` (after 11 valid packets starting from `50`, `TrustManager.kt:228-230`), `UserRepositoryImpl.isPeerCryptographicallyVerified()` (`UserRepositoryImpl.kt:390-421`) returns `true` if any key exists in DB or key stores, and `SessionManager.getSession()` (`SessionManager.kt:41-66`) auto-restores sessions with hardcoded `verified = true` and counters reset to `0` (creating a cross-restart replay DoS risk).
   - `IncomingPacketDispatcher.dispatch()` (`IncomingPacketDispatcher.kt:167-180`) only enforces `"v2|"` AAD/session replay validation **if** the sender includes the `"v2|"` prefix; packets without `"v2|"` bypass replay protection while still incrementing peer trust scores (`line 190`).
   - `SosAnnouncement` (`SosAnnouncement.kt:82-89, 145-170`) uses an unkeyed 2-byte SHA-256 truncation (trivially spoofable), while `BroadcastHandler.receiveSosMessage()` (`BroadcastHandler.kt:321-332`) skips signature checks if `"signingPubKey"`/`"signature"` are omitted and never verifies that `"signingPubKey"` matches the sender's known signing identity.
2. **SOS Emergency Requirement Violations (`P0`):**
   - `BleRepositoryImpl.sendSosMedia()` (`BleRepositoryImpl.kt:647-700`) queues SOS messages/media to multi-hop `meshRouter.routeTable.keys` and historical `activeChatPeers`, marking eligible peers `DeliveryStatus.SENT` prematurely before Wi-Fi Direct transfer completes, and `MeshMessagingManager.retryPendingMessages()` (`MeshMessagingManager.kt:250-303`) retries SOS attachments separately via `TransferManager` and also marks `SENT` before transfer completion — violating direct-range-only and no-multi-hop SOS rules.
   - `EmergencyAlarmManager` (`EmergencyAlarmManager.kt:45-308`, wired to `SosScreen`'s manual `"Loud Alarm"` chip) loops a siren at un-restored max volume with infinite `[0, 500, 500]` vibration, infinite deprecated `FULL_WAKE_LOCK`, and lockscreen-bypassing `EmergencyAlarmActivity` (incoming SOS alerts do not invoke it and instead use `NotificationHelper.showSosNotification`, which complies with the short 250ms vibration rule).
3. **Severe Lifecycle, Background & Performance Bugs (`P0`–`P1`):**
   - `MeshRelayService.onDestroy()` unconditionally calls `meshRepository.stopMesh()` (`MeshRelayService.kt:279-284`) even when stopping itself because `MeshBackgroundService` is already running (`lines 136-142`), risking killing the active mesh engine.
   - `MeshRouter.startQueueProcessorLoop()` spins at `100 Hz` (`delay(10)`, `MeshRouter.kt:561-565`) forever on `@ApplicationScope`, while `IntelligentTransportManager` blocks the single routing loop for up to `10_000 ms` polling `!isWifiAvailable()` on SOS packets (`IntelligentTransportManager.kt:228-238`).
   - `WifiP2pManagerFacade.ensureConnected()` (`WifiP2pManagerFacade.kt:210-330`) has a single-group trap (returns `true` if connected to *any* peer, ignoring target identity) and logs the Wi-Fi Direct group passphrase in plaintext (`line 570`).
   - `DeliveryTracker` (`DeliveryTracker.kt:27, 59, 75`) fires `RetryCoordinator.triggerImmediateRetryForPacket` with `delayMs = 0L` after an 8s ACK timeout, while `RetryCoordinator.kt:240` calls `meshRepository.sendMessage()` for non-`TEXT` pending types too.
4. **Massive Dead / Disconnected Code & False Documentation:**
   - Entire packages (`com.meshlink.recovery` [7 files], `com.meshlink.metrics` [13 files], `com.meshlink.analytics.engine` [6 files], `com.meshlink.video` [8/9 files], `com.meshlink.voice` [9/9 files], `com.meshlink.trust` [14/17 files]) and half of `com.meshlink.emergency` are unused in production or mock/receive-only sinks.
   - Entire settings screens (`MessagingSettingsScreen`, `NotificationsSettingsScreen`, `PrivacySettings`, `DeveloperSettings`) are local `remember` + `Toast` stubs (`exportDebugLogs()` writes no files).
   - **Test & Verification Status:** `:app:testProductionDebugUnitTest` ran **762 tests: 752 passed, 5 failed, 5 skipped** (`SoakTest`); **Detekt and Android Lint failed offline**; **0 physical-device tests ran**; numerous unit/regression tests test synthetic loops, local helper copies, or relaxed mocks rather than production classes.

---

## 2. Project & Package Inventory

### 2.1 Modules, Build Variants & Tooling

| Component | Path | Purpose & Key Configuration |
| :--- | :--- | :--- |
| **Root Project** | [`settings.gradle.kts`](file:///Users/durgaprasadml/Developer/Mesh-Link/settings.gradle.kts), [`build.gradle.kts`](file:///Users/durgaprasadml/Developer/Mesh-Link/build.gradle.kts) | `rootProject.name = "MeshLink"`, includes `:app` and `:benchmark`. |
| **Main App Module** | [`app/build.gradle.kts`](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts) | `applicationId = "com.meshlink"`, `compileSdk = 34`, `minSdk = 26`, `targetSdk = 34`, `versionCode = 1`, `versionName = "1.0.0"`, Compose compiler `1.5.14`, JVM 17, `ndk.abiFilters = ["arm64-v8a", "armeabi-v7a", "x86_64"]`, `resourceConfigurations += "en"`. |
| **Product Flavors** | [`app/build.gradle.kts#L70-L91`](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts#L70-L91) | Dimension `environment`: `internal` (`.internal`, `DEBUG_TOOLS_ENABLED=true`), `beta` (`.beta`), `production` (`DEBUG_TOOLS_ENABLED=false`). Note: `app/src/production` and `app/src/staging` do **not** exist; `app/src/internal/res/xml/` duplicates `app/src/main/res/xml/`. |
| **Build Types** | [`app/build.gradle.kts#L93-L128`](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts#L93-L128) | `debug` (`LOGGING_ENABLED=true`), `benchmark` (`initWith(release)`, `LOGGING_ENABLED=false`), `release` (`isMinifyEnabled=true`, `isShrinkResources=true`, `LOGGING_ENABLED=false`, env/property keystore `signingConfigs.release`). |
| **Benchmark Module** | [`benchmark/build.gradle.kts`](file:///Users/durgaprasadml/Developer/Mesh-Link/benchmark/build.gradle.kts) | `com.android.test` targeting `:app` (`AppMacrobenchmark.kt`, `BaselineProfileGenerator.kt`). |
| **Version Catalog** | [`gradle/libs.versions.toml`](file:///Users/durgaprasadml/Developer/Mesh-Link/gradle/libs.versions.toml) | AGP `8.4.1`, Kotlin `1.9.24`, KSP `1.9.24-1.0.20`, Hilt `2.51.1`, Room `2.6.1`, SQLCipher `4.9.0`, Security Crypto `1.1.0-alpha06`, CameraX `1.4.0`, WorkManager `2.9.0`, DataStore `1.1.7`, Coil `2.6.0`, Firebase BOM `33.1.2`, Detekt `1.23.6`, MockK `1.13.10`, Robolectric `4.11.1`, JUnit `4.13.2`, plus `konsist:0.15.1`. |
| **Manifests** | [`AndroidManifest.xml`](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml) | Permissions (BLE, Location incl. `ACCESS_BACKGROUND_LOCATION`, `NEARBY_WIFI_DEVICES`, `RECORD_AUDIO`, `CAMERA`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `FOREGROUND_SERVICE_MEDIA_PLAYBACK`, `POST_NOTIFICATIONS`, `WAKE_LOCK`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `USE_FULL_SCREEN_INTENT`, `DISABLE_KEYGUARD`, `RECEIVE_BOOT_COMPLETED`, `VIBRATE`); `allowBackup="true"`; Activities (`MainActivity`, `EmergencyAlarmActivity`); Services (`MeshRelayService`, `MeshBackgroundService`, `EmergencyAlarmService`); Receivers (`EmergencyAlarmReceiver`, exported `BootCompletedReceiver`); Providers (`FileProvider`, `WorkManagerInitializer` disabled for custom `Configuration.Provider`). |
| **Resources & Assets** | `app/src/main/res/` | **No `assets/` dir**. `res/raw/emergency_alarm.mp3` (1 file); `res/drawable/` (`avatar_01.xml`–`avatar_50.xml` + `ic_launcher_foreground.xml` = 51 files); `res/xml/` (`backup_rules.xml`, `data_extraction_rules.xml`, `file_paths.xml`, `network_security_config.xml`); `app/google-services.json` (project `mesh-link-3af24` reusing identical `mobilesdk_app_id` and `api_key` across `com.meshlink`, `.internal`, `.beta`). |
| **Native Libraries (`.so`)** | Verified in `app-production-debug.apk` | `libandroidx.graphics.path.so`, `libdatastore_shared_counter.so`, `libimage_processing_util_jni.so`, `libsqlcipher.so` across `arm64-v8a`, `armeabi-v7a`, `x86_64` (12 ELF binaries total). |
| **Non-Code Artifacts** | `scripts/`, `docs/`, root `*.md` | `scripts/` (12 `.py` refactoring/token/report scripts), `docs/` (327 files across `audits/`, `architecture/`, `security/`, `design/`, `releases/`, `performance/`, `operations/`, `testing/`, `compliance/`, `QA/`, `archive/`), 14 root `.md`/`.txt` files, `performance_reports/` (14 files). |

### 2.2 Complete Source Package Inventory (`app/src/main/java/com/meshlink`: 417 files across 108 leaf packages)

| Package | Files | Key Classes | Responsibility & Dependencies | Active Status | Duplicates / Separation Issues |
| :--- | :---: | :--- | :--- | :--- | :--- |
| `(root)` | 2 | `MainActivity`, `MeshLinkApp` | App init, WorkManager config, Crashlytics init, FGS startup, Compose host. | **Active** | Calls `MeshBackgroundService`, `AdaptiveMeshPowerManager`; duplicates mesh start across `MainActivity`, `HomeViewModel`, `AppNavigationViewModel`. |
| `alarm` | 4 | `EmergencyAlarmManager`, `EmergencyAlarmService`, `EmergencyAlarmActivity`, `EmergencyAlarmReceiver` | Manual SOS `"Loud Alarm"` siren, max volume, infinite wake lock & vibration, lockscreen Activity. | **Active (Manual Trigger Only)** | Hardcodes UI strings; couples static singleton object to `SosViewModel`. Not invoked by incoming SOS. |
| `analytics.data` | 1 | `MeshAnalytics` | Holds `StateFlow` counters/relay logs for `AnalyticsViewModel`. | **UI-Wired / Unfed** | Zero `record*()` calls in `main`; `AnalyticsScreen` is unreachable. Duplicate class name with `analytics.engine.MeshAnalytics`. |
| `analytics.engine` | 6 | `MeshAnalyticsManager`, `PerformanceAdvisor`, `RoutingAnalytics`, `TransportAnalytics`, `PeerIntelligenceManager`, `TopologyManager` | Theoretical network health/topology scoring. | **Dead** | Hardcoded fake scores (`getBleHealth()` `0.92f`, diameter `5`, `maxHops = 4`); empty no-op recorders. |
| `ble.api` | 2 | `BleTransport`, `PacketDispatcher` | Transport and packet dispatch abstractions. | **Active** | Clean API boundary, though `MeshRepository` leaks implementation details upward. |
| `ble.data` | 16 | `BleRepositoryImpl`, `BleGattManager`, `MeshMessagingManager`, `RoutingCoordinator`, `CorePacketDispatcher`, `IncomingPacketDispatcher`, `BleScannerManager`, `BleAdvertiserManager`, `BleConnectionManager`, `DiscoveryManager`, `BleTransportImpl`, `BleRestartCoordinator`, `BleAdvertisingTracker`, `SosAnnouncement`, `BleConstants`, `PacketTransportState` | Core BLE transport, GATT client/server lifecycle, advertising/scanning, handshake orchestration, repository facade, SOS BLE announcements. | **Active** | Heavy god-class legacy (`BleRepositoryImpl` mixes repo, SOS media, Wi-Fi orchestration, and still injects deprecated `BleMeshDataSource` alongside extracted managers). `IncomingPacketDispatcher` imports `emergency` sinks & `ui`/`database` logic. |
| `ble.data.gatt` | 15 | `GattConnectionManager*`, `GattNotificationManager*`, `GattWriteQueue*`, `ApplicationMessageQueue`, `MtuNegotiationManager`, `PacketFragmenter*`, `PacketReassembler*`, `PendingClientWrite`, `ServiceDiscoveryManager*` | MTU negotiation, fragmentation/reassembly, prioritized client write & server notification queues. | **Active** | `BleGattManager` leaks/double-returns `BufferPool` buffers on missing characteristic/permissions; `GattWriteQueueImpl` mixes `BufferPool` management. |
| `ble.data.handlers` | 8 | `BroadcastHandler`, `KeyExchangeHandler`, `AckManager`, `BeaconHandler`, `LocationMessageHandler`, `MediaMessageHandler`, `TextMessageHandler`, `VoiceMessageHandler` | Per-type packet encode/decode and DAO persistence. | **Active** | Handlers directly query/mutate `ChatDao`/`UserDao`, invoke `NotificationHelper` (UI notifications), hardcode display strings, and `BeaconHandler` reads dead `RoutingTable`. |
| `ble.data.source` | 2 | `BleMeshDataSource`, `BleMeshDataSourceImpl` | Legacy/thin wrapper around `BleAdvertiserManager` & `BleScannerManager`. | **Partially Used / Redundant** | Still injected into `BleRepositoryImpl` alongside `DiscoveryManager`; `isBleEnabled()` hardcodes `true`. |
| `ble.discovery` | 12 | `DiscoveryEngine`, `SmartConnectionPolicy`, `PeerLifecycleManager`, `DiscoveryCache`, `BatteryAwareScanner`, `DiscoveryScheduler`, `DistanceEstimator`, `DuplicateFilter`, `KalmanFilter`, `PeerScoreCalculator`, `RssiFilter`, `DiscoveryAnalytics` | RSSI Kalman smoothing, duplicate filtering, peer expiry, smart connection prioritization. | **Active / Mixed** | `DiscoveryEngine` does not cancel `engineScope` on stop; `BatteryAwareScanner.PowerState` duplicates `common.power.PowerState` & `routing.engine.BatteryAwareNetworking.PowerState`. |
| `common.config` | 1 | `BleConfig` | `DEFAULT_MTU = 23`, `MAX_MTU_REQUEST = 512`, retry limit. | **Active** | **Duplicate class name** with `config.BleConfig` (`DEFAULT_MTU = 512`). |
| `common.constants` | 1 | `MeshConstants` | `NETWORK_ID_LENGTH = 8`. | **Dead** | Superseded by `MeshIdNormalizer`. |
| `common.diagnostics` | 1 | `MemoryDiagnostics` | Heap & `BufferPool` snapshots. | **Dead** | 0 callers in `main`/tests. |
| `common.health` | 1 | `ProductionHardeningValidator` | Aggregated system readiness report. | **Dead / Fake** | Always sets `wifiReady = ... \|\| true`, `bleReady = ... \|\| true`, `mediaTransferCacheReady = true`. |
| `common.logger` | 11 | `MeshLogger`, `PrivacyLogInterceptor`, `MeshCrashReporter`, `TelemetryStore`, `LogEvent`, `LogLevel`, `LogCategory`, `TraceManager`, `SanitizationInterceptor`, `CrashReporter`, `EventTimeline` | Structured logging, Crashlytics integration, redaction. | **Mixed (5 Active, 6 Dead/Unused)** | `MeshLogger` logs `i`/`w`/`e`/`logEvent` in release; `SanitizationInterceptor`, `CrashReporter`, `EventTimeline` dead; `TraceManager` never started (`null`); `TelemetryStore.exportToDisk` stubbed. |
| `common.maintenance` | 1 | `MaintenanceScheduler` | Periodic 60s task loop for `SessionManager` & `RekeyManager`. | **Active** | Unsynchronized `startIfNeeded()`; `stop()` never called; no task deduplication. |
| `common.metrics` | 2 | `MetricsManager`, `PerformanceTracker` | Execution timers & counters. | **Dead** | Unbounded `timers` list with unsynchronized mutation. |
| `common.oem` | 1 | `OemCompatibilityManager` | Vendor detection. | **Unused Stub** | `applyVendorOptimizations()` only logs; flags never read. |
| `common.performance` | 1 | `PerformanceMonitor` | Memory/pool trimming wrapper. | **Dead** | Only referenced by dead `ProductionHardeningValidator`. |
| `common.pool` | 1 | `BufferPool` | Byte-array pooling for BLE/transfer/voice. | **Active** | `pools` map unbounded on distinct buffer sizes; `trimMemory()` never called in prod. |
| `common.power` | 5 | `AdaptiveMeshPowerManager`, `PowerStateManager`, `BatteryOptimizationManager`, `PowerMetricsManager`, `MeshPowerManager` | Power state monitoring & policy hooks. | **Stubbed / Mostly Dead** | `AdaptiveMeshPowerManager.applyPowerPolicy` is a no-op/log stub; `BatteryOptimizationManager` unused param in `MeshLifecycleManager`; `PowerMetricsManager`/`MeshPowerManager` dead. |
| `common.recovery` | 3 | `RetryCoordinator`, `StateRestorationManager`, `CrashRecoveryManager` | Event-driven/periodic message retry, DataStore draft recovery, uncaught crash restart. | **Mixed (`RetryCoordinator` Active, others Dead/Stub)** | `RetryCoordinator` injects unused `Router` & `RelayDao`; `CrashRecoveryManager` dead with uncancelled `CoroutineScope`; `StateRestorationManager.saveState()` never called. |
| `common.util` | 3 | `MeshPacketParser`, `TimeProvider`, `Validators` | JSON packet codec; unused time/validator helpers. | **1 Active, 2 Dead** | `MeshPacketParser` hardcodes TTL `10` (contradicting `MeshConfig.defaultTtl = 3`); `TimeProvider` & `Validators` dead. |
| `config` | 9 | `WifiConfig`, `RuntimeConfigManager`, `MeshConfig`, `BleConfig`, `MediaConfig`, `SecurityConfig`, `StorageConfig`, `FeatureFlagManager`, `DeveloperSettingsManager` | Static config objects and runtime flow. | **3 Partially Active, 6 Dead** | `FeatureFlagManager` & `DeveloperSettingsManager` inject unqualified `Context` (Hilt compile risk if ever injected); `StorageConfig` stale (`DATABASE_VERSION = 2` vs `13`). |
| `core.data` (+ `source`) | 6 | `UserRepositoryImpl`, `SettingsRepositoryImpl`, `UserLocalDataSource*`, `SettingsLocalDataSource*` | Profile/peer persistence, settings DataStore. | **Active** | `UserRepositoryImpl.isGenericOrInvalidName` called directly by UI composables; `isPeerCryptographicallyVerified` checks key presence rather than trust verification. |
| `core.domain` | 1 | `AppResult` | Generic result sealed class. | **Check/Minimal** | Duplicated alongside `domain.model.MeshResult`. |
| `core.permissions` | 3 | `BluetoothPermissionChecker`, `BluetoothPermissionCheckerImpl`, `PermissionsModule` | Runtime BLE/network permission checks. | **Active** | Overlaps with UI composable helpers in `ui/components/PermissionHandler.kt`. |
| `data.location` | 1 | `LocationProvider` | GPS/Network `LocationManager` fixes + battery % reading. | **Active** | Uses platform `LocationManager` (not `FusedLocationProviderClient`); drops `bestIntermediate` fix on 8s timeout. |
| `data.mapper` | 2 | `ChatMapper`, `MessageMapper` | Room entity <-> domain model mapping. | **Active** | Clean mappers. |
| `database.data.local` (+ `source`) | 15 | `MeshDatabase`, `MeshDatabaseMigrations`, `ChatDao`, `MessageEntity`, `ChatEntity`, `UserDao`, `UserEntity`, `RelayDao`, `RelayPacketEntity`, `TrustDao`, `TrustEntity`, `AuditLogDao`, `AuditLogEntity`, `ChatLocalDataSource*` | SQLCipher Room DB (`version=13`), DAOs, entities, migrations. | **Active** | `exportSchema = false`; no `@ForeignKey`s; v1–v7 migrations empty no-ops; `UserDao.getLocalUser` `LIMIT 1` lacks filter; `ChatDao` imports `SosAnnouncement` & hardcodes SOS UI copy. |
| `di` | 10 | `BluetoothModule`, `CoroutineModule`, `DataModule`, `DatabaseModule`, `LoggingModule`, `RoutingModule`, `SecurityModule`, `SystemModule`, `UserRepositoryEntryPoint`, `WifiModule` | Hilt dependency graph bindings & providers. | **Active (`LoggingModule` Dead Binding)** | `LoggingModule` binds `CrashReporter` which is never injected; `DatabaseModule` leaks `passphraseKey` without `.close()`. |
| `domain.model` | 14 | `MeshPacket`, `Message`, `Chat`, `User`, `BleDevice`, `DispatchResult`, `MeshError`, `MeshResult`, `MeshStateModels`, `MeshStatus`, `PeerConnectionState`, `PeerInfo`, `PeerSecureSession`, `RouteModels` | Core domain entities, packet/packet-type enums, status models. | **Active** | `DeliveryStatus.FAILED` vs `PERMANENT_FAILURE` redundancy; `AppResult` vs `MeshResult`. |
| `domain.repository` | 5 | `MeshRepository`, `ChatRepository`, `UserRepository`, `SettingsRepository`, `SecurityRepository` | Repository contracts. | **Active** | `MeshRepository` contains BLE-specific scanning/connection methods and `LocationProvider.DeviceLocation` data dependency. |
| `domain.transport` | 2 | `Transport`, `TransportHealth` | Multi-transport interface & health metrics. | **Active** | Implemented by `BleTransportImpl` and `WifiTransportImpl`. |
| `domain.usecase.messaging` | 2 | `SendMessageUseCase`, `GetChatMessagesUseCase`, `GetBroadcastMessagesUseCase`, `GetAllChatsUseCase`, `DeleteMessagesUseCase`, `DeleteChatUseCase`, `MarkChatAsReadUseCase`, `GetMessageUseCase` | Thin messaging use cases. | **Active (Partial)** | Only covers text/list/delete; Image, Voice, Location, Broadcast, SOS, Nearby, Profile, Settings all bypass use cases. |
| `emergency` (+ subpkgs) | 8 | `EmergencyManager`, `DisasterRecoveryEngine`, `EmergencyBeacon`, `MedicalManager`, `EmergencyFormSync`, `IncidentManager`, `ResourceManager`, `TeamTracker` | Incident/medical/rescue workflows. | **4 Dead/Mock, 4 Receive-Only Sinks** | `EmergencyBeacon` & `MedicalManager` have explicit mock comments; 4 others only receive packets in `IncomingPacketDispatcher` with zero UI/senders. |
| `media.api` | 1 | `MediaTransfer` | Legacy media transfer interface. | **Dead** | 0 implementations, 0 callers. |
| `media.data` | 4 | `ImageCompressor`, `VoiceRecorder`, `VoicePlayer`, `WaveformGenerator` | JPEG compression/thumbnails, AMR-WB/AAC recording, `MediaPlayer` playback, unused waveform helper. | **3 Active, 1 Dead/Fake (`WaveformGenerator`)** | `VoiceRecorder` writes to `filesDir/mesh_media/` missed by `CacheManager`; `VoicePlayer` skips AudioFocus; `ImageCompressor` skips EXIF rotation; `WaveformGenerator` reads encoded bytes + sine fallback. |
| `messaging.api` | 1 | `MessageProcessor` | Packet processor interface. | **Check/Minimal** | Thin abstraction around packet handling. |
| `messaging.data` | 3 | `DeliveryTracker`, `MessageStateMachine`, `MessagingRepositoryImpl` | ACK timeouts, status transitions, chat repository implementation. | **Active** | `DeliveryTracker` triggers 0ms immediate retry after 8s; `MessageStateMachine.isTerminalState` omits `FAILED`; `MessagingRepositoryImpl.getAllChats()` runs N+1 sequential DAO calls. |
| `messaging.presentation` | 5 | `ChatDetailScreen`, `ChatDetailViewModel`, `ChatsListScreen`, `ChatsListViewModel`, `MediaViewerScreen` | Chat thread UI, conversation list, fullscreen zoom viewer. | **Active (`ChatsListScreen` Unreachable)** | `ChatsListViewModel` `@Inject` drops `SavedStateHandle`; `ChatDetailScreen` delete-chat race; `MediaViewerScreen` zoom/pager conflict. |
| `metrics` | 13 | `Metrics`, `MetricCategory`, `MetricsConfig`, `MetricsRegistry`, `MetricsCollector`, `DiagnosticsSnapshot`, `DiagnosticsExporter`, `MeshMetrics`, `RuntimePerformanceMonitor`, `CoroutineDiagnostics`, `ProductionDiagnosticsReport`, `NetworkHealthMonitor`, `BatteryDiagnostics` | Internal telemetry registry & diagnostic reports. | **Dead in Production** | 0 callers in `main` runtime paths (`MeshMetrics.initialize()` never called; `ProductionDiagnosticsReport` hardcodes `"HEALTHY"` cache status; `BatteryDiagnostics` assumes 100% initial battery). |
| `profile` | 2 | `ProfilePhotoManager`, `ProfileSyncManager` | EXIF-aware WebP avatar processing, SHA-256 verification, P2P photo sync. | **Active (With Bug)** | `ProfileSyncManager` `image/webp` transfer listener collides with `MeshMessagingManager` -> `MediaMessageHandler`, polluting 1:1 chats with `"📷 Image"` and racing on file deletion. |
| `recovery.engine` | 7 | `BackupManager`, `IntegrityManager`, `DatabaseContinuityManager`, `RecoveryManager`, `TransferRecoveryManager`, `RecoveryMetricsManager`, `BusinessContinuityManager` | Simulated DB backup/continuity/recovery suite. | **100% Dead** | 0 refs outside `com.meshlink.recovery` across main and all test trees. |
| `routing.api` | 2 | `Router`, `PacketStatusEvent` | Router interface & status event bus. | **Active** | Clean interface. |
| `routing.data` (+ `source`) | 2 | `MeshRouter`, `RoutingDataSource` | Store-and-forward engine, relay queue, deduplication, TTL enforcement, loop loop. | **Active** | `startQueueProcessorLoop` spins at 100 Hz; `routePayload()` lies (`Queued`) with 0 peers; `congestionMonitor` decrements before send result; floods unicast traffic when `nextHop == null`. |
| `routing.engine` | 21 | `RoutingEngine`, `IntelligentTransportManager`, `TransportPolicy`, `TransportPacketClassifier`, `RouteCache`, `RouteManager`, `RouteOptimizer`, `RouteScorer`, `RouteHealthMonitor`, `RoutingTable`, `MeshTopologyManager`, `NetworkTopologyEngine`, `CongestionMonitor`, `QoSManager`, `QueueOptimizer`, `IntelligentRetryEngine`, `BatteryAwareNetworking`, `TransportQueueManager`, `TransportMetrics`, `TransportHealthMonitor`, `TransportDiagnostics` | Multi-hop table/cache, scoring, transport selection, congestion/QoS, topology. | **Mixed (Split Stores)** | **Critical split**: `BeaconHandler` reads `RoutingTable`, while `MeshRouter`/`RouteManager`/`RouteOptimizer` read/write `RouteCache`! `IntelligentTransportManager` blocks routing loop up to 10s on SOS; `BatteryAwareNetworking` duplicates `PowerState`. |
| `security` (+ `api`, `data`, `source`, `policy`) | 22 | `SecurityHardening`, `CryptoProvider`, `DatabaseSecurityManager`, `KeystoreManager*`, `MeshCryptoManager`, `MeshSecurityMonitor`, `RekeyManager`, `SessionManager`, `TrustManager`, `KeyExchangeReplayCache`, `SecureDatabaseKey`, `SqlCipherKeyFormatter`, `PacketEncryptionPolicy`, `CryptoDataSource*`, `SessionDataSource`, `SecurityConstants`, `TrustModels`, `SecurityEvent`, `SecurityRecoveryException`, `RekeyResult` | Keystore/AES-GCM/ECDH/ECDSA, SQLCipher passphrase derivation, session & trust state, packet policy. | **Active (`SecurityHardening` Dead)** | `TrustManager` auto-verifies at score>60; `SessionManager.getSession` hardcodes `verified=true` & counter `0`; `MeshCryptoManager` uses raw `SHA-256(ECDH)`, fail-open `decryptOrPassthrough`, stale key cache on rotation/import, UTF-8 corrupting `encryptData`; `SecurityHardening` dead & checks package prefix only. |
| `service` (+ `work`) | 12 | `MeshBackgroundService`, `MeshRelayService`, `MeshLifecycleManager`, `MeshSupervisor`, `MeshWatchdog`, `MeshSessionManager`, `BootCompletedReceiver`, `MeshRecoveryWorker`, `RadioState`, `BackgroundTaskScheduler`, `RetryWorker`, `CleanupWorker` | Foreground services, boot/work recovery, periodic retry & cleanup workers. | **Active (With Critical Hazard)** | `MeshRelayService.onDestroy` kills active `MeshBackgroundService` stack; `scheduleRestart()` uses broken `PendingIntent.getService` on API 26+; boot receiver starts FGS on API 34 without user interaction; `RetryWorker` min interval 15m > 10m TTL. |
| `storage.data.local` | 1 | `CacheManager` | Storage stats breakdown & orphan/LRU cleanup. | **Active** | Duplicates `StorageConfig` constants; misses `VoiceRecorder`'s `filesDir/mesh_media/*.amr`. |
| `transfer` (+ `scheduler`) | 22 | `TransferManager`, `TransferCache`, `TransferCacheManager`, `TransferSessionRegistry`, `TransferCleanupManager`, `ChunkManager`, `ChunkDispatcher`, `ChunkRetransmissionScheduler`, `SlidingWindowManager`, `IntegrityVerifier`, `FileMetadataManager`, `ParallelTransferWorkerPool`, `TransferAckManager`, `TransferAnalytics`, `TransferConfiguration`, `TransferModels`, `TransferResourceManager`, `TransferRuntimeState`, `TransferScheduler`, `TerminalTransferRegistry`, `ReceivedMediaNaming`, `TransferSchedulingAbstractions` | Disk-backed BLE chunking + Wi-Fi Direct encrypted file/audio streaming + SHA-256 integrity + byte resume. | **Active** | Audio/SOS over Wi-Fi Direct work with resumption design, but `ProfileSyncManager` collision and premature SOS `SENT` / status update gaps exist; `MEDIA_META` still travels out-of-band over BLE. |
| `transport` | 2 | `HybridTransport`, `HybridTransportMetrics` | Multi-transport coordinator abstraction. | **Minimal / Check** | `IntelligentTransportManager` drives actual routing selection. |
| `trust` | 17 | `MeshIdentityManager`, `MeshIdentity`, `TrustLevel`, + 14 unwired files (`TrustStore`, `TrustEvaluator`, `IdentityQrManager`, `IdentityVerificationManager`, `IdentityConflictDetector`, `IdentityFingerprint`, `IdentityAuditLog`, `IdentityBackupManager`, `Community*`, `TrustCapabilities`, `TrustDiagnostics`) | Local identity management + full QR/community trust subsystem. | **3 Active, 14 Dead in Main** | **14 of 17 files have 0 callers outside `trust/` in `app/src/main/java`**. Out-of-band QR verification (`IdentityQrManager`) is completely disconnected. |
| `ui.*` | 73 | `navigation`, `home`, `nearby`, `sos`, `broadcast`, `profile`, `settings`, `settings/screens`, `landing`, `diagnostics`, `analytics`, `components*`, `designsystem*`, `util` | Jetpack Compose Material 3 UI screens, ViewModels, design tokens, reusable cards. | **Mixed (`analytics`, `diagnostics` Dead; several settings stubbed)** | Heavy UI/domain leakage (`UserRepositoryImpl` static helpers & `File.exists()` in composables); duplicate `SettingsViewModel`; 0 usage of `designsystem/components`; a11y/contrast/search bugs. |
| `util` | 2 | `MeshIdNormalizer`, `NotificationHelper` | 8-char uppercase hex canonicalizer; notification channels & in-app alerts. | **Active** | `NotificationHelper` unused params (`lat/lng/battery`), `VISIBILITY_PUBLIC` SOS lockscreen channel, `showMessageNotification` skips permission check. |
| `video` (+ 6 subpkgs) | 9 | `CameraController`, `VideoManager`, `VideoTransport`, `VideoStreamManager`, `VideoSessionManager`, `VideoCodecManager`, `ScreenShareManager`, `VideoRenderer`, `VideoModels` | Dual-camera SOS snapshot (`CameraController`) + dead live video streaming stack. | **1 Partially Active, 8 Dead/Stub** | `VideoTransport` wired as sink in `IncomingPacketDispatcher` with null callbacks (`onIncomingSignal`/`onIncomingFrame`). |
| `voice` (+ 4 subpkgs) | 9 | `VoiceManager`, `VoiceTransport`, `AudioStreamer`, `VoiceSessionManager`, `AudioEngine`, `AudioFocusManager`, `JitterBuffer`, `VoiceCodecManager`, `VoiceModels` | Dead real-time VoIP/PTT streaming stack (distinct from working voice-note `media/data/VoiceRecorder`). | **1 Half-Wired Sink, 8 Dead/Stub** | `BleRepositoryImpl` + `IncomingPacketDispatcher` wire `VoiceTransport`, but callbacks are null; OPUS/PCM unimplemented. |
| `wifi.*` | 11 | `WifiTransportImpl`, `WifiSocketTransport`, `WifiDirectManager`, `WifiP2pManagerFacade`, `WifiStreamHostResolver`, `WifiP2pBroadcastReceiver`, `WifiP2pPermissionHandler`, `WifiNetworkUtils`, `WifiTransport`, `WifiP2pDeviceModel`, `WifiP2pState` | Wi-Fi Direct peer discovery, group formation, TCP port 8988 encrypted sockets & stream resume. | **Active** | Single-group trap (`ensureConnected`), synthetic `"WIFI_DIRECT_PEER"` ID, 4s TCP polling loop, plaintext passphrase logging. |

*Note: **0 empty packages** exist in `app/src/main/java/com/meshlink`.*

---

## 3. Architecture Assessment

### 3.1 Architectural Pattern & Boundary Violations

While the repository advertises Clean Architecture + MVVM + Hilt, actual implementation boundaries are heavily eroded:

1. **Direct Business Logic & Framework I/O in UI / ViewModels:**
   - Static domain validation `com.meshlink.core.data.UserRepositoryImpl.isGenericOrInvalidName` is imported and called directly in UI components (`SosScreen.kt:851-852`, `MeshDeviceCard.kt:51,95,98`, `RadarLayoutEngine.kt:11,60,63`) and ViewModels (`NearbyViewModel`, `BroadcastViewModel`, `SosViewModel`, `ChatDetailViewModel`).
   - UI composable permission helpers (`ui/components/PermissionHandler.kt`) are imported back up into `MainActivity.kt` and `SosViewModel.kt:168-169,274-276`, and `MeshBackgroundService.kt:74-76` / `MeshRelayService.kt:75-77`!
   - Synchronous disk I/O (`File(...).exists()`) runs directly inside `@Composable` bodies / `remember` on the UI thread (`SosScreen.kt:615-616,637-638`, `UserAvatarImage.kt:51-52`, `MessageBubble.kt:161,326`, `LocationMessageCard.kt:416`, `SosEmergencyCard.kt:218,221`, `MediaViewerScreen.kt:75,120,186`), alongside `Calendar.getInstance()` inside `LazyColumn` items (`ChatDetailScreen.kt:452-455`) and `ClipboardManager`/`Toast`/`FileProvider`/`Intent` construction inside composables (`ChatDetailScreen.kt:485-503`, `ProfileScreen.kt:95-116`, `LocationMessageCard.kt:364-368`, `MediaViewerScreen.kt:125-137`).
2. **Use-Case Bypass:**
   - `domain/usecase/messaging` contains only 8 thin text/chat/delete use cases (`SendMessageUseCase.kt`, `MessagingUseCases.kt`). All other flows (Location, Image, Voice Note, Broadcast, SOS, Nearby, Profile, Settings) call `MeshRepository`, `LocationProvider`, `CameraController`, `TransferManager`, `VoiceRecorder`, or `VoicePlayer` directly from ViewModels.
3. **UI Logic Inside Repositories, Handlers & DAOs:**
   - Handlers (`TextMessageHandler`, `MediaMessageHandler`, `BroadcastHandler`) directly trigger `NotificationHelper`, and `ChatDao.updateSosMediaAttachment()` (`ChatDao.kt:125-130`) constructs UI emoji strings (`"🚨 SOS EMERGENCY from ..."`, `"🚨 $resolvedChatId"`) and imports `com.meshlink.ble.data.SosAnnouncement`.
4. **Tight Coupling Between Transport, Security, Messaging & Persistence:**
   - `BleRepositoryImpl` still injects both legacy `BleMeshDataSource` (`BleRepositoryImpl.kt:58`) and the refactored managers (`DiscoveryManager`, `ConnectionManager`, `RoutingCoordinator`, `MeshMessagingManager`), plus `WifiDirectManager` (via `TransferManager`), `VoiceTransport`, `ChatDao`, `LocationProvider`, `UserRepository`.
   - `KeyExchangeHandler` and `IncomingPacketDispatcher` import UI-adjacent `ProfileSyncManager` (`Provider<>`) and `emergency/*` sinks directly.
5. **Dual State Stores & Circular Dependency Workarounds:**
   - Split routing state (`RoutingTable` vs `RouteCache`).
   - Split trust state (`TrustManager` in `security/data` backed by `TrustDao` vs unused `TrustStore` in `trust/`).
   - Circular dependencies masked via `dagger.Lazy` / `javax.inject.Provider` across `BleRepositoryImpl`, `DeliveryTracker`, `UserRepositoryImpl`, `KeyExchangeHandler`, `IncomingPacketDispatcher`, `BroadcastHandler` (`wifiDirectManagerProvider`), and `MeshMessagingManager`.
6. **Duplicate ViewModels & Test Constructors in Production Code:**
   - Two `SettingsViewModel` instances coexist at runtime (`MainActivity.kt:60` activity-scoped + `SettingsScreen.kt` backstack-scoped), splitting `_uiEvent` and repeating storage stats scans.
   - `SosViewModel.kt:109-143` embeds a secondary constructor containing a hardcoded inline fake `UserRepository` returning `"Nearby Mesh Device"` inside production source.

### 3.2 Component Dependency Map

```mermaid
flowchart TD
    UI["Compose UI & ViewModels<br/>(Home, Nearby, ChatDetail, Sos, Settings, Profile)"]
    UC["Messaging UseCases<br/>(Text/Chats/Delete only)"]
    REPO["BleRepositoryImpl / MessagingRepositoryImpl<br/>Core UserRepositoryImpl & SettingsRepositoryImpl"]
    MSG["MeshMessagingManager & 8 PacketHandlers<br/>(Direct ChatDao/UserDao + NotificationHelper access)"]
    RT["MeshRouter & IntelligentTransportManager<br/>(100 Hz Loop + 10s SOS Spin + RouteCache vs RoutingTable split)"]
    SEC["MeshCryptoManager + SessionManager + TrustManager<br/>(ECDH/SHA-256 + Auto-Verify Bypass + Unkeyed v2 Bypass)"]
    BLE["BleGattManager / DiscoveryEngine / BleScanner / BleAdvertiser"]
    XFER["TransferManager + WifiDirectManager + WifiSocketTransport<br/>(TCP 8988 + Disk TransferCache)"]
    SVC["MeshBackgroundService vs MeshRelayService<br/>(Dual FGS Hazard + Boot/WorkManager)"]
    DB["MeshDatabase (SQLCipher v13) & EncryptedSharedPreferences / DataStore"]

    UI --> UC
    UI --> REPO
    UI -->|Bypass: Camera, Location, Voice, Transfer| XFER
    UI -->|Static helper leakage| REPO
    UC --> REPO
    REPO --> MSG
    MSG --> RT
    MSG --> DB
    MSG --> SEC
    RT --> BLE
    RT --> XFER
    BLE --> MSG
    XFER --> MSG
    XFER --> BLE
    SVC --> REPO
    REPO --> DB
    SEC --> DB
```

### 3.3 Coroutine, Scope, Threading & Concurrency Weaknesses

| Issue | Exact Location | Details & Concurrency Impact |
| :--- | :--- | :--- |
| **100 Hz Busy-Wait Loop on AppScope** | `MeshRouter.kt:561-565` | `while (isActive) { ... delay(10) }` runs continuously on `applicationScope` even when queue/network is completely idle. |
| **Blocking 10s Spin Inside Single Queue Loop** | `IntelligentTransportManager.kt:228-238` | When `!isWifiAvailable()`, SOS selection runs `while (... < 10_000L) { delay(200L) }` inline, blocking subsequent interactive packets in `MeshRouter`. |
| **Raw Uncancelled `CoroutineScope`** | `CrashRecoveryManager.kt:32` | `CoroutineScope(SupervisorJob() + Dispatchers.IO)` (dead class) lacks cancellation. `AdaptiveMeshPowerManager.start()` (`line 30`) leaks its collector `Job` without storing/cancelling it. |
| **Unsynchronized `startIfNeeded()` Race** | `MaintenanceScheduler.kt:48-51` | Non-synchronized check-then-act on `maintenanceJob?.isActive` can start duplicate loops if multiple managers call `schedule()` concurrently. |
| **Shared Non-Volatile Flags** | `RetryCoordinator.kt:43`, `NotificationHelper.kt:43-44`, `AdaptiveMeshPowerManager.kt:22` | `isRunning`, `isAppInForeground`, `currentChatId`, `isStarted` are mutated/read across threads without `@Volatile` or atomics. |
| **Suspend DB Calls Inside `combine`** | `NearbyViewModel.kt:62-135`, `MessagingRepositoryImpl.kt:36-54` | `NearbyViewModel` fires up to 6+ suspend `userRepository` lookups per device inside `combine` on every BLE RSSI tick; `MessagingRepositoryImpl.getAllChats()` runs N+1 sequential `chatDao` queries per Flow emission. |
| **Unprotected Collection Read-Modify-Writes** | `MeshAnalytics.kt:42-133`, `MetricsManager.kt:11-54`, `TopologyManager.kt:24-25`, `EmergencyFormSync.kt:38` | Standard `MutableList`/`MutableSet`/`MutableMap` mutated without locks. |
| **`ThreadLocal` Across Coroutines** | `TraceManager.kt:8` | Uses `ThreadLocal<String>` for trace IDs, which breaks across dispatcher hops (though `beginTrace` has 0 callers). |

---

## 4. Dead Code, Duplicate Code, Mock & Placeholder Inventory

### 4.1 Entirely Dead / Unreferenced Packages & Classes (in `app/src/main`)

| Package / Class | Scope | Evidence |
| :--- | :--- | :--- |
| **`com.meshlink.recovery.engine.*`** (7 files) | 100% Dead | 0 references outside `com.meshlink.recovery` across `main` and all test suites; `BackupManager` just copies raw DB to `mesh_db_backup.enc`. |
| **`com.meshlink.metrics.*`** (13 files) | Dead in Production | `MeshMetrics.initialize()` never called; `RuntimePerformanceMonitor`, `CoroutineDiagnostics`, `ProductionDiagnosticsReport` only used in tests/`baseline-rules.pro:8`; `NetworkHealthMonitor` & `BatteryDiagnostics` have 0 callers anywhere. |
| **`com.meshlink.analytics.engine.*`** (6 files) | 100% Dead | `PerformanceAdvisor` has 0 callers; `TransportAnalytics`, `MeshAnalyticsManager`, `PeerIntelligenceManager`, `TopologyManager`, `RoutingAnalytics` unreferenced in runtime. |
| **`com.meshlink.analytics.data.MeshAnalytics`** | Unfed in Runtime | `AnalyticsViewModel` observes it, but `AnalyticsScreen` is unwired and **0** `main` callers invoke any `record*()`. |
| **`com.meshlink.trust.*`** (14 of 17 files) | Unwired in Main | Only `MeshIdentityManager`, `MeshIdentity`, `TrustLevel` used outside `trust/`; all QR (`IdentityQrManager`), conflict (`IdentityConflictDetector`), `TrustStore`, `TrustEvaluator`, `IdentityVerificationManager`, `Community*` files have 0 external prod callers. |
| **`com.meshlink.video.*`** (8 of 9 files) | 8 Dead, 1 Half-Wired Sink | Only `CameraController.captureDualSosImages` + `hasCameraPermission` are used; `VideoManager`, `VideoStreamManager`, `VideoSessionManager`, `VideoCodecManager`, `ScreenShareManager`, `VideoRenderer`, `VideoModels` unused (`VideoTransport` has null callbacks). |
| **`com.meshlink.voice.*`** (9 files) | 8 Dead, 1 Half-Wired Sink | Separate from working `media.data.VoiceRecorder`/`VoicePlayer`. `VoiceManager`, `AudioStreamer`, `VoiceSessionManager`, `AudioEngine`, `AudioFocusManager`, `JitterBuffer`, `VoiceCodecManager`, `VoiceModels` unused (`VoiceTransport` incoming callbacks always null). |
| **`com.meshlink.emergency.*`** (8 files) | 4 Dead/Mock, 4 Receive-Only Sinks | `EmergencyManager`, `DisasterRecoveryEngine`, `EmergencyBeacon` (explicit mock), `MedicalManager` (explicit mock) are dead; `EmergencyFormSync`, `IncidentManager`, `ResourceManager`, `TeamTracker` only receive packets in `IncomingPacketDispatcher` with no UI or senders. |
| **`com.meshlink.config.*`** (6 of 9 files) | Dead / Broken DI | `MediaConfig`, `SecurityConfig`, `StorageConfig`, `FeatureFlagManager`, `DeveloperSettingsManager` dead (`BleConfig.SCAN_INTERVAL_MS` only used in `RuntimeConfigManager`, `MeshConfig` unused param in 2 constructors). `FeatureFlagManager` & `DeveloperSettingsManager` omit `@ApplicationContext`. |
| **Other Dead Utility/Media/Common Files** | Unused Classes | `media/api/MediaTransfer`, `media/data/WaveformGenerator`, `common/constants/MeshConstants`, `common/diagnostics/MemoryDiagnostics`, `common/health/ProductionHardeningValidator`, `common/logger/SanitizationInterceptor`, `common/logger/CrashReporter` (bound in `LoggingModule` but never injected), `common/logger/EventTimeline`, `common/metrics/MetricsManager`, `common/metrics/PerformanceTracker`, `common/performance/PerformanceMonitor`, `common/power/PowerMetricsManager`, `common/power/MeshPowerManager`, `common/recovery/CrashRecoveryManager`, `common/util/TimeProvider`, `common/util/Validators`, `common/power/BatteryOptimizationManager` (unused param in `MeshLifecycleManager`), `common/oem/OemCompatibilityManager` (log-only no-op). |
| **Dead UI Screens, Routes & Components** | Unreachable / Unused | `AnalyticsScreen` / `AnalyticsViewModel`, `MeshDiagnosticsScreen` / `MeshDiagnosticsViewModel`, `Screen.ChatsList` route (`"chats"`), `Screen.Landing`/`Permission`/`ProfileSetup` NavHost routes, `ZoomableImage` (`MediaViewerScreen.kt:298`), all 5 `ui/designsystem/components/*` composables (`0` callers outside `designsystem`). |
| **Dead Script/Temp Artifacts** | Repo Clutter | `scripts/extract_messaging_manager.py`, `scripts/extract_routing_coordinator.py` (no-op stubs), `scripts/generate_reports.py` (writes false claims to `docs/`), `app/test-debug.txt`. |

### 4.2 Duplicate Implementations & Conflicting Constants

1. **Duplicate `BleConfig`**: `com.meshlink.common.config.BleConfig` (`DEFAULT_MTU = 23`, active) vs `com.meshlink.config.BleConfig` (`DEFAULT_MTU = 512`, dead except `SCAN_INTERVAL_MS`).
2. **Duplicate `MeshAnalytics`**: `analytics.data.MeshAnalytics` vs `analytics.engine.MeshAnalytics`.
3. **Triple `PowerState`**: `common.power.PowerStateManager.PowerState`, `ble.discovery.BatteryAwareScanner.PowerState`, `routing.engine.BatteryAwareNetworking.PowerState`.
4. **Duplicate `TransferState`**: `recovery.engine.TransferRecoveryManager.TransferState` (`data class`) vs `transfer.TransferModels.TransferState` (`enum class`).
5. **Duplicate `CrashReporter`**: `common.logger.MeshCrashReporter` (active) vs `common.logger.CrashReporter` + `LoggingModule` (dead).
6. **Duplicate Log Sanitizers**: `PrivacyLogInterceptor` (weak, active) vs `SanitizationInterceptor` (stronger keyword rules, dead).
7. **Duplicate Result Types**: `core.domain.AppResult` vs `domain.model.MeshResult`.
8. **Duplicate Permission Helpers**: `core.permissions.BluetoothPermissionCheckerImpl` vs top-level functions in `ui/components/PermissionHandler.kt`.
9. **Split Routing State**: `RoutingTable` (read by `BeaconHandler`, `MeshDiagnosticsViewModel`, `MeshTopologyManager`, `MeshSupervisor`) vs `RouteCache` (updated/read by `MeshRouter`, `RouteManager`, `RouteOptimizer`, `RouteHealthMonitor`).
10. **Duplicate Trust Subsystems**: `security.data.TrustManager` (Room `TrustDao`) vs `trust.TrustStore` (in-memory).
11. **Duplicate XML Configs**: `app/src/main/res/xml/*.xml` duplicated identically in `app/src/internal/res/xml/*.xml`.
12. **Stale TTL/Storage Constants**: `MeshPacketParser` hardcodes TTL `10` vs `MeshConfig.defaultTtl = 3`; `StorageConfig.DATABASE_VERSION = 2` vs `MeshDatabase.version = 13`.

### 4.3 Mocks, Fake Success Responses, Stubs, Hardcoded Values & `UnsupportedOperationException`

- **Explicit Mocks:** `EmergencyBeacon.kt:66-67` (`// architecture mock`, drops SOS beacon), `MedicalManager.kt:44` (`// Simple mock trust check`), `MeshAnalyticsManager.kt:37` (`// Mock implementation`), `TopologyManager.kt:38` (`// Mock computation`, hardcoded diameter `5`, `maxHops = 4`).
- **Fake Success / Health Responses:**
  - `ProductionHardeningValidator.kt:45-46,61`: `wifiReady = ... || true`, `bleReady = ... || true`, `mediaTransferCacheReady = true`.
  - `TransportAnalytics.kt:25-33`: `getBleHealth()` returns hardcoded `0.92f` / `1500L` / `120L`.
  - `ProductionDiagnosticsReport.kt:79-82`: hardcodes `"status" to "HEALTHY"`.
  - `BleMeshDataSourceImpl.kt:19`: `isBleEnabled()` hardcodes `true`.
  - `BleRepositoryImpl.kt:345`: deprecated `dispatchTextMessage()` always returns `true`.
  - `BleRepositoryImpl.kt:671,764`: `sendSosMedia()` marks `DeliveryStatus.SENT` and returns `MeshResult.Success` before async transfer completes.
  - `MeshRouter.kt:470-495`: `routePayload()` always returns `DispatchResult.Queued` even with 0 connected peers.
  - `SettingsViewModel.kt:95,100,482-486`: hardcodes `trustedDevicesCount = 4`, `packetCount = 142850L`, and `exportDebugLogs()` emits fake success `"Debug logs exported to Storage/MeshLink/Logs/"` without writing any file.
- **UI/Callback Stubs:** `MessagingSettingsScreen` & `NotificationsSettingsScreen` (100% local `remember` + Toast), `AboutSettingsScreen` (license/privacy/terms/GitHub/report = Toasts), `PrivacySettingsScreen` (keyring/session = Toasts), `DeveloperSettingsScreen` (inspector rows = Toasts), `SettingsScreen` (`AssistChip(onClick = {})`, `"Relay ON"`, `"Version 1.4.0"`), `HomeScreen` search bar overlay (`// Search results could go here...`), `AudioFocusManager` empty listener, `VoiceManager` / `VideoManager` empty PTT/pause stubs + `"LOCAL"` IDs, `TelemetryStore.exportToDisk()` stub JSON `{"events": N}`, `AdaptiveMeshPowerManager.applyPowerPolicy()` no-op/log stub, `OemCompatibilityManager.applyVendorOptimizations()` log-only stub.
- **Unsupported / Legacy Throws:** `MeshMessagingManager.kt:623` (`throw UnsupportedOperationException("Use sendMessage with Message domain model")`), `LandingViewModel.kt:31` (broken `"isWelcome"` arg always `false`).

---

## 5. Feature Completeness Matrix

> Status definitions: `WORKING` (verified), `PARTIALLY WORKING`, `BROKEN`, `PLACEHOLDER`, `UNIMPLEMENTED`, `NOT VERIFIED` (cannot claim working without physical hardware/runtime verification). Because **0 physical devices** were connected, end-to-end RF/hardware workflows cannot be marked `WORKING`.

| Feature Area | Sub-Feature | Assigned Status | Evidence & Limiting Factors |
| :--- | :--- | :--- | :--- |
| **BLE Discovery (3.1)** | Scan/Advertise & Username Resolution | **PARTIALLY WORKING (Hardware NOT VERIFIED)** | GATT/adv UUID payload + `DiscoveryEngine` deduplication/Kalman RSSI implemented, `NearbyViewModel` filters `"Mesh Peer"`, **but** display-name resolution relies on GATT `KEY_EXCHANGE` + DB queries inside `combine` and requires physical BLE verification; passive BLE toggles in Settings are non-reactive. |
| **Peer Connection (3.2)** | Multi-Peer GATT Client/Server & Auth | **PARTIALLY WORKING (Security BROKEN; Hardware NOT VERIFIED)** | Priority write/notify queues exist, **but** `BleGattManager` leaks/double-returns `BufferPool` buffers on missing char/perms, `KeyExchangeHandler` blindly sets `verified = true`, and multi-device hardware behavior is untested. |
| **Messaging (3.3)** | 1:1 Text Send, Receive, Retry, Expiry | **PARTIALLY WORKING** | `SendMessageUseCase` -> `TextMessageHandler` -> `MeshRouter` -> `MessageStateMachine` & 10m TTL expiry wired and unit-tested, **but** `DeliveryTracker` triggers 0ms immediate retry loops on 8s ACK timeout, `v2|` replay check is bypassable, `FAILED` missing from `isTerminalState`, `getAllChats` N+1 slow, and 2 handler tests fail (`BroadcastHandlerTest`). |
| **Messaging (3.3)** | Broadcast Messaging | **PARTIALLY WORKING** | TTL=1 enforced, **but** `broadcastMessage` omits `"timestamp"` from payload (bypassing freshness checks), uses weak 32-bit `hashCode()` dedup (`MeshRouter.kt:550`), and `BroadcastViewModel` ignores errors. |
| **Mesh Routing (3.4)** | Multi-Hop Forwarding & Table Sync | **BROKEN / PARTIALLY WORKING** | Store-and-forward (`RelayDao`), TTL, and loop checks exist, **but** `RoutingTable` (read by `BeaconHandler`/`MeshTopologyManager`) and `RouteCache` (written by `MeshRouter`/`RouteManager`) are split stores, `startQueueProcessorLoop()` spins at 100 Hz, `congestionMonitor` decrements before send result, and `nextHop == null` unicast packets can hit broadcast relay checks. |
| **Wi-Fi Direct (3.5)** | Group Formation, Socket & Multi-Peer | **BROKEN (Single-Group Trap; Hardware NOT VERIFIED)** | `WifiSocketTransport` TCP 8988 framing & stream resume pass localhost unit tests, **but** `WifiP2pManagerFacade.ensureConnected()` returns `true` for *any* active peer group, falls back to heuristic peer guessing, polls TCP every 4s, injects synthetic `"WIFI_DIRECT_PEER"`, and logs P2P passphrase. |
| **Media & File Transfer (3.6)** | Images, Voice Notes & Full-Res Resumption | **PARTIALLY WORKING (Hardware NOT VERIFIED)** | Disk-backed `TransferManager` + `WifiSocketTransport` encrypted streaming + SHA-256 + resume exist, `VoiceRecorder`/`VoicePlayer`/`ImageCompressor` are real, **but** `ProfileSyncManager` `image/webp` collides with chat images, small non-audio files (`<=50KB`) still use BLE when Wi-Fi is off, `MEDIA_META` still goes over BLE, `CacheManager` misses `filesDir/mesh_media/*.amr`, and `RetryCoordinator` omits thumbnails. |
| **Media & File Transfer (3.6)** | General File Attachments & Video/VoIP Calls | **UNIMPLEMENTED / PLACEHOLDER** | `MediaMessageHandler.kt:217,223` saves non-image/non-audio files as `"Unsupported File"`. Real-time `com.meshlink.video` and `com.meshlink.voice` VoIP stacks are dead/stubbed (`WaveformGenerator` is fake). |
| **Location Sharing (3.7)** | GPS Capture, Send, Persist & Maps Open | **PARTIALLY WORKING (Hardware NOT VERIFIED)** | Uses `LocationManager` (not `FusedLocationProviderClient`), drops `bestIntermediate` fix on 8s timeout (`LocationProvider.kt:133-143`), logs raw GPS coordinates, retries unencrypted with `"Me"`, and uses Maps/geo intents directly in `ChatDetailScreen`. |
| **SOS Emergency (3.8)** | BLE Announcement, Wi-Fi Direct Evidence, Privacy & Rules | **BROKEN** | Dual camera + location + BLE `SosAnnouncement` + `NotificationHelper` (250ms vibration) exist, **but** `sendSosMedia` targets multi-hop `routedPeers` & historical chats, prematurely sets `SENT`, `RetryCoordinator` fails to retry SOS JSON, `SosAnnouncement` has unkeyed 2B tag, `BroadcastHandler` skips/doesn't bind signature, `EmergencyAlarmActivity` force-opens on manual chip, and `"Call 112"` ignores user setting. |
| **Background Execution (3.9)** | FGS, Boot Recovery & WorkManager | **BROKEN** | `MeshRelayService.onDestroy()` can call `stopMesh()` and kill active `MeshBackgroundService`; `scheduleRestart()` uses broken API 26+ `PendingIntent.getService`; boot FGS fails on Android 14+; `RetryWorker` 15m interval > 10m TTL; power/OEM managers are stubs. |
| **Security & Trust** | E2EE Key Exchange, Verification & Storage | **BROKEN** | Key exchange auto-trusts unverified peers (`verified = true`), auto-score promotes at >60, `v2|` wrapper is optional, `SHA-256(ECDH)` lacks HKDF, `decryptOrPassthrough` fails open, backup excludes omit identity/signing keys/DB, 2 `MeshCryptoManagerTest` + 1 `TrustManagerTest` tests fail. |
| **Settings, Profile & UI** | Settings Controls, Avatars, Search, Navigation & A11y | **BROKEN / PARTIALLY WORKING** | `Appearance` (Material You masks Accent) & `Storage` (`VACUUM` works; orphan button missing) partially work; `Messaging`, `Notifications`, `Privacy`, `About`, `Developer` are mostly/100% Toast stubs; custom avatars broken (`R.drawable.avatar_01` shadow + stale `profilePhotoPath`); search overlay blank; SOS hold & `<48dp` targets fail a11y. |

---

## 6. BLE & Mesh Networking Assessment

### 6.1 Device Discovery (3.1)
- **Scanning & Advertising:** `BleAdvertiserManager` and `BleScannerManager` handle Android BLE scanning/advertising with `DiscoveryEngine` performing RSSI smoothing (`KalmanFilter`), distance estimation (`DistanceEstimator`), peer scoring (`PeerScoreCalculator`), duplicate filtering (`DuplicateFilter`), and peer lifecycle expiry (`PeerLifecycleManager`). Note: `DiscoveryEngine.stop()` (`line 201-208`) cancels `scanJob`, not `engineScope`.
- **Username Resolution & MAC Rotation:** Nearby peers resolve canonical 8-char uppercase hex Mesh IDs (`MeshIdNormalizer`) decoupled from rotating Bluetooth MACs, and `NearbyViewModel` (`lines 84-106`) prioritizes non-generic display names (`displayName` -> `UserRepository` cache/DB -> async lookup), falling back to `"Mesh Peer"` rather than raw device model strings. However, `NearbyViewModel` executes synchronous-looking `suspend` DB lookups per device inside `combine` on every `scannedDevices` update (`lines 83-90, 127-131`), and Settings toggles (`isBleEnabled`, `bleAdvertisingEnabled`, `bleScanningEnabled`) are read via `.first()` only at start/restart (`BleAdvertiserManager.kt:127,288`, `BleScannerManager.kt:76,137,157`) — flipping them off in Settings does **not** stop active scanning/advertising immediately.
- **Unverified Hardware:** Real scan duty-cycling, manufacturer MAC rotation latency, Doze scan throttling, and Android 8–14 chipset stability could not be tested due to 0 physical devices.

### 6.2 Peer Connection & GATT Queue Lifecycle (3.2)
- `BleConnectionManager` tracks `activeClients` (central) and `connectedServers` (peripheral) plus `peerStates`, while `BleGattManager` delegates MTU negotiation (`MtuNegotiationManager`), fragmentation (`PacketFragmenterImpl`), reassembly (`PacketReassemblerImpl`), prioritized server notifications (`GattNotificationManagerImpl`), and client writes (`GattWriteQueueImpl` + `ApplicationMessageQueue`).
- **Confirmed Buffer & Queue Defects in `BleGattManager.kt`:**
  1. **Use-After-Return & Double Enqueue (`BleGattManager.kt:310-320`):** When `gatt.getService(...)?.getCharacteristic(...)` is `null` and `discoverServices()` throws, the `catch` block returns `pending.bytes` to `BufferPool` (`line 316`), yet `line 318` STILL calls `writeQueue.enqueue(pending)` — leaving a pooled/reusable byte array active in the send queue!
  2. **Busy Spin on Missing Permissions (`BleGattManager.kt:323-327`):** If `!permissionChecker.hasRequiredPermissions(context)`, `pending` is immediately re-enqueued and returned without delay/backoff.
  3. **Queue vs Notification Memory:** `GattNotificationManagerImpl` (`lines 33-43`) copies the fragment (`BufferPool.borrowBuffer`) before `BleGattManager.kt:252` returns the caller's `fragment`, avoiding UAF there, and clears queues on 3s timeout (`line 75-78`) or disconnect (`clear`, `line 61-68`). Similarly `BleGattManager.kt:349-362` runs a 3s watchdog for `WRITE_TYPE_NO_RESPONSE`.
  4. **Handshakes Triggered Opportunistically (`MeshMessagingManager.kt:569-604`):** `checkAndTriggerHandshake()` falls back to `canonicalize(address)` if neither `scannedDevices` nor `routeTable` holds the peer's mesh ID, potentially keying the wrong peer ID on MAC rotation.

### 6.3 Mesh Networking & Routing (3.4)
- **Split Routing State (`RoutingTable` vs `RouteCache`) [CRITICAL CONFIRMED BUG]:**
  - `RouteManager.kt:27`, `RouteOptimizer.kt:39`, `RouteHealthMonitor.kt`, and `MeshRouter.kt:67` read and mutate `RouteCache`.
  - Meanwhile, `BeaconHandler.kt:26,55` (`generateBeaconPacket`), `MeshTopologyManager.kt:45`, `MeshSupervisor.kt:28`, and `MeshDiagnosticsViewModel.kt:27` read `RoutingTable` — an entirely separate map that `RouteCache` updates never populate! Thus periodic beacons (`BeaconHandler`) advertise stale/empty routes.
- **100 Hz Spin Loop (`MeshRouter.kt:561-565`):** `startQueueProcessorLoop()` loops indefinitely with `delay(10)` checking queues instead of suspending on a channel/signal, draining CPU/battery when idle.
- **Fake Queued Return (`MeshRouter.kt:470-495`):** `routePayload()` unconditionally returns `DispatchResult.Queued` once `queueOptimizer.enqueue(...)` succeeds, even if zero peers are connected and no BLE/Wi-Fi transport is active, masking delivery stalls as queued.
- **Congestion Counter Underflow (`MeshRouter.kt:161,201`):** `tryDeliverCachedPackets()` decrements `congestionMonitor.decrementRelay()` before checking whether transmission actually succeeded, drifting counters negative on repeated failures, and never decrements `entity.ttl` in `RelayDao` on failed retry attempts.
- **Unicast Fallback Flood Bug (`MeshRouter.kt:392-400`):** When `!isBroadcast` and `nextHop == null`, `MeshRouter` falls through to checking `shouldRelayBroadcast(relayPacket.type)` — flooding/evaluating broadcast rules on unicast packets when routes are missing instead of strictly storing in `RelayDao`.
- **Non-Canonical Self-Loop Check (`MeshRouter.kt:581,593,600,607`):** Compares `packet.senderId == localMeshId` using raw string equality instead of `MeshIdNormalizer.canonicalize(...)`, risking failure if case/prefix (`mesh-` vs 8-char hex) differs.
- **Hardcoded Queue Cap Discrepancy:** `QueueOptimizer.kt:46` caps at `MAX_QUEUE_SIZE = 10000` (docs falsely claim `1000`).

---

## 7. Wi-Fi Direct & Media Transfer Assessment

### 7.1 Wi-Fi Direct Transport (3.5)
- **Single-Group Trap (`WifiP2pManagerFacade.kt:210-330`):** `ensureConnected(targetPeerId, ...)` returns `true` immediately if the device is already connected to *any* Wi-Fi P2P group (`isGroupFormed`), without verifying whether the connected group belongs to `targetPeerId` or a different peer `A` when trying to reach `B`.
- **Fragile Peer Resolution (`WifiP2pManagerFacade.kt:337,431-434`):** When `peerWifiMap` has no mapping for a Mesh ID, `resolveTargetPeer` falls back to any single visible P2P peer or substring/device-name matching — risking misrouting sensitive SOS/media to the wrong nearby Android device!
- **Synthetic Peer ID & Side-Effecting Getter (`WifiTransportImpl.kt:53-71,104-116,177-186`):**
  - Accessing the `connectedPeers` property mutates `_connectedPeersFlow` and `_healthState`.
  - Injects a hardcoded synthetic peer string `"WIFI_DIRECT_PEER"` when the socket is active rather than resolving actual Mesh IDs, and `broadcastPacket` ignores `excludeAddress`/`includeAddress`.
- **Aggressive Polling & Passphrase Logging:**
  - `WifiTransportImpl` polls `isTcpPortReachable(..., 8988, 350)` every 4 seconds unconditionally.
  - `WifiP2pManagerFacade.kt:570` logs `networkName=${group.networkName}, passPhrase=${group.passphrase}` via `MeshLogger`.

### 7.2 Media & File Transfer Engine (3.6)
- **Active Engine Architecture:** Legacy `media/api/MediaTransfer.kt` is dead (0 callers). Production uses `transfer/TransferManager.kt` backed by disk `TransferCache` (for BLE chunking) and `WifiSocketTransport.kt` (TCP port 8988 binary framing for Wi-Fi Direct streaming: `MAGIC_STREAM_HANDSHAKE`, `MAGIC_AUDIO_CHUNK`, `MAGIC_STREAM_RESUME_REQ`), encrypting every chunk/frame via `cryptoManager.encryptBytes()` and validating SHA-256 integrity (`IntegrityVerifier`) + byte-offset resume.
- **Confirmed Gaps Against Requirements:**
  1. **General File Attachments Unimplemented (`MediaMessageHandler.kt:217,223`):** `receiveMediaMessage()` only handles `image/*` and audio (`voice_*` / `audio/*`). Any other received file type is persisted as `MessageType.TEXT` with `text = "Unsupported File"`.
  2. **Profile Photo Collision & File-Deletion Race (`ProfileSyncManager.kt:38-61` vs `MeshMessagingManager.kt:134-143` vs `MediaMessageHandler.kt:211,305,363`):** Both `ProfileSyncManager` and `MeshMessagingManager` attach listeners to `transferManager.addTransferCompletedListener`. `MeshMessagingManager` forwards **every** completed transfer (including profile sync `image/webp` files) to `MediaMessageHandler`, which treats any `mimeType.contains("image")` as a chat image — injecting bogus `"📷 Image"` messages/notifications into 1:1 chats and racing with `ProfileSyncManager`/`ProfilePhotoManager.validateAndSavePeerPhoto()` deleting the temp file (`ProfilePhotoManager.kt:142`).
  3. **OOB Control Dependency & Small-File BLE Fallback:** Even for Wi-Fi Direct transfers, `TransferManager.kt:467-470` sends `MEDIA_META` over BLE. Meanwhile, small non-audio/non-SOS files (`<= 50 KB`, `TransferManager.kt:389-401`) still use BLE chunking when Wi-Fi Direct is down, and voice notes block in `startOutgoingTransfer` calling `ensureConnected(timeoutMs = 45_000L)` (`lines 761-777`).
  4. **Premature/Broken Retry & Status Transitions:** Outgoing Wi-Fi Direct audio completion calls `onOutgoingTransferCompleted` (`TransferManager.kt:653,848`), while `MeshMessagingManager.retryPendingMessages()` (`line 214`) omits `thumbnailBase64` when re-sending failed images, and `ImageCompressor` (`ImageCompressor.kt:25-86`) does not rotate images by EXIF orientation (`BleRepositoryImpl.kt:738,750` also sends uncompressed raw camera files for SOS).
  5. **Storage Accounting Blind Spot:** `VoiceRecorder.kt` saves `.amr` / `.m4a` clips under `filesDir/mesh_media/`, whereas `CacheManager.getStorageBreakdown()` (`CacheManager.kt:173-176`) scans `filesDir/voice` and top-level `filesDir/*.{m4a,aac,wav,opus}`, omitting `mesh_media` and `.amr` — making Voice Notes storage invisible and excluded from category cleanup.

---

## 8. Location Sharing Assessment

- **API Choice & Acquisition:** `LocationProvider.kt` uses Android's framework `LocationManager` (`GPS_PROVIDER` + `NETWORK_PROVIDER`, `lines 153-160`), **not** Google Play Services `FusedLocationProviderClient` (zero Play Services Location dependency in `libs.versions.toml`).
- **Confirmed Precision/Freshness Bug (`LocationProvider.kt:133-165`):** `requestFreshFix` tracks `bestIntermediate` inside `onLocationChanged` (`lines 138-140`) whenever accuracy isn't yet `<= 30m` (or `<= 60m` GPS), **but on the 8-second timeout it never resumes with `bestIntermediate`** — discarding valid slightly coarser fixes (e.g. `45m` network fix indoors) and falling back to stale `getLastKnownLocation` or `null`.
- **Coordinate Integrity & Serialization:** `LocationMessageHandler` (`lines 1-183`) validates finite, non-`(0,0)`, in-range coordinates (`isValidCoordinates`) and serializes `lat`, `lng`, `battery`, `timestamp`, `senderName` in JSON, matching sender coordinates on receipt (physical GPS accuracy untested).
- **Confirmed Security & Retry Bugs:**
  - `LocationMessageHandler.kt:92-95,135-138,165-168` logs exact `lat`/`lng`/`acc` via `MeshLogger` (unredacted by `PrivacyLogInterceptor` in release builds).
  - `MeshMessagingManager.retryPendingMessages()` (`lines 223-248`) hardcodes `senderName = "Me"` (`line 229`) and `encrypted = false` (`line 237`) when retrying failed `MessageType.LOCATION` messages!
- **UI & Duplicate-Click Handling:** `ChatDetailScreen.kt:333` displays `LocationActionState` loading feedback preventing double-sends; tapping a `LocationMessageCard` launches `geo:$lat,$lng` with `https://maps.google.com/?q=$lat,$lng` browser fallback directly from the composable (`lines 483-504`).

---

## 9. SOS Emergency System Deep Audit

### 9.1 Verification Against the 12 Product Requirements

| # | Product Requirement | Status | Code Evidence & Deviations |
| :-: | :--- | :--- | :--- |
| **1** | SOS announcement uses connectionless BLE. | **PARTIAL (Insecure Tag)** | `BleRepositoryImpl.dispatchSos()` (`lines 561-565`) calls `bleDataSource.startSosAdvertising(...)` with `SosAnnouncement` 24-byte ADV payload (`SosAnnouncement.kt:76-135`), **but** only uses an unkeyed 2-byte SHA-256 integrity tag (spoofable by any nearby attacker). |
| **2** | Full SOS details & attachments use Wi-Fi Direct only. | **PARTIAL / VIOLATED** | `BleRepositoryImpl.sendSosMedia()` (`lines 720-757`) sends `sosPacket` + front/rear images over `WifiSocketTransport` / `TransferManager`, **but** `BroadcastHandler.sendSos()` (`lines 102-177`) pushes SOS text JSON via `router.routeMediaPacket(...)` (`IntelligentTransportManager` waits up to 10s for Wi-Fi, else falls through per transport policy), and `MeshMessagingManager.retryPendingMessages()` (`lines 250-303`) can queue `frontFile`/`rearFile` via `TransferManager` without forcing `FORCE_WIFI_DIRECT` or re-sending the `sosPacket` JSON itself! |
| **3** | SOS is direct-range only. | **BROKEN** | `BleRepositoryImpl.sendSosMedia()` (`lines 647-663`) explicitly includes **`routedPeers` (`meshRouter.routeTable.keys`)** AND **`activeChatPeers` (historical chats in DB)**, creating `WAITING_FOR_ROUTE` / `SENT` SOS messages for non-adjacent peers! Also `TransferManager.kt` allows non-`TransferPriority.CRITICAL` or general fallback if misrouted. |
| **4** | SOS must not be multi-hop forwarded. | **BROKEN (Sender Side)** | `BroadcastHandler.kt:120` sets `ttl = 1`, **but** `BleRepositoryImpl.sendSosMedia()` targets `routedPeers` + `activeChatPeers` (`lines 647-663`), and `ChatDetailViewModel` / `RetryCoordinator` can re-attempt queued multi-peer/off-range SOS rows. (Receiver side `MeshRouter` limits `ttl = 1` relay.) |
| **5** | Full package authentication must remain enforced. | **BROKEN** | `BroadcastHandler.receiveSosMessage()` (`lines 321-332`) ONLY verifies ECDSA if `json.has("signingPubKey") && json.has("signature")` — completely skipping verification if an attacker omits those fields! Even when present, it verifies against the attacker-supplied `signingPubKey` inside the packet without binding it to `cryptoManager.getPeerSigningKey(canonicalSenderId)`! |
| **6** | Previously verified peers must not display as unverified. | **PARTIAL / INVERTED** | Verified peers show verified, **but** verification state (`userRepository.isPeerCryptographicallyVerified`, `UserRepositoryImpl.kt:390-421`, `BroadcastHandler.kt:242,339`) only checks key presence (not out-of-band verification) and gets reset if keys rotate without re-verification. |
| **7** | Unknown peers must remain clearly marked as unverified. | **BROKEN** | Unknown peers automatically become "verified" as soon as an unauthenticated BLE `KEY_EXCHANGE` occurs (`KeyExchangeHandler.kt:132,272` passes `isVerified = true`), or after receiving 11 packets (`TrustManager.kt:228`), causing `BroadcastHandler.kt:242,339` and `SosEmergencyCard` to display unknown attackers as verified! |
| **8** | An announcement must not be treated as full SOS delivery. | **PARTIAL / FRAGILE** | Stage A `receiveSosAnnouncement()` inserts a placeholder (`status = PENDING`, `latitude = null`) distinct from Stage B, **but** on the **sender side**, `BleRepositoryImpl.sendSosMedia()` (`line 671`) and `MeshMessagingManager.kt:301` mark `DeliveryStatus.SENT`, and `SosViewModel.kt:418,459` flips UI to `SosStatus.SENT` based solely on `meshRepository.scannedDevices.value.size > 0` (BLE scan presence!), NOT actual Wi-Fi Direct transfer confirmation! |
| **9** | Recipient must display actual received data. | **PARTIAL / BUGGY** | `BroadcastHandler.kt:394` formats `"🚨 SOS EMERGENCY: Lat $lat, Lng $lng — Battery: $battery%"` with raw `"null"` strings if location/battery unavailable (`SendSos respects shareLiveLocation=false` test fails on `BroadcastHandlerTest.kt:353`!). Furthermore, `BroadcastHandler.kt:235` looks up existing SOS by `chatDao.getMessageByUuid(canonicalSenderId)` (buggy lookup of sender ID as message UUID!), and `ChatDao.kt:80,153` uses a fragile 15-minute `latitude IS NULL` heuristic that merges concurrent SOS events from the same sender. |
| **10** | Notification uses short vibration only. | **COMPLIANT (Incoming) / CONFLICT (Manual Chip)** | Incoming SOS via `NotificationHelper.showSosNotification()` (`lines 141,174`) uses `vibrationPattern = longArrayOf(0, 250)` (`250 ms` one-shot). **However**, manual `"Loud Alarm"` chip triggers infinite `[0, 500, 500]` vibration. (`BroadcastHandlerTest.kt:306` currently **fails** expecting lowercase `"peer_sos"` vs uppercase `"PEER_SOS"`.) |
| **11** | App must not force-open. | **COMPLIANT (Incoming) / VIOLATED (Manual Chip)** | Incoming SOS opens `MainActivity` only via `PendingIntent.getActivity` on notification tap. Manual `"Loud Alarm"` chip force-launches lockscreen-bypassing `EmergencyAlarmActivity` via `startActivity` (`EmergencyAlarmManager.kt:298-303`) + `setFullScreenIntent(..., true)` (`EmergencyAlarmService.kt:158`). |
| **12** | No siren or long vibration. | **COMPLIANT (Incoming) / VIOLATED (Manual Chip)** | `R.raw.emergency_alarm` looping siren at forced un-restored max `STREAM_ALARM` volume (`EmergencyAlarmManager.kt:123-131, 255-296`) + `EmergencyAlarmService` still ships in the manifest and triggers via `SosScreen`'s `"Loud Alarm"` chip. |

### 9.2 Additional Incomplete / Disconnected SOS Workflows
- **Dual Camera Capture (`CameraController.kt:149`):** Defaults `lifecycleOwner` to `ProcessLifecycleOwner.get()`, which fails if camera is triggered while app is backgrounded; bounded by 5s timeout (`SosViewModel.kt:355`), though `ImageCompressor` compression is skipped on SOS photos (`BleRepositoryImpl.kt:738,750`).
- **One-Entry Per Sender Memory Map (`BroadcastHandler.kt:310`):** `activeSosAnnouncements` holds only 1 `sosIdHex` per sender in memory and is lost on process death.
- **Ignored Emergency Settings (`EmergencySettingsScreen.kt` -> `SosScreen.kt:187,894`):** Configured `emergencyNumber` and `sosAutoBroadcast` are ignored; `SosScreen` hardcodes `tel:112`.
- **Dead `com.meshlink.emergency` Subsystems:** `EmergencyBeacon`, `EmergencyManager`, `DisasterRecoveryEngine`, `MedicalManager`, and the 4 receive-only sinks (`IncidentManager`, `ResourceManager`, `EmergencyFormSync`, `TeamTracker`) are disconnected from the live SOS pipeline.

---

## 10. Messaging Reliability & Retry Engine Assessment

### 10.1 Send / Receive / Persistence / State Machine Audit
- **End-to-End Text Flow:** `ChatDetailViewModel.sendMessage()` (`line 260`) -> `SendMessageUseCase` (`SendMessageUseCase.kt:43-44`) persists `MessageEntity(status = QUEUED)` in `ChatDao` and calls `MeshRepository.sendMessage()` -> `MeshMessagingManager.dispatchSinglePacket()` -> `MeshRouter.routePayload()` -> `BleGattManager` -> Peer `IncomingPacketDispatcher` -> `TextMessageHandler.receiveMessage()` -> `AckManager.sendDeliveryAck()` -> Sender `MessageStateMachine.transitionToDelivered()`.
- **Confirmed Failure & Retry Bugs:**
  1. **Zero-Delay Retry Storm (`DeliveryTracker.kt:27,59,75`):** When no `ACK` arrives within `DELIVERY_TIMEOUT_MS = 8_000L`, `DeliveryTracker` calls `retryCoordinator.triggerImmediateRetryForPacket(packetId)` (`RetryCoordinator.kt:85`), which schedules immediate retransmission (`delayMs = 0L`) bypassing backoff timers and lacks `if (!isRunning) return` check!
  2. **Wrong Repository Call for Non-Text Pending Retries (`RetryCoordinator.kt:239-240`):** In `RetryCoordinator`'s periodic retry loop, ALL pending message types (`TEXT`, `LOCATION`, `IMAGE`, `VOICE`, `SOS`) invoke `meshRepository.sendMessage(msg.chatId, domainMsg)`. Only `MeshMessagingManager.retryPendingMessages()` distinguishes types (and even there, `SOS` only resends images without resending the `sosPacket` JSON, `LOCATION` resets `senderName = "Me"` & `encrypted = false`, and `IMAGE`/`VOICE` omit `thumbnailBase64`).
  3. **Incomplete Terminal State Definition (`MessageStateMachine.kt:36-46`):** `isTerminalState()` returns `true` for `DELIVERED`, `RELAYED`, `SEEN`, `EXPIRED`, `CANCELLED`, `PERMANENT_FAILURE`, **omitting `DeliveryStatus.FAILED`**, even though `getStatusPriority()` (`line 31`) assigns `FAILED` priority `9` alongside `PERMANENT_FAILURE`.
  4. **Silent Failure Drops (`ChatDetailViewModel.kt:265-271, 288-290, 342-344`):** `sendMessage`, `sendImage`, `sendVoiceNote` fire `viewModelScope.launch` without inspecting `MeshResult` or surfacing errors in `ChatDetailUiState`.
  5. **UI Chat-Deletion Cancellation Race (`ChatDetailScreen.kt:318-319`):** Clicking `"Delete Chat"` triggers `viewModel.deleteChat()` followed immediately on the next line by `onBack()`, popping the navigation backstack and cancelling `viewModelScope` before Room finishes deleting the thread.
  6. **WorkManager Mismatch (`RetryWorker.kt:26-28` vs `RetryCoordinator.kt:37`):** `MESSAGE_TTL_MS = 600_000L` (**10 minutes**), whereas `RetryWorker` uses WorkManager periodic minimum (**15 minutes**) — expired messages remain stuck until next app wakeup or `RetryWorker` batch-expires them. (Immediate event-driven triggers exist on `session_ready` at `MeshMessagingManager.kt:581,600`.)
  7. **Broadcast Replay & Hash Collisions (`BroadcastHandler.kt:417-420`, `MeshRouter.kt:536,550`):** `broadcastMessage()` omits `"timestamp"` from the JSON payload, causing `MeshRouter.isFreshBroadcastPayload()` to skip freshness checks permanently; `broadcastContentSignature()` uses JVM 32-bit `String.hashCode()` for deduplication.
  8. **N+1 Database Performance Bottleneck (`MessagingRepositoryImpl.kt:36-54`):** `getAllChats()` maps every `Flow<List<ChatEntity>>` emission with sequential per-chat DAO queries.

---

## 11. Database & Data Persistence Audit

### 11.1 Room Schema, Migrations & Relational Integrity
- **`exportSchema = false` Contradicts Gradle Configuration `[CONFIRMED]`:** `MeshDatabase.kt:6` declares `@Database(entities = [UserEntity::class, ChatEntity::class, MessageEntity::class, RelayPacketEntity::class, TrustEntity::class, AuditLogEntity::class], version = 13, exportSchema = false)`, directly overriding [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts#L59) which configures `arg("room.schemaLocation", "$projectDir/schemas")`. Because `exportSchema = false`, `app/schemas/` does not exist on disk, preventing automated schema diffing and `MigrationTestHelper` verification across database versions.
- **No-Op Early Migrations & Schema Reconstruction `[CONFIRMED]`:** `MeshDatabaseMigrations.kt:102-136` leaves `MIGRATION_1_2` through `MIGRATION_6_7` as empty no-ops, while `MIGRATION_7_8` (`MeshDatabaseMigrations.kt:138-144`) imperatively repairs/reconstructs schema state via `ensureBaseTables`, `ensureMessageColumnsAndIndices`, and `ensureRelayColumnsAndIndices`.
- **Zero Foreign-Key Enforcement `[CONFIRMED]`:** None of the six Room entities (`UserEntity`, `ChatEntity`, `MessageEntity`, `RelayPacketEntity`, `TrustEntity`, `AuditLogEntity`) define `@ForeignKey` constraints. Deleting users or chats can leave orphaned message, trust, or relay records unless manually cascaded in code.

### 11.2 SQLCipher Key Lifecycle, Device-Lock Failure & Recovery Gaps
- **Passphrase Buffer Not Closed After Opening Room `[CONFIRMED]`:** `DatabaseModule.kt:63-80` acquires `passphraseKey` from `DatabaseSecurityManager.getDatabasePassphrase()`, extracts raw bytes via `passphraseKey.getBytes()` (`DatabaseModule.kt:69`), and passes them to `SupportOpenHelperFactory(passphraseBytes, hook, false)` (`DatabaseModule.kt:73`) without invoking `passphraseKey.close()`.
- **Immediate Crash When Device Is Locked (`KeyguardManager`) `[CONFIRMED]`:** `DatabaseModule.kt:95-99` checks `KeyguardManager.isDeviceLocked` and throws immediately before DB initialization. Any background wakeup (`BootCompletedReceiver`, background `AlarmManager` restart, or foreground service launch before first unlock) fails fatally rather than deferring gracefully.
- **Unrecoverable Encrypted Corruption Path `[CONFIRMED]`:** `DatabaseModule.kt:102-142` deletes a 0-byte file or an unencrypted SQLite DB (`length > 0` openable without passphrase), but rethrows (`throw e`) for corrupted encrypted database files, trapping affected devices in persistent startup crashes unless app data is cleared manually.
- **Fail-Closed Empty Seed vs. Documentation Mismatch `[CONFIRMED]`:** `DatabaseSecurityManager.kt:121-123` fails closed by throwing `SecurityRecoveryException` when the decrypted seed is empty, contradicting recovery claims in [scripts/generate_reports.py](file:///Users/durgaprasadml/Developer/Mesh-Link/scripts/generate_reports.py#L12) and `DATABASE_STABILITY.md`.

### 11.3 DAO Boundary Violations & Query Bugs
- **Ambiguous Local User Query `[CONFIRMED]`:** `UserDao.kt:22-26` executes `SELECT * FROM users LIMIT 1` with no `WHERE` predicate distinguishing the local device profile from synced remote peer records stored in the same `users` table. Once peers are persisted, any arbitrary row returned first can be treated as the local user.
- **Domain & UI Logic Embedded in `ChatDao` `[CONFIRMED]`:** `ChatDao.kt:59-80, 123-154` embeds SOS domain logic (`SosAnnouncement.deriveSosIdHex`), a 15-minute `latitude IS NULL` heuristic, and hardcoded `"🚨 SOS EMERGENCY..."` strings directly inside DAO queries.
- **N+1 Sequential Query Pattern `[CONFIRMED]`:** `MessagingRepositoryImpl.kt:36-54` performs sequential per-item DAO queries when building repository results instead of a joined or batched SQL query.

### 11.4 File Storage, Cache TTL & Cleanup
- **Orphaned Voice Storage Directory in Usage Reporting `[CONFIRMED]`:** `CacheManager.kt:24-25` defines `MEDIA_TTL_MS = 7 days` and `MAX_THUMB_CACHE_SIZE = 50 MB` (duplicating dead `StorageConfig`). `CacheManager.kt:173-176` (`getStorageBreakdown()`) scans `filesDir/voice` and top-level `filesDir/*.{m4a,aac,wav,opus}`, missing `VoiceRecorder`'s `filesDir/mesh_media/*.amr` directory. Unchecked `File.delete()` calls (`CacheManager.kt:51, 72, 88`) also ignore deletion failures silently.

---

## 12. Security, Cryptography, Privacy & Data Exposure Audit

### 12.1 Peer Identity, Trust Auto-Promotion & Verification Bypass
- **Self-Asserted `KEY_EXCHANGE` Auto-Marks Peers Verified `[CONFIRMED]`:** `KeyExchangeHandler.kt:121-143, 264-284` invokes `trustManager.updatePeerIdentity(..., isVerified = true)` and `sessionManager.createSession(..., verified = true)` upon receiving any self-asserted `KEY_EXCHANGE` packet with zero out-of-band fingerprint or QR comparison (`trust/IdentityQrManager` has zero callers outside the `trust/` package). An active MITM or impersonating peer is automatically elevated to verified status.
- **Traffic-Driven Automatic Trust Promotion `[CONFIRMED]`:** `TrustManager.kt:94-99, 166-207, 217-241` evaluates `isPeerVerified()` as `(status == VERIFIED || level.isVerified()) && !level.isBlockedOrRevoked()`. New peers start with neutral trust score `50`, `IncomingPacketDispatcher.kt:190` increments `+1` per valid encrypted packet, and `TrustManager.increaseTrustScore()` (`TrustManager.kt:228-230`) promotes `DISCOVERED -> VERIFIED` automatically once `newScore > 60`. Sending 11 normal packets silently promotes an unknown peer to `VERIFIED`, violating the requirement that unknown peers remain clearly marked unverified.
- **Key Possession Equated to Cryptographic Verification `[CONFIRMED]`:** `UserRepositoryImpl.kt:390-421` (`isPeerCryptographicallyVerified()`) returns `true` if a peer merely has a non-blank `user.publicKey`, `crypto.hasPeerKey(...)`, non-blank `crypto.getPeerSigningKey(...)`, OR `tm.isPeerVerified(...)`. Having exchanged an unauthenticated public key satisfies UI verification checks.

### 12.2 Session State & Replay Protection Flaws
- **Cross-Restart Session Reset & Replay Lockout DoS `[CONFIRMED]`:** `SessionManager.kt:41-66` (`getSession()`) recreates an in-memory `PeerSecureSession` whenever `cryptoManager.hasPeerKey(peerId)` returns `true`, hardcoding `verified = true` (`SessionManager.kt:59`) and resetting replay sequence counters to `0`. Across app restarts, legitimate in-flight or out-of-order packets or replays fail `isReplay(1)`, triggering `-10` trust penalties per hit until the peer drops below `20` and becomes `BLOCKED`.
- **Conditional `"v2|"` AAD & Replay Bypass `[CONFIRMED]`:** `IncomingPacketDispatcher.kt:162-192` enforces `"v2|"` AAD and replay protection strictly inside `if (finalPayload.startsWith("v2|"))` (`IncomingPacketDispatcher.kt:167`). Payloads omitting the `"v2|"` prefix bypass AAD and replay verification yet still increment trust score via `trustManager.increaseTrustScore(packet.senderId, 1)` (`IncomingPacketDispatcher.kt:190`).
- **Missing Freshness Validation on Rekey `[CONFIRMED]`:** `RekeyManager` parses timestamp and nonce fields without enforcing freshness or replay-window checks.

### 12.3 Cryptographic Primitives & Key-Rotation Defects
- **Actual Primitives Contradict `SECURITY_SIGN_OFF.md` `[CONFIRMED]`:** `MeshCryptoManager.kt:397-400` uses `secp256r1` ECDH and `SHA256withECDSA`, deriving session keys via raw `MessageDigest.getInstance("SHA-256").digest(sharedSecret)` without HKDF — contradicting `SECURITY_SIGN_OFF.md`, which documents Noise_XX, Ed25519, and HKDF-SHA256.
- **Silent Ciphertext Passthrough Fallback `[CONFIRMED]`:** `MeshCryptoManager.kt:557-560` (`decryptOrPassthrough`) returns the raw `ciphertext` string if `!hasPeerKey` or if decryption returns `null`, exposing callers to silent unauthenticated/unencrypted passthrough if misused.
- **Key Rotation Leaves Stale Derived Keys `[CONFIRMED]`:** `MeshCryptoManager.kt:569-596` (`rotateIdentityKeys`) deletes keystore and preference entries on API 31+ (`Build.VERSION_CODES.S`) without clearing cached `derivedKeys` / `previousDerivedKeys` maps.
- **Unrecovered Signing Keystore & API 31+ Export Failure `[CONFIRMED]`:** `MeshCryptoManager.kt:88-99` configures `peerSigningKeyStore` without MasterKey corruption recovery; `exportIdentity` fails on API 31+ where Android Keystore keys are non-exportable; and `encryptData`/`decryptData` encode/decode binary data as UTF-8 strings.

### 12.4 SOS Authentication & Announcement Spoofing Gaps
- **2-Byte Unkeyed BLE Integrity Tag `[CONFIRMED]`:** `SosAnnouncement.kt:82-89, 145-170` computes `computeIntegrityTag` as an unkeyed 2-byte SHA-256 truncation over the first 22 bytes. Any nearby attacker can craft or spoof forged BLE SOS announcements.
- **Conditional Self-Signed SOS Payload Verification `[CONFIRMED]`:** `BroadcastHandler.kt:321-332` validates the SOS ECDSA signature only when `json.has("signingPubKey") && json.has("signature")`, and does not bind the self-included `signingPubKey` to `cryptoManager.getPeerSigningKey(canonicalSenderId)`. Unsigned SOS JSON omits verification, and self-signed JSON with an arbitrary attacker-generated keypair passes verification.

### 12.5 Unused Security Hardening, Backup Leaks & Sensitive Logging
- **Dead & Trivial `SecurityHardening` `[CONFIRMED]`:** `SecurityHardening.kt:15-61, 140-143` has zero call sites in `app/src/main/java`, and `checkAppIntegrity()` only checks `context.packageName.startsWith("com.meshlink")` (no signing-certificate digest or Play Integrity check).
- **Sensitive Keys & Database Unexcluded from Android Backups `[CONFIRMED]`:** [AndroidManifest.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml#L41-L43) sets `android:allowBackup="true"`. Both [backup_rules.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/res/xml/backup_rules.xml#L1-L6) and [data_extraction_rules.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/res/xml/data_extraction_rules.xml#L1-L13) exclude only `mesh_db_config.xml`, `mesh_db_config_enc.xml`, and `mesh_peer_keys.xml`. Private/identity preferences (`mesh_identity_prefs.xml` at `MeshIdentityManager.kt:27`), `mesh_peer_signing_keys.xml` (`SecurityConstants.kt:50`), SQLCipher `mesh_db`, `mesh_preferences`, and `files/` media/SOS photos remain eligible for backup extraction.
- **Unredacted PII, Passphrases, GPS & Payloads in Production Logs `[CONFIRMED]`:**
  - `MeshLogger.kt:16-37, 66-100` declares an unused `LOGGING_ENABLED` flag; `i`/`w`/`e`/`log`/`logEvent` emit logs in release builds and forward unredacted `exception` stacks plus `sessionId`/`peerIdHash` to `Log`, Crashlytics, and `TelemetryStore`.
  - `PrivacyLogInterceptor.kt:5-41` misses 8-character uppercase hex IDs (`mesh_[0-9a-fA-F]{8,}`), Base64 keys, GPS coordinates, and sensitive keywords.
  - Direct call sites log Wi-Fi P2P `networkName` + `passPhrase` (`WifiP2pManagerFacade.kt:570`), GPS `lat/lng/acc` (`LocationMessageHandler.kt:92-95, 135-138, 165-168`), and plaintext message/SOS payloads (`TextMessageHandler.kt:95, 104`, `BroadcastHandler.kt:474, 494`). `MeshCrashReporter.kt:22-23` attaches `customKey` metadata to Crashlytics.
- **Lock-Screen SOS Privacy Exposure `[CONFIRMED]`:** `NotificationHelper.kt:142` configures `VISIBILITY_PUBLIC` on the SOS notification channel, displaying alert details on locked screens.

---

## 13. Background Execution, Process Death & Power Management Audit

### 13.1 Foreground Service Lifecycle Conflict
- **Mutual Service Shutdown Bug `[CONFIRMED]`:** `MeshRelayService.kt:136-142, 279-284` checks `MeshBackgroundService.serviceState.value == RUNNING` inside `onStartCommand()` and calls `stopSelf()`. However, `MeshRelayService.onDestroy()` unconditionally executes `meshRepository.stopMesh()`, shutting down the active mesh owned by `MeshBackgroundService` immediately after startup.

### 13.2 Broken Background Restarts & Unprotected Boot Receiver
- **Invalid Background Service `PendingIntent` Restarts `[CONFIRMED]`:** Both `MeshBackgroundService.kt:258-269` and `MeshRelayService.kt:298-312` schedule `AlarmManager` restart alarms via `PendingIntent.getService(...)`, which fails under Android 8.0+ (API 26+) background execution limits instead of using `PendingIntent.getForegroundService(...)` or `WorkManager`.
- **Exported `BootCompletedReceiver` & API 31+/34+ Start Restrictions `[CONFIRMED]`:** [AndroidManifest.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml#L90-L98) registers `BootCompletedReceiver` with `android:exported="true"` and no signature/system permission guard. On Android 12+/14+ (API 31+/34+), direct foreground service launch from boot is rejected, caught only as `ForegroundServiceStartNotAllowedException` at `BootCompletedReceiver.kt:79` without enqueueing compliant fallback work.

### 13.3 Non-Functional Power & OEM Adaptation Managers
- **`AdaptiveMeshPowerManager` & `OemCompatibilityManager` Are Effective No-Ops `[CONFIRMED]`:** `AdaptiveMeshPowerManager.kt:30-65` treats `BATTERY_SAVER` as a no-op, only logs for `DOZE_MODE` and `RESTRICTED`, and its `stop()` method is never invoked. `OemCompatibilityManager.kt:82-84` logs without applying OEM mitigation actions. `BatteryOptimizationManager` is injected as an unused constructor parameter in `MeshLifecycleManager.kt:20`.

### 13.4 Process Death State Loss
- **Ephemeral In-Memory SOS Announcements `[CONFIRMED]`:** `BroadcastHandler.activeSosAnnouncements` (`BroadcastHandler.kt:310`) exists strictly in memory and disappears on OS process death before Wi-Fi Direct detail fetch or user review completes.
- **`SavedStateHandle` Unused / Null `[CONFIRMED]`:** `ChatsListViewModel.kt:36-40` declares an `@Inject` constructor leaving `savedStateHandle` `null`, discarding list/filter/navigation state on process kill. `StateRestorationManager.saveState()` has zero callers across the codebase.

---

## 14. Performance, Concurrency & Memory Leak Audit

| Area | Location | Observed Issue | Impact |
|---|---|---|---|
| **100 Hz Routing Spin** | `MeshRouter.kt:561-565` | Polls routing/queue loop at 100 Hz while idle `[CONFIRMED]` | Continuous CPU wakeup and battery drain |
| **10s Queue Blocking** | `IntelligentTransportManager.kt:228-238` | Spins up to 10 seconds waiting on SOS `[CONFIRMED]` | Blocks outbound queue (interactive text/acks) |
| **4s TCP Poll** | `WifiTransportImpl` | Polls TCP port `8988` every 4 seconds `[CONFIRMED]` | Periodic radio/CPU wakeups and socket churn |
| **GATT Perm Busy Loop & Buffer Double-Use** | `BleGattManager.kt:316-327` | Double-uses `BufferPool` when `char == null`; busy-loops when BLE permissions are revoked `[CONFIRMED]` | Buffer corruption / CPU spin |
| **Unbounded `BufferPool` Keys & No Trim** | `BufferPool.kt:22, 79, 170-173` | Unbounded distinct-size map keys, $O(N)$ `queue.contains`, `trimMemory()` never called in prod `[CONFIRMED]` | Unbounded native/heap byte growth under varied chunk sizes |
| **Coroutine Scope Leak** | `DiscoveryEngine.kt:201-208` | `engineScope` never cancelled on shutdown `[CONFIRMED]` | Retains collectors/jobs past lifecycle end |
| **Indefinite WakeLock** | `EmergencyAlarmManager.kt:202-215` | Acquires `FULL_WAKE_LOCK` without timeout `[CONFIRMED]` | Risk of stuck screen/CPU wake if error occurs before release |
| **Per-Tick DB Combine** | `NearbyViewModel.kt:62-135` | Queries Room on each emission inside Flow `combine` `[CONFIRMED]` | Repeated main/background DB pressure during scan updates |
| **Duplicate ViewModels** | `HomeScreen.kt`, `MainActivity.kt:60` | `HomeScreen` creates dual VMs (`HomeViewModel` + `ChatsListViewModel`); `MainActivity` duplicates `SettingsViewModel` `[CONFIRMED]` | Split state ownership and redundant observers |
| **Per-Frame Full Recomposition** | `LandingScreen.kt` | Reads `timeMs` animation tick at top level `[CONFIRMED]` | Full Compose tree recomposition every frame |
| **Allocation in Lazy Items** | `ChatDetailScreen.kt:452-455` | Calls `Calendar.getInstance()` inside item composition `[CONFIRMED]` | Excessive GC allocations on chat scroll |
| **Reflection in Avatar Init** | `AvatarAssets.kt:14-21` | Performs ~50 reflection calls during init and fallback paths `[CONFIRMED]` | Startup hitch and repeated overhead on fallback |

---

## 15. UI/UX, Settings, Navigation & Accessibility Audit

### 15.1 Unwired Settings, Mock Metrics & Ignored Preferences
- **100% Local State + Toast Placeholders `[CONFIRMED]`:** `MessagingSettingsScreen` and `NotificationsSettingsScreen` hold toggle state solely in local Compose `remember` variables and display `Toast` notifications without persisting to `SettingsRepository` or modifying notification/messaging behavior.
- **Hardcoded Metrics & Fake Export `[CONFIRMED]`:**
  - `PrivacySettings` displays a hardcoded `trustedDevicesCount = 4` alongside Toast-only controls.
  - `DeveloperSettings` displays a hardcoded `packetCount = 142850L` and Toast-only buttons, backed by `SettingsViewModel.exportDebugLogs()` (`SettingsViewModel.kt:482-486`) which returns a fake success/stub without exporting real logs.
  - `AboutSettings` fires Toast-only actions and hardcodes `"Version 1.4.0"`, contradicting [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts) (`versionName = "1.0.0"`).
- **Persisted Settings Ignored at Runtime `[CONFIRMED]`:**
  - `EmergencySettings.emergencyNumber` and `sosAutoBroadcast` are not wired to SOS execution; `SosScreen.kt:187, 894` hardcodes `tel:112`.
  - `MeshTheme.kt:58-60` lets Android 12+ Dynamic Color silently mask the user's selected Accent Color with no explanatory UI hint.
  - `LocalMeshAnimations` is only checked in `MessageComposer.kt:53`; all other animated screens ignore `ReduceMotion`. `glassEffectsEnabled` is an unused parameter.
  - `NetworkSettings` BLE toggles are non-reactive, and `SettingsScreen.kt:338, 353-362` displays a static `"Relay ON"` chip with `onClick = {}`.

### 15.2 Navigation, Deep-Link & Screen Functional Defects
- **Startup Profile Race & Dead Routes `[CONFIRMED]`:** `AppNavigation.kt:113` evaluates `hasProfile ?: false` before DataStore finishes loading, briefly flashing/routing existing users into onboarding. `AppNavigation` also defines unused routes (`Screen.Landing`, `Permission`, `ProfileSetup`, `ChatsList`) and `LandingViewModel` has an unreachable `isWelcome` navigation argument (`line 31`).
- **Notification Intent Drop Race `[CONFIRMED]`:** `MainActivity.kt:77-87` processes incoming notification intents synchronously before `NavHost` mounts its graph, risking dropped deep-link navigation on cold start.
- **Broken Custom Photo Avatars `[CONFIRMED]`:** `AvatarAssets.getResId()` falls back to `R.drawable.avatar_01`, `UserAvatarImage.kt:59, 70` checks `avatarResId != null` before `photoTarget`, and `ProfileViewModel.kt:52-68` keeps stale `profilePhotoPath` state — preventing user-picked custom photos from rendering consistently.
- **Fake Wi-Fi SOS `SENT` Confirmation `[CONFIRMED]`:** `SosViewModel.kt:418, 459` evaluates Wi-Fi SOS package delivery as `SENT` purely from `scannedDevices.size > 0` rather than verified Wi-Fi Direct socket transfer completion.
- **Additional UI Flow Bugs `[CONFIRMED]`:**
  - `HomeScreen.kt:130-157`: renders an empty `SearchBar` overlay.
  - `ChatDetailScreen.kt:318-319`: invokes `deleteChat()` followed immediately by `onBack()`, creating a navigation/deletion race, alongside an auto-scroll override.
  - `MediaViewerScreen.kt:180-210`: pinch/drag zoom gestures conflict with horizontal pager swipes.

### 15.3 Accessibility (a11y) & Contrast Barriers
- **Touch Targets Below 48dp Minimum `[CONFIRMED]`:** Violated across `HomeScreen` (40dp avatar), `NearbyDevicesScreen` (28dp clear/sort controls), `BroadcastScreen` (44dp send button), `MessageBubble` (36dp retry icon, 32dp voice play button, inline clickable retry text), `LocationMessageCard` (40dp min height), `MeshDeviceCard` (34dp height), and `AvatarGridBottomSheet` (narrow 6-column grid cells).
- **TalkBack / Semantic Failures `[CONFIRMED]`:**
  - `SosScreen.kt:403-474` (`HoldToActivateButton`) exposes `Role.Button` while relying strictly on `detectTapGestures` with no semantic `onClick` handler, making SOS unusable via TalkBack double-tap or Switch Access.
  - `MeshTopologyCanvas` handles raw canvas tap offsets with zero virtual/semantic nodes for assistive services.
  - `SettingsItemRow`, `MessageBubble`, and `LocationMessageCard` set `mergeDescendants = true` over nested interactive controls, trapping or hiding inner buttons from TalkBack navigation.
- **Font Scaling & Contrast `[CONFIRMED]`:** Fixed-height containers crop or overflow when `9.sp..12.sp` labels scale up with system font size. Light-mode contrast fails WCAG ratios where `SuccessColorDark` (`#4ADE80`) or `onBackground` text sits on `surfaceVariant`.

---

## 16. Build, Compatibility, 16 KB Alignment & Play Store Readiness Audit

### 16.1 SDK Targets, Versioning & Missing Release Artifacts
- **Outdated Target SDK & Version Mismatch `[CONFIRMED]`:** [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts) sets `compileSdk = 34`, `targetSdk = 34`, `versionCode = 1`, and `versionName = "1.0.0"`. Both `PlayStoreReadinessReport.md` and `RELEASE_CANDIDATE_REPORT.md` falsely claim Target SDK 35 and Version 3.0.0.
- **No Release Builds or Mapping Files `[CONFIRMED]`:** Only debug outputs exist (`app-internal-debug.apk` from Oct 27 and `app-production-debug.apk` from Oct 30). Zero release `.apk`/`.aab` bundles or R8 `mapping.txt` files have been built or archived.
- **Wrong ProGuard Keep Rule for Coil `[CONFIRMED]`:** [app/proguard-rules.pro](file:///Users/durgaprasadml/Developer/Mesh-Link/app/proguard-rules.pro#L35) retains `-keep class io.coilkt.**` instead of Coil 2's `coil.**` package, risking missing classes under R8 minification.

### 16.2 16 KB Page-Size Native Library Alignment
- **Verified Aligned on Debug APK `[CONFIRMED PASS]`:** Inspection of ELF `PT_LOAD` program headers and ZIP data offsets in `app/build/outputs/apk/production/debug/app-production-debug.apk` confirms **PASS** for all four bundled native `.so` libraries across `arm64-v8a`, `armeabi-v7a`, and `x86_64` (`p_align = 0x4000` / 16,384 bytes and `data_offset % 16384 == 0`):
  - `libandroidx.graphics.path.so`
  - `libdatastore_shared_counter.so`
  - `libimage_processing_util_jni.so`
  - `libsqlcipher.so`
- **Build-Time Lint Check Disabled `[CONFIRMED]`:** [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts#L189) explicitly disables Android Lint `"ExtractNativeLibs"`. Re-verification on the final signed release `.aab` is still required.

### 16.3 Firebase Config, Permissions & Policy Compliance
- **Flavor Config Collision & Undisclosed Analytics SDK `[CONFIRMED]`:** [app/google-services.json](file:///Users/durgaprasadml/Developer/Mesh-Link/app/google-services.json#L1-L67) reuses identical `mobilesdk_app_id` and `api_key` values across all three product flavors. Firebase Analytics pulls in manifest permissions `AD_ID`, `ACCESS_ADSERVICES_*`, and `BIND_GET_INSTALL_REFERRER_SERVICE` — contradicting `PLAY_STORE_READINESS.md`, which asserts `"0 third-party telemetry/analytics"`.
- **High-Scrutiny Play Policy Permissions `[CONFIRMED]`:** [AndroidManifest.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml) declares `ACCESS_BACKGROUND_LOCATION`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `USE_FULL_SCREEN_INTENT`, `DISABLE_KEYGUARD`, and an unprotected exported `BootCompletedReceiver`. Each requires formal Play Console declaration or removal if unused (`DISABLE_KEYGUARD`, forced wakeups).
- **Supply-Chain & Open-Source Licensing Gaps `[CONFIRMED]`:** The repository lacks `gradle/verification-metadata.xml`, lacks a root `LICENSE` file, and has an incomplete `OPEN_SOURCE_LICENSES.md`.

---

## 17. Test Suite, CI & Documentation-vs-Reality Audit

### 17.1 Test & Benchmark Inventory
| Source Set | File Count | Test / Component Summary | Usage Status |
|---|---|---|---|
| `app/src/test` | `190` `.kt` (+ `2` `.md`) | `740` `@Test` annotations | Active unit test suite (`4` of `13` ViewModels untested: `LandingViewModel`, `AppNavigationViewModel`, `NearbyViewModel`, `MeshDiagnosticsViewModel`) |
| `app/src/androidTest` | `3` `.kt` | `9` `@Test` annotations (`KeystoreManagerInstrumentedTest`, `AppNavigationTest`, `HiltTestRunner`) | **NOT RUN** (no attached device/emulator) |
| `app/src/sharedTest` | `16` `.kt` | Shared test fixtures including `FakeCryptoManager` | Only `3` used; **`13` unused** |
| `benchmark/` | `2` `.kt` | `AppMacrobenchmark`, `BaselineProfileGenerator` | **NOT RUN** (requires device) |

### 17.2 Executed Test & Static Analysis Results
1. **Unit Tests (`./gradlew :app:testProductionDebugUnitTest --offline --continue`):**
   - **Total Executed:** `762` tests across `155` XML suites (`752` passed, **`5` failed**, `0` errors, **`5` skipped**), with **`65` Kotlin compiler warnings** (deprecated BLE/CameraX/repository APIs, `10` unused catches in `BleGattManager`, unused variables, redundant Elvis/safe calls, unchecked casts).
   - **Exact 5 Failing Unit Tests (`steps/144/output.txt:9-135`):**
     1. `BroadcastHandlerTest :: sendSos respects shareLiveLocation false and uses persisted emergencyTemplate` -> `JSONException: JSONObject["lat"] not found` (`BroadcastHandlerTest.kt:353`; production omits `"lat"`/`"lng"` when `shareLocation=false`).
     2. `BroadcastHandlerTest :: receiveSosMessage updates placeholder and triggers showSosNotification` -> `AssertionError` (`BroadcastHandlerTest.kt:306`; expected `peer_sos`, received `PEER_SOS` due to canonicalization).
     3. `TrustManagerTest :: test new peer is DISCOVERED and starts with neutral score` -> `ComparisonFailure: expected:<[peer]1> but was:<[PEER]1>` (`TrustManagerTest.kt:52`).
     4. `MeshCryptoManagerTest :: encryptBytes fails closed for a peer without a public key` -> expected `IllegalStateException`, threw `InvalidKeySpecException` (`MeshCryptoManagerTest.kt:225`).
     5. `MeshCryptoManagerTest :: decryptBytes rejects zero-key ciphertext from a peer without a public key` -> expected `IllegalStateException`, threw `InvalidKeySpecException` (`MeshCryptoManagerTest.kt:243`).
   - **Exact 5 Skipped Tests (`SoakTest.kt:1-86`):** `testFastSmokeSoak`, `test30MinuteSoak`, `test2HourSoak`, `test8HourSoak`, and `test24HourNightlySoak` (skipped via `Assume.assumeTrue(RUN_SOAK_TESTS == "true")`; even if enabled, all five call `messages(0)`!).
2. **Detekt & Android Lint (`./gradlew :app:detekt :app:lintProductionDebug --offline --continue`):**
   - **FAILED in 6s** (environment limitation: `detekt-cli:1.23.6` and `lint-gradle:31.4.1` are absent from the local offline Gradle cache). Static lint/detekt pass status is **NOT VERIFIED**.
3. **Device / Instrumentation / Hardware RF Suites:**
   - **NOT RUN** (`adb devices -l` returned empty — `0` attached devices/emulators). No physical BLE advertising/GATT, Wi-Fi Direct P2P, CameraX, GPS, or audio hardware flows were executed.

### 17.3 Hollow, Vacuous & Misleading Tests
- `ArchitectureTest`: enforces vacuous rule `resideInPackage("com.meshlink..")` that catches zero architectural boundary violations.
- **No-Op Boolean Flag Tests (4 files):** `BleAdvertiserPersistenceTest`, `BleScannerPersistenceTest`, `WifiDirectPersistenceTest`, and `BatteryOptimizationManagerTest` test boolean flags rather than platform/repository persistence.
- **Zero-Assertion Tests:** `ChunkRetransmissionSchedulerTest` and `SingletonLifecycleTest` contain tests with no assertions.
- **Synthetic/Mocked Benchmarks:** `PerformanceBenchmark` and `TransferStressTest` benchmark XOR/dummy loops rather than production crypto/transfer engines.
- **Broken Security Tests:** `SecurityAssertions.assertReplayRejected` simply calls `assertTrue(..., true)`, and `SecurityRegressionTest` decrypts test ciphertexts as Alice instead of Bob.
- **Manipulated Fault/Recovery Thresholds:** `FaultInjectionTest` and `RecoveryTest` assert before injecting faults and lower pass thresholds to `0.20f`.
- **Broken CI & Validator Config:** `.github/workflows/ci.yml` runs `detekt --continue` instead of failing cleanly, omits `ktlint`, and archives flavorless release paths (`outputs/{apk,bundle,mapping}/release/`). `ReleaseArtifactValidator.validateBuildOutputs` checks those same wrong flavorless paths and is never called.

### 17.4 Documentation vs. Reality Contradictions
| Document | Documented Claim | Verified Repository Reality |
|---|---|---|
| `SECURITY_SIGN_OFF.md` | Claims Noise_XX, Ed25519, HKDF-SHA256 | `MeshCryptoManager` uses `secp256r1` ECDH, `SHA256withECDSA`, raw SHA-256 without HKDF (`MeshCryptoManager.kt:397-400`); auto-trust promotion & `"v2|"` bypass exist |
| `PlayStoreReadinessReport.md` / `RELEASE_CANDIDATE_REPORT.md` | Claim Target SDK 35 & Version `3.0.0` | [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts) sets `targetSdk = 34`, `versionName = "1.0.0"`, `versionCode = 1` |
| `PLAY_STORE_READINESS.md` | Claims `"0 third-party telemetry/analytics"` | [app/google-services.json](file:///Users/durgaprasadml/Developer/Mesh-Link/app/google-services.json) enables Firebase Analytics + merges `AD_ID`/`ACCESS_ADSERVICES_*` |
| `DATABASE_STABILITY.md` / [scripts/generate_reports.py](file:///Users/durgaprasadml/Developer/Mesh-Link/scripts/generate_reports.py#L12) | Claims auto-wipe / recovery on corrupt seed | `DatabaseSecurityManager.kt:121-123` fails closed with `SecurityRecoveryException`; corrupt encrypted DBs crash at `DatabaseModule.kt:102-142` |

---

## 18. Prioritized Issue Register

### Critical Blockers (`P0` — Must Fix Before Any Release / Pilot)
- **P0-01 `[CONFIRMED]` Self-Asserted `KEY_EXCHANGE` Auto-Verifies Peers:** `KeyExchangeHandler.kt:121-143, 264-284` calls `trustManager.updatePeerIdentity(..., isVerified = true)` and `sessionManager.createSession(..., verified = true)` without out-of-band fingerprint/QR verification (`com.meshlink.trust` QR/verification components have 0 external callers).
- **P0-02 `[CONFIRMED]` Auto-Promotion to `VERIFIED` & Key-Possession Conflation:** `IncomingPacketDispatcher.kt:190` + `TrustManager.kt:228-230` auto-promote unknown peers from `50` to `VERIFIED` after >10 packets (`score > 60`); `UserRepositoryImpl.kt:390-421` marks any peer with a key or `tm.isPeerVerified(...)` as cryptographically verified.
- **P0-03 `[CONFIRMED]` `"v2|"` AAD/Replay Validation Bypass:** `IncomingPacketDispatcher.kt:162-192` skips AAD and replay protection whenever `finalPayload` omits `"v2|"`, while still rewarding trust points (`line 190`).
- **P0-04 `[CONFIRMED]` Session Counter Reset Replay-Lockout DoS:** `SessionManager.kt:41-66` auto-restores sessions after restart with `verified = true` (`line 59`) and sequence counters reset to `0`, allowing `isReplay(1)` penalties (`-10`) to push peers below `20` (`BLOCKED`).
- **P0-05 `[CONFIRMED]` Weak SOS Integrity Tag & Unbound Conditional Signature Check:** `SosAnnouncement.kt:82-89, 145-170` uses an unkeyed 2-byte SHA-256 truncation; `BroadcastHandler.kt:321-332` checks SOS signatures only conditionally and fails to verify `signingPubKey == cryptoManager.getPeerSigningKey(canonicalSenderId)`.
- **P0-06 `[CONFIRMED]` Mutual Foreground Service Shutdown Bug:** `MeshRelayService.kt:136-142, 279-284` calls `stopSelf()` when `MeshBackgroundService` is `RUNNING`, executing `onDestroy()` -> `meshRepository.stopMesh()` and killing the active mesh.
- **P0-07 `[CONFIRMED]` Unexcluded Secrets/DB/Identity in Android Cloud Backup:** [AndroidManifest.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml#L41-L43) sets `allowBackup="true"` while [backup_rules.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/res/xml/backup_rules.xml) and [data_extraction_rules.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/res/xml/data_extraction_rules.xml) omit `mesh_identity_prefs.xml` (`MeshIdentityManager.kt:27`), `mesh_peer_signing_keys.xml` (`SecurityConstants.kt:50`), `mesh_db`, `mesh_preferences`, and `files/`.
- **P0-08 `[CONFIRMED]` Unredacted PII, Wi-Fi Passphrases, GPS & Plaintext in Release Logs:** `MeshLogger.kt:16-37, 66-100` (unused `LOGGING_ENABLED`), `PrivacyLogInterceptor.kt:5-41`, `WifiP2pManagerFacade.kt:570` (`networkName`/`passPhrase`), `LocationMessageHandler.kt:92-95,135-138,165-168`, `TextMessageHandler.kt:95,104`, `BroadcastHandler.kt:474,494`, and `MeshCrashReporter.kt:22-23`.
- **P0-09 `[CONFIRMED]` SOS Multi-Hop/Historical Targeting, Premature `SENT`, Bad Lookup & Alarm Conflicts:** `BleRepositoryImpl.sendSosMedia()` (`lines 647-700, 720-764`) targets `routedPeers` + `activeChatPeers` (violating direct-range-only & no-multi-hop rules), sends uncompressed camera files (`738, 750`), and marks `DeliveryStatus.SENT` prematurely (`671, 764`); `MeshMessagingManager.kt:250-303` sets `SENT` on attachments without re-sending `sosPacket` JSON; `SosViewModel.kt:418, 459` marks Wi-Fi SOS `SENT` from `scannedDevices.size > 0`; `BroadcastHandler.kt:235, 394` queries `canonicalSenderId` as UUID & formats `"null"` strings; `SosScreen.kt:187, 894` hardcodes `tel:112`, ignoring `EmergencySettings`; `"Loud Alarm"` (`EmergencyAlarmManager.kt:45-308`, `EmergencyAlarmService.kt:158`) violates siren/long-vibration/force-open bans.
- **P0-10 `[CONFIRMED]` Database Fails on Locked Device & Corrupt Encrypted DB Crash Loop:** `DatabaseModule.kt:95-99, 102-142` throws immediately on `KeyguardManager.isDeviceLocked` and preserves corrupt encrypted DBs (`throw e`); `DatabaseModule.kt:69-73` omits `passphraseKey.close()`.
- **P0-11 `[CONFIRMED]` Ambiguous Local User Query (`SELECT * FROM users LIMIT 1`):** `UserDao.kt:22-26` returns an arbitrary row from `users` once remote peers are persisted.
- **P0-12 `[CONFIRMED]` TalkBack Inaccessible SOS Trigger (`HoldToActivateButton`):** `SosScreen.kt:403-474` declares `Role.Button` with `detectTapGestures` only and no semantic `onClick` action, blocking assistive users from triggering SOS.
- **P0-13 `[CONFIRMED]` 5 Failing Core Unit Tests & Untested Hardware/Device Paths:** 5 failing tests across `BroadcastHandlerTest`, `TrustManagerTest`, and `MeshCryptoManagerTest`, plus `0` attached devices for BLE GATT / Wi-Fi Direct / GPS / CameraX instrumentation validation.

### High Severity (`P1` — Reliability, Security & Core Functionality)
- **P1-01 `[CONFIRMED]` Cryptographic Mismatch & Key Rotation/Passthrough Gaps:** `MeshCryptoManager.kt` uses raw SHA-256 on ECDH secret without HKDF (`397-400`), silent `decryptOrPassthrough` (`557-560`), stale `derivedKeys` on `rotateIdentityKeys` (`569-596`), API 31+ `exportIdentity` failure, missing `peerSigningKeyStore` recovery (`88-99`), and unchecked freshness in `RekeyManager`.
- **P1-02 `[CONFIRMED]` Dead/Trivial `SecurityHardening`:** `SecurityHardening.kt:15-61, 140-143` is uncalled and checks only `packageName.startsWith("com.meshlink")`.
- **P1-03 `[CONFIRMED]` Broken Background Service Restarts & Exported `BootCompletedReceiver`:** `PendingIntent.getService(...)` in `MeshBackgroundService.kt:258-269` & `MeshRelayService.kt:298-312` fails in background on API 26+; `BootCompletedReceiver` (`exported="true"` with no permission at [AndroidManifest.xml](file:///Users/durgaprasadml/Developer/Mesh-Link/app/src/main/AndroidManifest.xml#L90-L98)) hits `ForegroundServiceStartNotAllowedException` (`line 79`).
- **P1-04 `[CONFIRMED]` Stub Power & OEM Managers:** `AdaptiveMeshPowerManager.kt:30-65`, `OemCompatibilityManager.kt:82-84`, and unused `BatteryOptimizationManager` (`MeshLifecycleManager.kt:20`) leave Doze/Battery Saver unmitigated.
- **P1-05 `[CONFIRMED]` SOS & UI State Lost on OS Process Death:** `BroadcastHandler.activeSosAnnouncements` (`line 310`) is in-memory only; `ChatsListViewModel.kt:36-40` leaves `savedStateHandle` `null`; `StateRestorationManager.saveState()` has `0` callers.
- **P1-06 `[CONFIRMED]` Room Schema Export Disabled & No-Op Migrations 1–6 & Missing Foreign Keys:** `MeshDatabase.kt:6` (`exportSchema = false`), `MeshDatabaseMigrations.kt:102-136`, zero `@ForeignKey` annotations.
- **P1-07 `[CONFIRMED]` Outdated Target SDK (34), Version Mismatch & ProGuard Coil Typo:** [app/build.gradle.kts](file:///Users/durgaprasadml/Developer/Mesh-Link/app/build.gradle.kts) (`targetSdk = 34`, `versionName = "1.0.0"`, Lint `"ExtractNativeLibs"` disabled at `line 189`), [app/proguard-rules.pro](file:///Users/durgaprasadml/Developer/Mesh-Link/app/proguard-rules.pro#L35) keeps `io.coilkt.**` instead of `coil.**`, zero release `.aab`/`.apk`/`mapping.txt` artifacts.
- **P1-08 `[CONFIRMED]` Firebase Flavor Collision & Undisclosed Ad/Analytics Permissions:** [app/google-services.json](file:///Users/durgaprasadml/Developer/Mesh-Link/app/google-services.json) shares one `mobilesdk_app_id`/`api_key` across 3 flavors; merges `AD_ID` & `ACCESS_ADSERVICES_*` contrary to `PLAY_STORE_READINESS.md`.
- **P1-09 `[CONFIRMED]` Unwired Placeholders Across Settings Screens:** `MessagingSettingsScreen`, `NotificationsSettingsScreen`, `PrivacySettings`, `DeveloperSettings`, `AboutSettings`, `NetworkSettings`, `SettingsScreen.kt:338, 353-362`, and `SettingsViewModel.exportDebugLogs()` (`482-486`).
- **P1-10 `[CONFIRMED]` Broken Custom Avatar Photo Rendering & Profile Sync Collision:** `AvatarAssets.getResId()`, `UserAvatarImage.kt:59, 70`, and `ProfileViewModel.kt:52-68` prioritize fallback drawables / stale paths over custom photos; `ProfileSyncManager.kt:38-61` `image/webp` transfer listener collides with `MeshMessagingManager.kt:134-143` -> `MediaMessageHandler`, polluting 1:1 chats with `"📷 Image"` and racing on temp file deletion.
- **P1-11 `[CONFIRMED]` Navigation Startup & Deep-Link Races:** `AppNavigation.kt:113` (`hasProfile ?: false`), dead onboarding/list routes, `MainActivity.kt:77-87` pre-`NavHost` notification intent race, `ChatDetailScreen.kt:318-319` delete/back race.
- **P1-12 `[CONFIRMED]` Lock-Screen SOS Privacy Leak:** `NotificationHelper.kt:142` sets `VISIBILITY_PUBLIC` on the SOS channel.
- **P1-13 `[CONFIRMED]` Split Routing State & `MeshRouter` Protocol Bugs:** `RoutingTable` (`BeaconHandler.kt:26,55`, `MeshTopologyManager.kt:45`) vs `RouteCache` (`MeshRouter.kt:67`, `RouteManager.kt:27`) are disconnected stores causing empty/stale beacons; `MeshRouter` fakes `DispatchResult.Queued` with 0 peers (`470-495`), underflows `congestionMonitor` (`161, 201`), leaks `nextHop == null` unicast packets into broadcast rules (`392-400`), and skips `MeshIdNormalizer.canonicalize` in self-loop checks (`581-607`).
- **P1-14 `[CONFIRMED]` Wi-Fi Direct Single-Group Trap, Peer Guessing & Synthetic Peer IDs:** `WifiP2pManagerFacade.kt:210-337, 431-434` returns `true` if connected to any P2P group and falls back to single-peer/substring guessing; `WifiTransportImpl.kt:53-71, 104-116, 177-186` mutates flows in getters, emits `"WIFI_DIRECT_PEER"`, and ignores `excludeAddress`/`includeAddress`.
- **P1-15 `[CONFIRMED]` Messaging Retry Storms, State Machine Gaps, General File & Location Bugs:** `DeliveryTracker.kt:27,59,75` triggers 0ms immediate retries after 8s timeout; `RetryCoordinator.kt:85,239-240` ignores `isRunning` and retries non-`TEXT` via `sendMessage()`; `MeshMessagingManager.kt:214-248` omits image thumbnails and retries `LOCATION` unencrypted with `"Me"`; `MessageStateMachine.kt:36-46` omits `FAILED` from `isTerminalState`; `ChatDetailViewModel` drops `MeshResult` errors silently; `RetryWorker` 15m period > 10m TTL; `BroadcastHandler.kt:417-420` omits `"timestamp"` + uses 32-bit `hashCode()`; `MediaMessageHandler.kt:217,223` saves non-image/non-audio files as `"Unsupported File"`; `TransferManager.kt:389-401,467-470,761-777` puts `MEDIA_META` + small `<=50KB` files over BLE & blocks 45s on voice; `LocationProvider.kt:133-165` discards `bestIntermediate` fixes on 8s timeout; `MeshMessagingManager.kt:569-604` `checkAndTriggerHandshake` mis-keys MAC-rotated addresses; `ImageCompressor` omits EXIF rotation; `VoicePlayer` skips AudioFocus.

### Medium Severity (`P2` — Performance, Memory, Accessibility & Code Health)
- **P2-01 `[CONFIRMED]` High-Frequency Polling & Queue Starvation Loops:** `MeshRouter.kt:561-565` (100 Hz), `IntelligentTransportManager.kt:228-238` (10s SOS spin), `WifiTransportImpl` (4s TCP 8988 poll), `BleGattManager.kt:310-327` (`BufferPool` double-use/enqueue on `char == null` & permission busy loop).
- **P2-02 `[CONFIRMED]` Unbounded `BufferPool` Keys, Leaked Scopes, Unsynchronized Maintenance & Indefinite WakeLock:** `BufferPool.kt:22, 79, 170-173` (`trimMemory()` unused), `DiscoveryEngine.kt:201-208` (`engineScope` never cancelled), `MaintenanceScheduler.kt:48-51`, `EmergencyAlarmManager.kt:202-215` (infinite `FULL_WAKE_LOCK` + un-restored max volume).
- **P2-03 `[CONFIRMED]` UI Jank, N+1 DB Queries & Duplicate ViewModels / Composables:** `NearbyViewModel.kt:62-135`, `MessagingRepositoryImpl.kt:36-54`, `HomeScreen.kt` + `MainActivity.kt:60` + `AppNavigationViewModel` duplicate ViewModels/mesh starts, `LandingScreen.kt` (`timeMs`), `ChatDetailScreen.kt:452-455` (`Calendar.getInstance()`), `AvatarAssets.kt:14-21` (50x reflection), synchronous `File.exists()` & Intents/Clipboard inside composables.
- **P2-04 `[CONFIRMED]` DAO Layering & Storage Accounting Mismatches:** `ChatDao.kt:59-80, 123-154` (hardcoded SOS logic/strings), `CacheManager.kt:173-176` (misses `mesh_media/*.amr`, unchecked `File.delete()`).
- **P2-05 `[CONFIRMED]` Touch Targets <48dp, Merged Semantics & Contrast/Scale Bugs:** `HomeScreen`, `NearbyDevicesScreen`, `BroadcastScreen`, `MessageBubble`, `LocationMessageCard`, `MeshDeviceCard`, `AvatarGridBottomSheet`, `MeshTopologyCanvas`, `SettingsItemRow`, light-mode `SuccessColorDark` contrast, non-scaling `9.sp..12.sp` text, `ReduceMotion` ignored outside `MessageComposer.kt:53`.
- **P2-06 `[CONFIRMED]` Hollow Tests, Disabled Soak Checks & Broken CI Paths:** `ArchitectureTest`, 4 no-op persistence tests, 2 zero-assert tests, `SoakTest` passing `messages(0)`, `SecurityAssertions.assertReplayRejected` = `true`, wrong flavorless paths in `.github/workflows/ci.yml` & `ReleaseArtifactValidator`, offline failure of `detekt` & `lintProductionDebug`, `65` Kotlin warnings, `13` unused `sharedTest` files, `4` untested ViewModels.
- **P2-07 `[CONFIRMED]` Missing Dependency Lock/Licenses & Play Policy Justification:** Missing `gradle/verification-metadata.xml`, missing root `LICENSE`, incomplete `OPEN_SOURCE_LICENSES.md`, unverified Play justification for `ACCESS_BACKGROUND_LOCATION`, `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`, `USE_FULL_SCREEN_INTENT`, `DISABLE_KEYGUARD`.
- **P2-08 `[SUSPECTED]` Potential RF Multi-Peer Instability Under Real Hardware Contention:** Based on `BleGattManager.kt:316-327` buffer/permission issues, `WifiP2pManagerFacade` single-group trap, `MeshRouter.kt` polling contention, and zero physical-device instrumentation test runs (`adb devices -l` empty), multi-peer BLE GATT + Wi-Fi Direct concurrency remains unverified under live RF conditions.

### Low Severity (`P3` — Polish, Cleanups & Dead Artifacts)
- **P3-01 `[CONFIRMED]` Unused Theme, UI Remnants & Large Dead Subsystems:** Unused `glassEffectsEnabled`, `MeshTheme.kt:58-60` undocumented Dynamic Color accent masking, empty `HomeScreen.kt:130-157` `SearchBar` overlay, `MediaViewerScreen.kt:180-210` zoom/pager conflict, dead `AppNavigation` routes & `LandingViewModel` `isWelcome` arg (`line 31`), plus ~50+ dead classes across `recovery.engine`, `metrics`, `analytics.engine`, `trust` (`14/17`), `video` (`8/9`), `voice` (`8/9`), `emergency` (`4` dead/mock + `4` sinks), `designsystem/components`, and `config`.
- **P3-02 `[CONFIRMED]` Duplicate Configs, Unused Logging Flags & Compiler Warnings:** Dead `StorageConfig` duplicating `CacheManager.kt:24-25` constants, duplicate `BleConfig`/`MeshAnalytics`/`PowerState`/`TransferState`/`AppResult`, unused `LOGGING_ENABLED` flag in `MeshLogger.kt`, `65` compiler warnings (`10` unused catches in `BleGattManager`, unchecked casts, deprecated calls).
- **P3-03 `[CONFIRMED]` Contradictory & Stale Audit/Readiness Markdown Reports:** Documentation claims in `SECURITY_SIGN_OFF.md`, `PlayStoreReadinessReport.md`, `RELEASE_CANDIDATE_REPORT.md`, `PLAY_STORE_READINESS.md`, and `DATABASE_STABILITY.md` diverge from checked-in code and Gradle config.

---

## 19. Comprehensive Testing Strategy

To elevate Mesh-Link to verifiable production readiness, replace all hollow/tautological tests and close the device/offline verification gaps across all **20 testing domains**:

1. **Unit Testing Architecture:**
   - Replace `FakeCryptoManager` duplication across `13` unused `sharedTest` files with a curated single shared-test fixture set.
   - Fix the 5 failing unit tests (`BroadcastHandlerTest`, `TrustManagerTest`, `MeshCryptoManagerTest`) by aligning contracts (`InvalidKeySpecException` vs `IllegalStateException`, ID canonicalization, optional SOS `"lat"`/`"lng"`) rather than weakening assertions.
   - Add full unit suites for all `4` untested ViewModels (`LandingViewModel`, `AppNavigationViewModel`, `NearbyViewModel`, `MeshDiagnosticsViewModel`) and wire real behavior assertions for every Settings screen.
2. **Android Instrumentation Testing (`androidTest`):**
   - Expand `app/src/androidTest` beyond 3 files (`9` tests) on real devices (API 29, 31, 33, 34, 35) to cover Android Keystore operations, `BootCompletedReceiver`, foreground service transitions, and `DatabaseModule` under locked vs unlocked states.
3. **Compose UI & State Testing:**
   - Use `createAndroidComposeRule` with semantics assertions to test `AppNavigation` cold-start DataStore gating (`hasProfile`), `MainActivity` notification intent deep linking, `ChatDetailScreen` delete/back ordering, custom photo vs fallback avatar rendering, and `HomeScreen` search interaction.
4. **Room Database & Migration Testing:**
   - Enable `exportSchema = true` in `MeshDatabase.kt:6` to generate `app/schemas/1..13.json`.
   - Implement `MigrationTestHelper` automated tests validating upgrades across every historical version `1 -> 13` (especially no-ops `1..7` and reconstruction in `MIGRATION_7_8`), plus cascade/orphan behavior once `@ForeignKey` rules are added.
5. **SQLCipher & Encrypted Recovery Testing:**
   - Add instrumentation tests covering: (a) clean passphrase `.close()`, (b) locked screen (`KeyguardManager.isDeviceLocked`) deferred startup without crash, (c) zero-byte/unencrypted DB replacement, (d) corrupted encrypted DB recovery/backup-restore UX, and (e) corrupted `MasterKey` / `peerSigningKeyStore` recovery.
6. **Cryptography & Security Protocol Testing:**
   - Delete tautological `SecurityAssertions.assertReplayRejected` (`assertTrue(..., true)`) and fix `SecurityRegressionTest` to decrypt as Bob rather than Alice.
   - Add adversarial unit tests verifying: unverified `KEY_EXCHANGE` never sets `isVerified = true`; >10 valid packets never auto-promote `DISCOVERED -> VERIFIED`; omitting `"v2|"` fails AAD/replay check; unsigned or mismatched-key SOS payloads are rejected; HKDF key derivation & `RekeyManager` replay windows hold across restarts; `decryptOrPassthrough` is eliminated or fails closed.
7. **BLE & GATT Protocol Testing:**
   - Test `BleGattManager` characteristic null/missing-permission recovery without busy loops or double-buffer reuse, MTU negotiation, notification subscription queues, and multi-peripheral round-robin GATT connections on at least 3 physical Android devices of mixed OEMs (e.g., Pixel, Samsung, Xiaomi/OnePlus).
8. **Device Discovery & MAC Rotation Testing:**
   - Validate BLE scanning/advertising with hardware MAC rotation on Android 10–15 devices: verify peer display names reflect actual Mesh-Link usernames (never stale generic defaults), deduplication by canonical peer ID succeeds across rotated MACs, and background `ScanFilter` survives screen-off states.
9. **Mesh Routing, Flooding & Loop-Prevention Testing:**
   - Build deterministic multi-node topology simulations (line, diamond, partition, loop) verifying TTL decrement, duplicate packet suppression cache sizing/expiry, event-driven routing without 100 Hz busy polling, and strict enforcement that SOS packets NEVER multi-hop forward beyond direct range.
10. **Wi-Fi Direct P2P Lifecycle Testing:**
    - Run physical multi-device instrumented/RF matrix tests verifying P2P discovery, Group Owner negotiation, socket lifecycle (`WifiSocketTransport`), transfer cancellation, clean group teardown (`removeGroup`), and absence of plaintext `passPhrase`/`networkName` log emission.
11. **Chunked & Resumable Media Transfer Testing:**
    - Verify disk-backed `TransferManager.kt` on physical Wi-Fi Direct links using corrupted-chunk injection, mid-transfer socket kills, and multi-megabyte voice/image/file payloads: validate SHA chunk integrity verification, exact-offset resume from last verified chunk, zero interference with concurrent interactive text latency, and accurate `CacheManager` cleanup including `filesDir/mesh_media/*.amr`.
12. **SOS Emergency Pipeline End-to-End Testing:**
    - Execute physical two-device end-to-end tests covering all 12 product rules: connectionless BLE announcement triggers direct-range Wi-Fi Direct full package transfer (location, battery, front/rear CameraX photos, emergency message), verified peers keep verified badge while unknown peers stay clearly unverified, announcements alone never mark full delivery or `SENT`, recipient displays real payload, notification uses short vibration only (no siren, no forced foreground launch), and `EmergencySettings.emergencyNumber` overrides hardcoded `112`.
13. **Location Sharing & Freshness Testing:**
    - Test `LocationProvider` freshness thresholds, mock/disabled GPS failure paths, repeat-tap debouncing, coordinate serialization precision round-trips (`ChatDao` / `LocationMessageHandler`), and absence of raw `lat/lng/acc` log leakage.
14. **Background Execution, Doze & OEM Testing:**
    - Run `adb shell dumpsys deviceidle force-idle` (Doze) and App Standby tests across API 29–35 verifying: `MeshRelayService` + `MeshBackgroundService` never mutually `stopSelf()`/`stopMesh()`; `WorkManager` / `PendingIntent.getForegroundService` restarts succeed cleanly; `BootCompletedReceiver` obeys API 31+/34+ foreground-start restrictions without crashing.
15. **Process Death & State Restoration Testing:**
    - Automated `adb shell am kill` + UI Automator / Compose tests verifying recovery of `activeSosAnnouncements`, chat scroll/draft state (`SavedStateHandle`), pending retry queue (`10`-minute expiry compliance), and `SessionManager` replay watermarks across process restarts.
16. **Memory Leaks, `BufferPool` & Soak Testing:**
    - Replace no-op `messages(0)` in `SoakTest` with multi-hour high-throughput message/media transfers under LeakCanary + heap profiler: verify `BufferPool` bucket cap & `trimMemory()` hooks, `DiscoveryEngine.engineScope` cancellation, zero ViewModel/Activity/WakeLock leaks (`EmergencyAlarmManager` timeout release), and stable native/heap RSS.
17. **Concurrency & Race-Condition Stress Testing:**
    - Run Lincheck / high-concurrency coroutine tests (`Dispatchers.Default` stress) on `SessionManager`, `TrustManager`, `MessageStateMachine`, `GattWriteQueueImpl`, and `TransferManager` during simultaneous incoming BLE packets, UI deletes, key rotations, and reconnections.
18. **Accessibility & Font/Display Scaling Testing:**
    - Enable AccessibilityChecks in Robolectric/Compose UI tests + manual TalkBack & Switch Access audits: assert `>= 48dp` touch targets on every interactive element, verify accessible SOS trigger semantics (`onClick` / long-press alternative), inspect unmerged nested buttons, verify `ReduceMotion` on all animations, test `2.0x` font scaling + display size `Large`, and enforce WCAG AA color contrast (`>= 4.5:1` / `>= 3.0:1`).
19. **Android API Level & Device Compatibility Matrix Testing:**
    - Test across API 29 (scoped storage/BLE perms), API 31 (`BLUETOOTH_SCAN`/`CONNECT`/`ADVERTISE`, Keystore non-exportability), API 33 (`POST_NOTIFICATIONS`, `NEARBY_WIFI_DEVICES`), API 34 (`FOREGROUND_SERVICE_*` types), and API 35 (16 KB page-size emulator/device, edge-to-edge behavior) across Samsung OneUI, Pixel AOSP, and aggressive-killer OEMs (Xiaomi/OnePlus).
20. **Release Build, R8/ProGuard & Play Store Readiness Verification:**
    - Fix `.github/workflows/ci.yml` to run `ktlint`, `detekt` (fail-fast), `lintProductionRelease` (without suppressing `"ExtractNativeLibs"`), build `bundleProductionRelease` + `assembleProductionRelease`, validate `mapping.txt` & Coil 2/SQLCipher/Hilt runtime behavior on release builds, verify 16 KB alignment on the signed `.aab`, eliminate `AD_ID` / undisclosed Firebase Analytics or update Play Data Safety, lock dependencies (`verification-metadata.xml`), and ensure `OPEN_SOURCE_LICENSES.md` / root `LICENSE` completeness.

---

## 20. Production Readiness Verdict

### Verdict: **NOT PRODUCTION READY (`NO-GO` FOR PLAY STORE RELEASE OR LIVE EMERGENCY PILOT)**

Mesh-Link demonstrates substantial engineering breadth—an encrypted local storage layer (SQLCipher), a structured multi-transport abstraction (BLE GATT, connectionless BLE beacons/SOS, Wi-Fi Direct socket transfers, disk-backed chunked `TransferManager`), Jetpack Compose UI screens, and 752 passing unit tests. However, **critical end-to-end security, life-safety SOS reliability, background lifecycle, persistence, and verification gaps make the application unsafe for public release or emergency field reliance in its current state**:

1. **Identity & Trust Collapse (`P0-01`..`P0-04`):** Any peer can automatically become marked `VERIFIED` via self-asserted key exchange (`KeyExchangeHandler`) or merely by sending >10 packets (`TrustManager`), while non-`v2|` payloads bypass AAD/replay checks and process restarts reset session replay counters.
2. **SOS Reliability & Safety Violations (`P0-05`, `P0-09`, `P0-12`):** An emergency application cannot rely on a 2-byte unkeyed BLE integrity tag, optional self-signed SOS JSON verification, Wi-Fi SOS confirmation faked via `scannedDevices.size > 0`, hardcoded `tel:112` ignoring user settings, or an SOS button inaccessible to TalkBack/Switch Access.
3. **Background & Storage Fragility (`P0-06`, `P0-07`, `P0-08`, `P0-10`, `P0-11`):** `MeshRelayService` kills `MeshBackgroundService`'s active mesh on startup conflict; SQLCipher fails when the device is locked or corrupt; `UserDao` uses `LIMIT 1` without a local-user predicate; sensitive identity/signing prefs & DB remain eligible for Android backups; and Wi-Fi passphrases, GPS coordinates, and plaintext messages leak into production logs.
4. **Unwired UI, Compliance & Unverified Hardware Execution (`P0-13`, `P1-07`, `P1-08`, `P1-09`):** Multiple Settings screens are local-state/Toast stubs; `targetSdk = 34` lags Play requirements; Coil ProGuard rules target the wrong package; Firebase Analytics contradicts Play Data Safety documentation; `detekt`/`lint` failed offline; and **zero physical-device RF/BLE/Wi-Fi Direct or instrumentation tests have been executed**.

**Recommended Gate:** Complete Phases 1–4 (Security/Trust/SOS Integrity + Background/DB/Privacy Hardening + Feature/Settings/a11y Fixes) and Phases 5–8 (Real Test Repair, Multi-Device RF Soak Validation, Release/R8/Target-35/Compliance Gate) in [MESH_LINK_REMEDIATION_ROADMAP.md](file:///Users/durgaprasadml/Developer/Mesh-Link/docs/audit/MESH_LINK_REMEDIATION_ROADMAP.md) before any internal field trial or store submission.
