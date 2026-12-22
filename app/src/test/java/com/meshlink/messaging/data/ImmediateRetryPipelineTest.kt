package com.meshlink.messaging.data

import com.meshlink.ble.data.gatt.GattWriteQueueImpl
import com.meshlink.ble.data.gatt.PendingClientWrite
import com.meshlink.common.recovery.RetryCoordinator
import com.meshlink.domain.model.MeshPacket
import com.meshlink.domain.model.PacketPriority
import com.meshlink.domain.model.PacketType
import com.meshlink.routing.api.PacketFailed
import com.meshlink.routing.api.PacketStatusEvent
import com.meshlink.routing.api.PacketTransmitted
import com.meshlink.routing.api.Router
import com.meshlink.routing.engine.QueueOptimizer
import io.mockk.clearAllMocks
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ImmediateRetryPipelineTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private val router = mockk<Router>(relaxed = true)
    private val stateMachine = mockk<MessageStateMachine>(relaxed = true)
    private val retryCoordinator = mockk<RetryCoordinator>(relaxed = true)
    private val packetEventsFlow = MutableSharedFlow<PacketStatusEvent>()

    private lateinit var deliveryTracker: DeliveryTracker

    @Before
    fun setUp() {
        every { router.packetEvents } returns packetEventsFlow

        deliveryTracker = DeliveryTracker(
            router = router,
            stateMachine = stateMachine,
            applicationScope = testScope.backgroundScope,
            retryCoordinatorProvider = { retryCoordinator }
        )
    }

    @After
    fun tearDown() {
        clearAllMocks()
    }

    @Test
    fun `QueueOptimizer prioritizes SOS over ACKs over Text over Media Chunks`() {
        val queueOptimizer = QueueOptimizer()

        val chunkPacket = MeshPacket(
            packetId = "chunk_1",
            senderId = "alice",
            targetId = "bob",
            payload = "chunk_data",
            type = PacketType.MEDIA_CHUNK,
            priority = PacketPriority.LOW
        )

        val textPacket = MeshPacket(
            packetId = "text_1",
            senderId = "alice",
            targetId = "bob",
            payload = "Hello",
            type = PacketType.TEXT,
            priority = PacketPriority.HIGH
        )

        val ackPacket = MeshPacket(
            packetId = "ack_1",
            senderId = "alice",
            targetId = "bob",
            payload = "ack_payload",
            type = PacketType.DELIVERY_ACK,
            priority = PacketPriority.VERY_HIGH
        )

        val sosPacket = MeshPacket(
            packetId = "sos_1",
            senderId = "alice",
            targetId = "bob",
            payload = "SOS",
            type = PacketType.SOS,
            priority = PacketPriority.CRITICAL
        )

        queueOptimizer.enqueue(chunkPacket)
        queueOptimizer.enqueue(textPacket)
        queueOptimizer.enqueue(ackPacket)
        queueOptimizer.enqueue(sosPacket)

        val p1 = queueOptimizer.dequeue()
        val p2 = queueOptimizer.dequeue()
        val p3 = queueOptimizer.dequeue()
        val p4 = queueOptimizer.dequeue()

        assertEquals("sos_1", p1?.packetId)
        assertEquals("ack_1", p2?.packetId)
        assertEquals("text_1", p3?.packetId)
        assertEquals("chunk_1", p4?.packetId)
    }

    @Test
    fun `GattWriteQueue dequeues high priority writes ahead of lower priority writes`() {
        val queue = GattWriteQueueImpl()
        val address = "00:11:22:33:44:55"

        val bulkWrite = PendingClientWrite(
            address = address,
            bytes = byteArrayOf(1, 2, 3),
            priority = 0
        )

        val ackWrite = PendingClientWrite(
            address = address,
            bytes = byteArrayOf(4, 5),
            priority = 4
        )

        val textWrite = PendingClientWrite(
            address = address,
            bytes = byteArrayOf(6, 7),
            priority = 3
        )

        queue.enqueue(bulkWrite)
        queue.enqueue(textWrite)
        queue.enqueue(ackWrite)

        val firstOut = queue.dequeueReady(System.currentTimeMillis()) { true }
        val secondOut = queue.dequeueReady(System.currentTimeMillis()) { true }
        val thirdOut = queue.dequeueReady(System.currentTimeMillis()) { true }

        assertNotNull(firstOut)
        assertNotNull(secondOut)
        assertNotNull(thirdOut)

        assertEquals(4, firstOut?.priority)
        assertEquals(3, secondOut?.priority)
        assertEquals(0, thirdOut?.priority)
    }

    @Test
    fun `DeliveryTracker triggers immediate retry on PacketFailed`() = testScope.runTest {
        packetEventsFlow.emit(PacketFailed("pkt_fail_1", Exception("Transport connection lost")))
        testScheduler.advanceUntilIdle()

        verify(exactly = 1) { retryCoordinator.triggerImmediateRetryForPacket("pkt_fail_1") }
    }

    @Test
    fun `DeliveryTracker ACK timeout triggers immediate retry at exactly 8 seconds`() = testScope.runTest {
        packetEventsFlow.emit(PacketTransmitted("pkt_timeout_1"))
        testScheduler.advanceUntilIdle()

        // Before 8 seconds timeout, immediate retry should not be triggered
        testScheduler.advanceTimeBy(7900)
        verify(exactly = 0) { retryCoordinator.triggerImmediateRetryForPacket("pkt_timeout_1") }

        // At 8 seconds (DELIVERY_TIMEOUT_MS = 8000L), immediate retry must be triggered
        testScheduler.advanceTimeBy(200)
        testScheduler.advanceUntilIdle()
        verify(exactly = 1) { retryCoordinator.triggerImmediateRetryForPacket("pkt_timeout_1") }
    }
}
