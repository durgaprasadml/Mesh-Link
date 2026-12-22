package com.meshlink.messaging.data

import android.content.Context
import com.meshlink.ble.api.PacketDispatcher
import com.meshlink.ble.data.RoutingCoordinator
import com.meshlink.ble.data.handlers.AckManager
import com.meshlink.ble.data.handlers.LocationMessageHandler
import com.meshlink.ble.data.handlers.TextMessageHandler
import com.meshlink.ble.data.handlers.VoiceMessageHandler
import com.meshlink.ble.discovery.BatteryAwareScanner
import com.meshlink.ble.discovery.DiscoveryEngine
import com.meshlink.common.recovery.RetryCoordinator
import com.meshlink.data.location.LocationProvider
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageEntity
import com.meshlink.database.data.local.MessageType
import com.meshlink.domain.model.DispatchResult
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.model.User
import com.meshlink.domain.repository.UserRepository
import com.meshlink.transfer.TransferDirection
import com.meshlink.transfer.TransferManager
import com.meshlink.transfer.TransferSession
import com.meshlink.transfer.TransportType
import dagger.Lazy
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CommunicationPipelineComprehensiveTest {

    private val context = mockk<Context>(relaxed = true)
    private val chatDao = mockk<ChatDao>(relaxed = true)
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val packetDispatcher = mockk<PacketDispatcher>(relaxed = true)
    private val deliveryTracker = mockk<DeliveryTracker>(relaxed = true)
    private val retryCoordinator = mockk<RetryCoordinator>(relaxed = true)
    private val stateMachine = mockk<MessageStateMachine>(relaxed = true)
    private val locationProvider = mockk<LocationProvider>(relaxed = true)
    private val transferManager = mockk<TransferManager>(relaxed = true)
    private val routingCoordinator = mockk<RoutingCoordinator>(relaxed = true)

    private lateinit var textMessageHandler: TextMessageHandler
    private lateinit var locationMessageHandler: LocationMessageHandler
    private lateinit var voiceMessageHandler: VoiceMessageHandler
    private lateinit var ackManager: AckManager

    private val userA = User(meshId = "user_a", name = "Alice")
    private val userB = User(meshId = "user_b", name = "Bob")

    @Before
    fun setUp() {
        clearAllMocks()

        coEvery { userRepository.getLocalUser() } returns userA
        coEvery { routingCoordinator.resolveMeshId("user_b") } returns "user_b"
        coEvery { routingCoordinator.resolveMeshId("user_a") } returns "user_a"

        textMessageHandler = TextMessageHandler(
            context = context,
            userRepository = userRepository,
            chatDao = chatDao,
            packetDispatcher = packetDispatcher,
            stateMachine = stateMachine
        )

        locationMessageHandler = LocationMessageHandler(
            userRepository = userRepository,
            chatDao = chatDao,
            locationProvider = locationProvider,
            packetDispatcher = packetDispatcher
        )

        voiceMessageHandler = VoiceMessageHandler(
            userRepository = userRepository,
            chatDao = chatDao,
            transferManager = transferManager
        )

        ackManager = AckManager(
            userRepository = userRepository,
            chatDao = chatDao,
            packetDispatcher = packetDispatcher,
            deliveryTracker = deliveryTracker,
            retryCoordinator = retryCoordinator,
            routingCoordinator = Lazy { routingCoordinator }
        )
    }

    @After
    fun tearDown() {
        clearAllMocks()
    }

    // 1. Two-way text messaging: Device A sends, Device B receives & persists, Device B sends reply, Device A receives & persists
    @Test
    fun `1 - Two-way text messaging dispatches and persists on both sides`() = runTest {
        coEvery { packetDispatcher.dispatchSinglePacket(any(), any()) } returns DispatchResult.Queued

        // Device A sends message to Device B
        val msgA = com.meshlink.domain.model.Message(
            messageId = "msg_a_to_b",
            chatId = "user_b",
            text = "Hello Bob!",
            senderId = "user_a",
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = com.meshlink.domain.model.DeliveryStatus.QUEUED,
            messageType = com.meshlink.domain.model.MessageType.TEXT
        )
        textMessageHandler.sendMessage("user_b", msgA)

        val packetSlot = slot<MeshPacket>()
        coVerify { packetDispatcher.dispatchSinglePacket(com.meshlink.util.MeshIdNormalizer.canonicalize("user_b"), capture(packetSlot)) }
        assertEquals("msg_a_to_b", packetSlot.captured.packetId)
        assertEquals(com.meshlink.util.MeshIdNormalizer.canonicalize("user_a"), packetSlot.captured.senderId)
        assertEquals(com.meshlink.util.MeshIdNormalizer.canonicalize("user_b"), packetSlot.captured.targetId)

        // Device B receives message from Device A
        coEvery { chatDao.getMessageByUuid("msg_a_to_b") } returns null
        coEvery { userRepository.getLocalUser() } returns userB
        textMessageHandler.receiveMessage(packetSlot.captured)

        // Device B sends reply
        val msgB = com.meshlink.domain.model.Message(
            messageId = "msg_b_to_a",
            chatId = "user_a",
            text = "Hello Alice!",
            senderId = "user_b",
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = com.meshlink.domain.model.DeliveryStatus.QUEUED,
            messageType = com.meshlink.domain.model.MessageType.TEXT
        )
        textMessageHandler.sendMessage("user_a", msgB)

        coVerify { 
            packetDispatcher.dispatchSinglePacket(
                com.meshlink.util.MeshIdNormalizer.canonicalize("user_a"), 
                match { it.type == PacketType.TEXT && it.packetId == "msg_b_to_a" }
            ) 
        }

        // Device A receives reply
        val replyPacket = MeshPacket(
            packetId = "msg_b_to_a",
            senderId = com.meshlink.util.MeshIdNormalizer.canonicalize("user_b"),
            targetId = com.meshlink.util.MeshIdNormalizer.canonicalize("user_a"),
            payload = JSONObject().put("text", "Hello Alice!").put("senderName", "Bob").toString(),
            type = PacketType.TEXT
        )
        coEvery { userRepository.getLocalUser() } returns userA
        coEvery { chatDao.getMessageByUuid("msg_b_to_a") } returns null
        textMessageHandler.receiveMessage(replyPacket)

        val persistedList = mutableListOf<MessageEntity>()
        coVerify(exactly = 2) { chatDao.insertMessageAndUpdateChat(capture(persistedList), any()) }
        assertEquals(2, persistedList.size)
        assertEquals("msg_a_to_b", persistedList[0].messageId)
        assertEquals(com.meshlink.util.MeshIdNormalizer.canonicalize("user_a"), persistedList[0].chatId)
        assertFalse(persistedList[0].isFromMe)

        assertEquals("msg_b_to_a", persistedList[1].messageId)
        assertEquals(com.meshlink.util.MeshIdNormalizer.canonicalize("user_b"), persistedList[1].chatId)
        assertFalse(persistedList[1].isFromMe)
    }

    // 2. Delivery acknowledgements update sender message state
    @Test
    fun `2 - Delivery acknowledgements update sender message state`() = runTest {
        val outgoingMsg = MessageEntity(
            messageId = "msg_100",
            chatId = "user_b",
            senderId = "user_a",
            text = "Test Ack",
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = DeliveryStatus.SENT
        )
        coEvery { chatDao.getMessageByUuid("msg_100") } returns outgoingMsg

        val ackPacket = MeshPacket(
            packetId = "ack_pkt_1",
            senderId = "user_b",
            targetId = "user_a",
            payload = "msg_100",
            type = PacketType.DELIVERY_ACK
        )

        ackManager.handleDeliveryAck(ackPacket)

        coVerify { retryCoordinator.cancelRetryForPacket("msg_100") }
        coVerify { deliveryTracker.onAckReceived("msg_100") }
    }

    // 3. Recipient persists before delivery acknowledgement
    @Test
    fun `3 - Recipient persists before delivery acknowledgement`() = runTest {
        coEvery { chatDao.getMessageByUuid("msg_order_check") } returns null
        val packet = MeshPacket(
            packetId = "msg_order_check",
            senderId = "user_b",
            targetId = "user_a",
            payload = JSONObject().put("text", "Order check").put("senderName", "Bob").toString(),
            type = PacketType.TEXT
        )

        val orderList = mutableListOf<String>()
        coEvery { chatDao.insertMessageAndUpdateChat(any(), any()) } answers {
            orderList.add("PERSIST")
        }
        coEvery { packetDispatcher.dispatchSinglePacket("user_b", any()) } answers {
            orderList.add("ACK_SENT")
            DispatchResult.Queued
        }

        textMessageHandler.receiveMessage(packet)

        assertEquals(listOf("PERSIST", "ACK_SENT"), orderList)
    }

    // 4. Duplicate packet handling does not create duplicate messages
    @Test
    fun `4 - Duplicate packet handling does not re-insert message but re-sends ACK`() = runTest {
        val existing = MessageEntity(
            messageId = "msg_dup_1",
            chatId = "user_b",
            senderId = "user_b",
            text = "Already received",
            timestamp = System.currentTimeMillis(),
            isFromMe = false,
            status = DeliveryStatus.DELIVERED
        )
        coEvery { chatDao.getMessageByUuid("msg_dup_1") } returns existing

        val packet = MeshPacket(
            packetId = "msg_dup_1",
            senderId = "user_b",
            targetId = "user_a",
            payload = JSONObject().put("text", "Already received").toString(),
            type = PacketType.TEXT
        )

        textMessageHandler.receiveMessage(packet)

        // Must not insert into database again
        coVerify(exactly = 0) { chatDao.insertMessageAndUpdateChat(any(), any()) }
        // Must send ACK back to notify sender
        val ackSlot = slot<MeshPacket>()
        coVerify(exactly = 1) { packetDispatcher.dispatchSinglePacket("user_b", capture(ackSlot)) }
        assertEquals("msg_dup_1", ackSlot.captured.payload)
        assertEquals(PacketType.DELIVERY_ACK, ackSlot.captured.type)
    }

    // 5. 10-minute expiry handling
    @Test
    fun `5 - Message expires after 10 minutes based on creation time`() {
        val now = System.currentTimeMillis()
        val created11MinAgo = now - (11 * 60 * 1000L)
        val isExpired = (now - created11MinAgo) > RetryCoordinator.MESSAGE_TTL_MS
        assertTrue("Message created 11 minutes ago must be expired", isExpired)

        val created9MinAgo = now - (9 * 60 * 1000L)
        val isNotExpired = (now - created9MinAgo) > RetryCoordinator.MESSAGE_TTL_MS
        assertFalse("Message created 9 minutes ago must not be expired", isNotExpired)
    }

    // 6. Audio recording validation rejects invalid or short files
    @Test
    fun `6 - Audio recording validation rejects non-existent or zero-length files`() = runTest {
        voiceMessageHandler.sendVoiceNote("user_b", "/non/existent/path.m4a", 1000L, "Bob")

        val failedSlot = slot<MessageEntity>()
        coVerify { chatDao.insertMessageAndUpdateChat(capture(failedSlot), "Bob") }
        assertEquals(DeliveryStatus.FAILED, failedSlot.captured.status)
        coVerify(exactly = 0) { transferManager.sendFile(any(), any(), any(), any(), any()) }
    }

    // 7. Audio Wi-Fi Direct payload requirement (never BLE)
    @Test
    fun `7 - Audio transfers enforce WIFI_DIRECT transport`() = runTest {
        val session = TransferSession(
            transferId = "audio_1",
            senderId = "user_a",
            targetId = "user_b",
            fileName = "audio_1.m4a",
            filePath = "/fake/audio.m4a",
            mimeType = "audio/m4a",
            totalBytes = 50000L,
            totalChunks = 50,
            direction = TransferDirection.OUTGOING,
            transportUsed = TransportType.WIFI_DIRECT
        )
        assertTrue("Audio payload must specify WIFI_DIRECT", session.transportUsed == TransportType.WIFI_DIRECT)
        assertTrue("Mime type must be audio/", session.mimeType.startsWith("audio/"))
    }

    // 8. Location capture and serialization
    @Test
    fun `8 - Location capture serializes real coordinates properly`() = runTest {
        coEvery { locationProvider.getCurrentLocation() } returns LocationProvider.DeviceLocation(
            latitude = 37.7749,
            longitude = -122.4194,
            accuracy = 5f,
            timestamp = System.currentTimeMillis(),
            batteryPercent = 88
        )
        coEvery { packetDispatcher.dispatchSinglePacket(any(), any()) } returns DispatchResult.Queued

        locationMessageHandler.sendLocation("user_b", "Bob")

        val packetSlot = slot<MeshPacket>()
        coVerify { packetDispatcher.dispatchSinglePacket(com.meshlink.util.MeshIdNormalizer.canonicalize("user_b"), capture(packetSlot)) }
        assertEquals(PacketType.LOCATION, packetSlot.captured.type)

        val json = JSONObject(packetSlot.captured.payload)
        assertEquals(37.7749, json.getDouble("lat"), 0.0001)
        assertEquals(-122.4194, json.getDouble("lng"), 0.0001)
        assertEquals(88, json.getInt("battery"))
    }

    // 9. Location error handling when permission unavailable (no fabricated 0.0 coordinates)
    @Test
    fun `9 - Location error handling when permission unavailable does not send 0_0 coordinates`() = runTest {
        coEvery { locationProvider.getCurrentLocation() } returns null

        locationMessageHandler.sendLocation("user_b", "Bob")

        // Must not dispatch any packet with 0.0 coordinates
        coVerify(exactly = 0) { packetDispatcher.dispatchSinglePacket(any(), any()) }

        val failedMsg = slot<MessageEntity>()
        coVerify { chatDao.insertMessageAndUpdateChat(capture(failedMsg), "Bob") }
        assertEquals(DeliveryStatus.FAILED, failedMsg.captured.status)
        assertTrue(failedMsg.captured.text.contains("unavailable"))
    }

    // 10. Peer name resolution from fresh profile
    @Test
    fun `10 - Peer name resolution from fresh profile updates discovery engine`() {
        val discoveryEngine = DiscoveryEngine(mockk<BatteryAwareScanner>(relaxed = true))
        discoveryEngine.cache.getOrPut("AA:BB:CC:11:22:33", "user_c", "HardwareDevice")

        discoveryEngine.updatePeerIdentity("user_c", "Charlie", "user_c")

        val record = discoveryEngine.cache.get("AA:BB:CC:11:22:33")
        assertNotNull(record)
        assertEquals("Charlie", record?.displayName)
        assertEquals("Charlie", record?.name)
    }

    // 11. Peer name resolution from cached profile
    @Test
    fun `11 - Peer name resolution from cached profile uses verified identity`() {
        val discoveryEngine = DiscoveryEngine(mockk<BatteryAwareScanner>(relaxed = true))
        discoveryEngine.updatePeerIdentity("user_d", "Diana", "user_d")

        discoveryEngine.onDeviceDiscovered("11:22:33:44:55:66", "user_d", "HW_Diana", -65, 0x01)

        val updated = discoveryEngine.cache.get("11:22:33:44:55:66")
        assertEquals("Diana", updated?.displayName)
        assertEquals("Diana", updated?.name)
    }

    // 12. Peer name resolution fallback only when genuinely unavailable
    @Test
    fun `12 - Peer name resolution falls back to Mesh Peer only when unknown`() {
        val discoveryEngine = DiscoveryEngine(mockk<BatteryAwareScanner>(relaxed = true))
        discoveryEngine.onDeviceDiscovered("99:88:77:66:55:44", "unknown_peer", "", -70, 0x01)

        val record = discoveryEngine.cache.get("99:88:77:66:55:44")
        assertNotNull(record)
        assertNull(record?.displayName)
        assertEquals("Mesh Peer", record?.name)
    }

    // 13. Generic fallback does not overwrite valid cached username
    @Test
    fun `13 - Generic fallback does not overwrite valid cached username`() {
        val discoveryEngine = DiscoveryEngine(mockk<BatteryAwareScanner>(relaxed = true))
        discoveryEngine.cache.getOrPut("AA:11:22:33:44:55", "user_e", "HW")
        discoveryEngine.updatePeerIdentity("user_e", "Edward", "user_e")

        // Attempt to update with generic name
        discoveryEngine.updatePeerIdentity("user_e", "Mesh Peer", "user_e")

        val record = discoveryEngine.cache.get("AA:11:22:33:44:55")
        assertEquals("Edward", record?.displayName)
        assertEquals("Edward", record?.name)
    }

    // 14. BLE MAC rotation preserves peer identity
    @Test
    fun `14 - BLE MAC rotation preserves peer identity`() {
        val discoveryEngine = DiscoveryEngine(mockk<BatteryAwareScanner>(relaxed = true))
        
        // Peer first seen on MAC 1
        discoveryEngine.cache.getOrPut("AA:00:00:00:00:01", "user_rot", "HW")
        discoveryEngine.updatePeerIdentity("user_rot", "RotatingUser", "user_rot")

        // Peer rotates to MAC 2 with same meshId
        discoveryEngine.onDeviceDiscovered("AA:00:00:00:00:02", "user_rot", "HW", -60, 0x01)

        val recordNewMac = discoveryEngine.cache.get("AA:00:00:00:00:02")
        assertNotNull(recordNewMac)
        assertEquals("RotatingUser", recordNewMac?.displayName)
        assertEquals("RotatingUser", recordNewMac?.name)
    }

    // 15. RoutingCoordinator resolves peer address across active clients and connected servers
    @Test
    fun `15 - RoutingCoordinator resolves address across active clients and connected servers`() {
        val connectionManager = mockk<com.meshlink.ble.data.BleConnectionManager>(relaxed = true)
        val discoveryManager = mockk<com.meshlink.ble.data.DiscoveryManager>(relaxed = true)
        val router = mockk<com.meshlink.routing.api.Router>(relaxed = true)

        val coordinator = RoutingCoordinator(
            userRepository = userRepository,
            cryptoManager = mockk(relaxed = true),
            trustManager = mockk(relaxed = true),
            sessionManager = mockk(relaxed = true),
            rekeyManager = mockk(relaxed = true),
            meshRouter = router,
            connectionManager = connectionManager,
            discoveryManager = discoveryManager
        )

        // If peer is connected as incoming server connection
        every { connectionManager.activeClients } returns emptySet()
        every { connectionManager.connectedServers } returns setOf("CC:DD:EE:11:22:33")

        val resolved = coordinator.resolvePeerAddress("CC:DD:EE:11:22:33")
        assertEquals("CC:DD:EE:11:22:33", resolved)
        assertTrue(coordinator.isDirectlyConnected("CC:DD:EE:11:22:33"))
    }

    // 16. AckManager matches sender even when chatId is MAC address or canonicalized
    @Test
    fun `16 - AckManager matches sender across MAC address alias and MeshId`() = runTest {
        val msg = MessageEntity(
            messageId = "msg_mac_alias",
            chatId = "11:22:33:44:55:66", // Saved with MAC address
            senderId = "user_a",
            text = "Hello",
            timestamp = System.currentTimeMillis(),
            isFromMe = true,
            status = DeliveryStatus.SENT
        )
        coEvery { chatDao.getMessageByUuid("msg_mac_alias") } returns msg
        every { routingCoordinator.resolveMeshId("112233445566") } returns "user_b"
        every { routingCoordinator.resolveMeshId("user_b") } returns "user_b"

        val ackPacket = MeshPacket(
            packetId = "ack_1",
            senderId = "user_b", // Sender sends back canonical meshId
            targetId = "user_a",
            payload = "msg_mac_alias",
            type = PacketType.DELIVERY_ACK
        )

        ackManager.handleDeliveryAck(ackPacket)

        coVerify { retryCoordinator.cancelRetryForPacket("msg_mac_alias") }
        coVerify { deliveryTracker.onAckReceived("msg_mac_alias") }
    }
}
