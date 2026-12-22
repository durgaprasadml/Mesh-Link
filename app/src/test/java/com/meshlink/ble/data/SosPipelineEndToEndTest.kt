package com.meshlink.ble.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.meshlink.ble.data.handlers.BroadcastHandler
import com.meshlink.database.data.local.ChatDao
import com.meshlink.database.data.local.DeliveryStatus
import com.meshlink.database.data.local.MessageEntity
import com.meshlink.database.data.local.MessageType
import com.meshlink.database.data.local.UserDao
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketType
import com.meshlink.domain.repository.UserRepository
import com.meshlink.routing.api.Router
import com.meshlink.security.data.MeshCryptoManager
import com.meshlink.ui.components.chat.resolveSosSenderVerification
import com.meshlink.util.NotificationHelper
import io.mockk.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class SosPipelineEndToEndTest {

    private lateinit var context: Context
    private val userRepository = mockk<UserRepository>(relaxed = true)
    private val chatDao = mockk<ChatDao>(relaxed = true)
    private val userDao = mockk<UserDao>(relaxed = true)
    private val locationProvider = mockk<com.meshlink.data.location.LocationProvider>(relaxed = true)
    private val router = mockk<Router>(relaxed = true)
    private val cryptoManager = mockk<MeshCryptoManager>(relaxed = true)
    private val wifiDirectManager = mockk<com.meshlink.wifi.manager.WifiDirectManager>(relaxed = true)

    private lateinit var broadcastHandler: BroadcastHandler

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext<Context>()
        mockkObject(NotificationHelper)
        every { NotificationHelper.showMessageNotification(any(), any(), any(), any()) } just Runs
        every { NotificationHelper.showSosNotification(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns true

        broadcastHandler = BroadcastHandler(
            context = context,
            userRepository = userRepository,
            chatDao = chatDao,
            userDao = userDao,
            locationProvider = locationProvider,
            router = router,
            cryptoManager = cryptoManager,
            wifiDirectManagerProvider = { wifiDirectManager }
        )
    }

    @After
    fun tearDown() {
        unmockkObject(NotificationHelper)
    }

    @Test
    fun `deriveSosIdHex generates consistent 16-hex-char ID matching announcement`() {
        val fullUuid = UUID.randomUUID().toString()
        val derivedHex = SosAnnouncement.deriveSosIdHex(fullUuid)

        assertEquals(16, derivedHex.length)
        assertTrue(derivedHex.matches(Regex("^[0-9a-f]{16}$")))

        // Consistent across calls
        assertEquals(derivedHex, SosAnnouncement.deriveSosIdHex(fullUuid))

        // Matches SosAnnouncement.create() output
        val announcement = SosAnnouncement.create("PEER1", fullUuid)
        assertEquals(derivedHex, announcement.sosIdHex)
    }

    @Test
    fun `verified peer receives SOS announcement without Unverified Sender warning`() = runTest {
        val senderId = "ALICE123"
        val fullSosId = UUID.randomUUID().toString()
        val announcement = SosAnnouncement.create(senderId, fullSosId)

        coEvery { chatDao.getMessageByUuid(any()) } returns null
        coEvery { userRepository.getUserDisplayName(any()) } returns "Alice"
        coEvery { userRepository.isPeerCryptographicallyVerified(any()) } returns true

        val slotMsg = slot<MessageEntity>()
        coEvery { chatDao.insertMessageAndUpdateChat(capture(slotMsg), any()) } just Runs

        broadcastHandler.receiveSosAnnouncement(announcement)

        assertEquals(announcement.sosIdHex, slotMsg.captured.messageId)
        assertFalse(
            "Verified peer must not have '(Unverified Sender)' in alert text",
            slotMsg.captured.text.contains("Unverified Sender")
        )
        assertTrue(slotMsg.captured.text.contains("🚨 SOS EMERGENCY from Alice"))
    }

    @Test
    fun `unverified peer receives SOS announcement with Unverified Sender warning`() = runTest {
        val senderId = "UNKNOWN1"
        val fullSosId = UUID.randomUUID().toString()
        val announcement = SosAnnouncement.create(senderId, fullSosId)

        coEvery { chatDao.getMessageByUuid(any()) } returns null
        coEvery { userRepository.getUserDisplayName(any()) } returns "Unknown"
        coEvery { userRepository.isPeerCryptographicallyVerified(any()) } returns false

        val slotMsg = slot<MessageEntity>()
        coEvery { chatDao.insertMessageAndUpdateChat(capture(slotMsg), any()) } just Runs

        broadcastHandler.receiveSosAnnouncement(announcement)

        assertTrue(
            "Unverified peer must have '(Unverified Sender)' in alert text",
            slotMsg.captured.text.contains("Unverified Sender")
        )
    }

    @Test
    fun `resolveSosSenderVerification honors authoritative trust state`() {
        val mockMsg = com.meshlink.domain.model.Message(
            messageId = "msg_001",
            chatId = "peer_001",
            senderId = "peer_001",
            text = "🚨 SOS EMERGENCY from Alice",
            timestamp = System.currentTimeMillis(),
            isFromMe = false,
            status = com.meshlink.domain.model.DeliveryStatus.DELIVERED,
            messageType = com.meshlink.domain.model.MessageType.SOS
        )

        // When isSenderVerified is explicitly true: must return true
        assertTrue(resolveSosSenderVerification(mockMsg, isSenderVerified = true))

        // When isSenderVerified is explicitly false: must return false
        assertFalse(resolveSosSenderVerification(mockMsg, isSenderVerified = false))

        // When message is from me: always verified
        val myMsg = mockMsg.copy(isFromMe = true)
        assertTrue(resolveSosSenderVerification(myMsg, isSenderVerified = false))
    }

    @Test
    fun `stage A announcement and stage B full package with custom message correlate cleanly`() = runTest {
        val senderId = "ALICE123"
        val fullSosId = UUID.randomUUID().toString()
        val announcement = SosAnnouncement.create(senderId, fullSosId)

        coEvery { chatDao.getMessageByUuid(any()) } returns null
        coEvery { userRepository.getUserDisplayName(any()) } returns "Alice"
        coEvery { userRepository.isPeerCryptographicallyVerified(any()) } returns true

        // 1. Stage A arrives
        val slotStageA = slot<MessageEntity>()
        coEvery { chatDao.insertMessageAndUpdateChat(capture(slotStageA), any()) } just Runs

        broadcastHandler.receiveSosAnnouncement(announcement)
        val stageAMsg = slotStageA.captured
        assertEquals(announcement.sosIdHex, stageAMsg.messageId)
        assertNull(stageAMsg.latitude)

        // 2. Stage B arrives with full coordinates, battery, and custom emergency message
        coEvery { chatDao.getMessageByUuid(fullSosId) } returns null
        coEvery { chatDao.getMessageByUuid(announcement.sosIdHex) } returns stageAMsg
        coEvery { chatDao.deleteMessage(announcement.sosIdHex) } just Runs

        val slotStageB = slot<MessageEntity>()
        coEvery { chatDao.insertMessageAndUpdateChat(capture(slotStageB), any()) } just Runs

        val now = System.currentTimeMillis()
        val jsonPayload = JSONObject().apply {
            put("sosEventId", fullSosId)
            put("lat", 37.7749)
            put("lng", -122.4194)
            put("battery", 88)
            put("timestamp", now)
            put("senderName", "Alice")
            put("message", "Need immediate medical help at gate 4")
        }.toString()

        val fullPacket = MeshPacket(
            packetId = fullSosId,
            senderId = senderId,
            targetId = "BROADCAST",
            payload = jsonPayload,
            type = PacketType.SOS,
            ttl = 1
        )

        broadcastHandler.receiveSosMessage(fullPacket)

        // Verify stage A placeholder was upgraded to full message with fullSosId
        coVerify(exactly = 1) { chatDao.deleteMessage(announcement.sosIdHex) }
        val finalMsg = slotStageB.captured
        assertEquals(fullSosId, finalMsg.messageId)
        assertEquals(37.7749, finalMsg.latitude ?: 0.0, 0.0001)
        assertEquals(-122.4194, finalMsg.longitude ?: 0.0, 0.0001)
        assertEquals(88, finalMsg.batteryPercent)
        assertTrue(finalMsg.text.contains("Need immediate medical help at gate 4"))
        assertFalse(finalMsg.text.contains("Unverified Sender"))
    }
}
