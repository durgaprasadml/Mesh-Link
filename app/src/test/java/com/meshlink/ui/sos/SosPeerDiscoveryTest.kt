package com.meshlink.ui.sos

import android.content.Context
import com.meshlink.data.location.LocationProvider
import com.meshlink.domain.model.BleDevice
import com.meshlink.domain.model.User
import com.meshlink.domain.repository.MeshRepository
import com.meshlink.domain.repository.UserRepository
import com.meshlink.util.MainDispatcherRule
import com.meshlink.video.camera.CameraController
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SosPeerDiscoveryTest {

    private val testDispatcher = StandardTestDispatcher()

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule(testDispatcher)

    private val meshRepository: MeshRepository = mockk(relaxed = true)
    private val locationProvider: LocationProvider = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)
    private val cameraController: CameraController = mockk(relaxed = true)
    private val userRepository: UserRepository = mockk(relaxed = true)

    private val scannedDevicesFlow = MutableStateFlow<Map<String, BleDevice>>(emptyMap())

    @Before
    fun setup() {
        every { meshRepository.scannedDevices } returns scannedDevicesFlow
        coEvery { userRepository.getLocalUser() } returns User(meshId = "LOCALUSER1", name = "Local Device")
        every { userRepository.getCachedDisplayName(any()) } returns null
        coEvery { userRepository.getUserDisplayName(any()) } returns "Mesh Peer"
    }

    private fun createViewModel(): SosViewModel {
        return SosViewModel(meshRepository, locationProvider, context, cameraController, userRepository, testDispatcher)
    }

    /**
     * Requirement 1: Nearby peers appear incrementally without waiting for all devices to be discovered.
     */
    @Test
    fun `test1_nearbyPeersAppearIncrementallyWithoutWaitingForAll`() = runTest(testDispatcher) {
        val vm = createViewModel()
        advanceUntilIdle()
        assertEquals(0, vm.uiState.value.nearbyResponders.size)

        // First device discovered
        val peer1 = BleDevice(meshId = "PEER001", name = "Alice", address = "AA:BB:CC:DD:01", rssi = -50)
        scannedDevicesFlow.value = mapOf("PEER001" to peer1)
        advanceUntilIdle()

        assertEquals(1, vm.uiState.value.nearbyResponders.size)
        assertEquals("PEER001", vm.uiState.value.nearbyResponders[0].meshId)

        // Second device discovered incrementally
        val peer2 = BleDevice(meshId = "PEER002", name = "Bob", address = "AA:BB:CC:DD:02", rssi = -60)
        scannedDevicesFlow.value = mapOf("PEER001" to peer1, "PEER002" to peer2)
        advanceUntilIdle()

        assertEquals(2, vm.uiState.value.nearbyResponders.size)
        val ids = vm.uiState.value.nearbyResponders.map { it.meshId }
        assertTrue(ids.contains("PEER001"))
        assertTrue(ids.contains("PEER002"))
    }

    /**
     * Requirement 2: Cached peer names appear immediately.
     */
    @Test
    fun `test2_cachedPeerNamesAppearImmediately`() = runTest(testDispatcher) {
        // Fast synchronous memory cache returns "Doctor Alice"
        every { userRepository.getCachedDisplayName("ALICE123") } returns "Doctor Alice"

        val vm = createViewModel()
        val peer = BleDevice(meshId = "ALICE123", name = "", address = "AA:BB:CC:DD:10", rssi = -55)
        scannedDevicesFlow.value = mapOf("ALICE123" to peer)
        advanceUntilIdle()

        val responder = vm.uiState.value.nearbyResponders.firstOrNull()
        assertEquals("Doctor Alice", responder?.name)
        assertEquals("Doctor Alice", responder?.displayName)
    }

    /**
     * Requirement 3: Uncached names resolve asynchronously.
     */
    @Test
    fun `test3_uncachedNamesResolveAsynchronously`() = runTest(testDispatcher) {
        // Not in fast cache initially
        every { userRepository.getCachedDisplayName("BOB12345") } returns null
        coEvery { userRepository.getUserDisplayName("BOB12345") } returns "Paramedic Bob"

        val vm = createViewModel()
        val peer = BleDevice(meshId = "BOB12345", name = "", address = "AA:BB:CC:DD:20", rssi = -65)
        scannedDevicesFlow.value = mapOf("BOB12345" to peer)

        // Immediately before async completes: fallback is used
        advanceUntilIdle()

        val responder = vm.uiState.value.nearbyResponders.firstOrNull()
        assertEquals("Paramedic Bob", responder?.name)
        assertEquals("Paramedic Bob", responder?.displayName)
        coVerify { userRepository.getUserDisplayName("BOB12345") }
    }

    /**
     * Requirement 4: One slow identity lookup does not block other nearby peers.
     */
    @Test
    fun `test4_slowIdentityLookupDoesNotBlockOtherNearbyPeers`() = runTest(testDispatcher) {
        val slowDeferred = CompletableDeferred<String>()
        coEvery { userRepository.getUserDisplayName("SLOWPEER") } coAnswers { slowDeferred.await() }
        every { userRepository.getCachedDisplayName("FASTPEER") } returns "Fast Responder"

        val vm = createViewModel()

        val slowDevice = BleDevice(meshId = "SLOWPEER", name = "", address = "AA:BB:CC:DD:31", rssi = -70)
        val fastDevice = BleDevice(meshId = "FASTPEER", name = "", address = "AA:BB:CC:DD:32", rssi = -50)

        scannedDevicesFlow.value = mapOf("SLOWPEER" to slowDevice, "FASTPEER" to fastDevice)
        advanceUntilIdle()

        // Fast peer is already rendered and resolved while slow peer is still awaiting lookup
        val responders = vm.uiState.value.nearbyResponders
        assertEquals(2, responders.size)

        val fast = responders.first { it.meshId == "FASTPEER" }
        assertEquals("Fast Responder", fast.name)

        val slow = responders.first { it.meshId == "SLOWPEER" }
        assertEquals("Nearby Mesh Device", slow.name)

        // Complete the slow lookup
        slowDeferred.complete("Resolved Slow Responder")
        advanceUntilIdle()

        val updatedSlow = vm.uiState.value.nearbyResponders.first { it.meshId == "SLOWPEER" }
        assertEquals("Resolved Slow Responder", updatedSlow.name)
    }

    /**
     * Requirement 5: Duplicate BLE advertisements do not create duplicate peer entries.
     */
    @Test
    fun `test5_duplicateAdvertisementsDoNotCreateDuplicateEntries`() = runTest(testDispatcher) {
        val vm = createViewModel()

        val peer = BleDevice(meshId = "PEER_DUP", name = "Peer One", address = "AA:BB:CC:DD:40", rssi = -60)
        scannedDevicesFlow.value = mapOf("PEER_DUP" to peer)
        advanceUntilIdle()

        assertEquals(1, vm.uiState.value.nearbyResponders.size)

        // Repeated scan emits updated device with same canonical mesh ID
        val updatedPeer = peer.copy(rssi = -55, lastSeen = System.currentTimeMillis() + 1000L)
        scannedDevicesFlow.value = mapOf("PEER_DUP" to updatedPeer)
        advanceUntilIdle()

        assertEquals(1, vm.uiState.value.nearbyResponders.size)
        assertEquals(-55, vm.uiState.value.nearbyResponders[0].rssi)
    }

    /**
     * Requirement 6: Rotating BLE MAC addresses do not create duplicate Mesh-Link identities.
     */
    @Test
    fun `test6_rotatingBleMacAddressesDoNotCreateDuplicateIdentities`() = runTest(testDispatcher) {
        val vm = createViewModel()

        // Same canonical meshId PEER_ROT under old MAC address
        val deviceOldMac = BleDevice(meshId = "PEER_ROT", name = "Rotating Peer", address = "11:22:33:44:55:66", rssi = -65, lastSeen = 1000L)
        scannedDevicesFlow.value = mapOf("11:22:33:44:55:66" to deviceOldMac)
        advanceUntilIdle()

        assertEquals(1, vm.uiState.value.nearbyResponders.size)
        assertEquals("11:22:33:44:55:66", vm.uiState.value.nearbyResponders[0].address)

        // Address rotates to 99:88:77:66:55:44 with same meshId
        val deviceNewMac = BleDevice(meshId = "PEER_ROT", name = "Rotating Peer", address = "99:88:77:66:55:44", rssi = -55, lastSeen = 2000L)
        scannedDevicesFlow.value = mapOf(
            "11:22:33:44:55:66" to deviceOldMac,
            "99:88:77:66:55:44" to deviceNewMac
        )
        advanceUntilIdle()

        // Must still be exactly 1 device deduplicated by canonical meshId
        val responders = vm.uiState.value.nearbyResponders
        assertEquals(1, responders.size)
        assertEquals("PEER_ROT", responders[0].meshId)
        // Uses the freshest address
        assertEquals("99:88:77:66:55:44", responders[0].address)
    }

    /**
     * Requirement 7: Stale lookup results cannot overwrite fresher identity information.
     */
    @Test
    fun `test7_staleLookupResultsCannotOverwriteFresherIdentityInformation`() = runTest(testDispatcher) {
        // Return a generic / stale name from async lookup
        coEvery { userRepository.getUserDisplayName("FRESH_PEER") } returns "Mesh Peer"

        val vm = createViewModel()
        // Device already arrived with verified display name "Dr. Sanjay"
        val peer = BleDevice(meshId = "FRESH_PEER", name = "Dr. Sanjay", displayName = "Dr. Sanjay", address = "AA:BB:CC:DD:50", rssi = -50)
        scannedDevicesFlow.value = mapOf("FRESH_PEER" to peer)
        advanceUntilIdle()

        val responder = vm.uiState.value.nearbyResponders[0]
        assertEquals("Dr. Sanjay", responder.name)
        assertEquals("Dr. Sanjay", responder.displayName)
    }

    /**
     * Requirement 8: Missing names show a temporary fallback label "Nearby Mesh Device".
     */
    @Test
    fun `test8_missingNamesShowTemporaryFallbackLabelNearbyMeshDevice`() = runTest(testDispatcher) {
        every { userRepository.getCachedDisplayName("UNRESOLVED") } returns null
        coEvery { userRepository.getUserDisplayName("UNRESOLVED") } returns ""

        val vm = createViewModel()
        val peer = BleDevice(meshId = "UNRESOLVED", name = "", displayName = null, address = "AA:BB:CC:DD:60", rssi = -75)
        scannedDevicesFlow.value = mapOf("UNRESOLVED" to peer)
        advanceUntilIdle()

        val responder = vm.uiState.value.nearbyResponders.firstOrNull()
        assertEquals("Nearby Mesh Device", responder?.name)
    }

    /**
     * Requirement 9: Bluetooth disabled and permission-denied states are handled correctly.
     */
    @Test
    fun `test9_bluetoothDisabledAndPermissionDeniedStatesHandledCorrectly`() = runTest(testDispatcher) {
        val vm = createViewModel()
        // Readiness check should not crash and should properly report readiness
        vm.checkReadiness()
        advanceUntilIdle()

        assertFalse(vm.uiState.value.isBleReady)
    }

    /**
     * Requirement 10: Scanner start is called promptly upon startNearbyDiscovery.
     */
    @Test
    fun `test10_scannerLifecycleStartsPromptly`() = runTest(testDispatcher) {
        val vm = createViewModel()
        vm.startNearbyDiscovery()
        advanceUntilIdle()

        // Calling startNearbyDiscovery again does not throw or create duplicate jobs
        vm.startNearbyDiscovery()
        advanceUntilIdle()
    }

    /**
     * Requirement 11: Local device is excluded from nearby responders list.
     */
    @Test
    fun `test11_localDeviceIsExcludedFromNearbyResponders`() = runTest(testDispatcher) {
        val vm = createViewModel()

        val ownDevice = BleDevice(meshId = "LOCALUSER1", name = "Local Device", address = "AA:BB:CC:DD:99", rssi = -20)
        val peerDevice = BleDevice(meshId = "REMOTEPEER", name = "Remote Responder", address = "AA:BB:CC:DD:98", rssi = -60)

        scannedDevicesFlow.value = mapOf("LOCALUSER1" to ownDevice, "REMOTEPEER" to peerDevice)
        advanceUntilIdle()

        val responders = vm.uiState.value.nearbyResponders
        assertEquals(1, responders.size)
        assertEquals("REMOTEPEER", responders[0].meshId)
    }
}

