package com.meshlink.ble.data

import android.annotation.SuppressLint
import android.bluetooth.*
import android.content.Context
import android.os.Build
import com.meshlink.common.logger.MeshLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.meshlink.di.ApplicationScope
import com.meshlink.ble.data.gatt.GattConnectionManager
import com.meshlink.ble.data.gatt.MtuNegotiationManager
import com.meshlink.ble.data.gatt.GattWriteQueue
import com.meshlink.ble.data.gatt.GattNotificationManager
import com.meshlink.ble.data.gatt.ServiceDiscoveryManager
import com.meshlink.ble.data.gatt.PacketFragmenter
import com.meshlink.ble.data.gatt.PacketReassembler
import com.meshlink.ble.data.gatt.PendingClientWrite
import com.meshlink.common.config.BleConfig
import com.meshlink.common.pool.BufferPool
import com.meshlink.core.permissions.BluetoothPermissionChecker
import java.util.*
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Orchestrates BLE GATT operations by delegating to specialized managers.
 *
 * Responsibility: Handles Android BLE framework callbacks and routes them to dedicated managers.
 * Thread Ownership: Delegates to appropriate scopes (applicationScope).
 * Lifecycle Ownership: Application scoped.
 * Dependencies: GattConnectionManager, MtuNegotiationManager, GattWriteQueue,
 *               GattNotificationManager, ServiceDiscoveryManager, PacketFragmenter, PacketReassembler.
 */
@Singleton
class BleGattManager @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope,
    private val connectionManager: GattConnectionManager,
    private val mtuManager: MtuNegotiationManager,
    private val writeQueue: GattWriteQueue,
    private val notificationManager: GattNotificationManager,
    private val discoveryManager: ServiceDiscoveryManager,
    private val fragmenter: PacketFragmenter,
    private val reassembler: PacketReassembler,
    private val appMessageQueue: com.meshlink.ble.data.gatt.ApplicationMessageQueue,
    private val permissionChecker: BluetoothPermissionChecker
) {
    private val mutex = Mutex()
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private var gattServer: BluetoothGattServer? = null

    private val mtuTimeoutJobs = ConcurrentHashMap<String, Job>()

    enum class BleConnectionState {
        DISCONNECTED, CONNECTING, CONNECTED, WAITING_FOR_MTU, MTU_NEGOTIATED, SERVICES_DISCOVERED, READY
    }

    sealed class GattEvent {
        data class Connected(val address: String) : GattEvent()
        data class Disconnected(val address: String) : GattEvent()
        data class MtuChanged(val address: String, val mtu: Int) : GattEvent()
        data class ServicesDiscovered(val address: String) : GattEvent()
        data class Ready(val address: String) : GattEvent()
        data class QueueEmpty(val address: String) : GattEvent()
        data class WriteFailed(val address: String, val status: Int) : GattEvent()
    }

    private val _gattEvents = MutableSharedFlow<GattEvent>(extraBufferCapacity = 100)
    val gattEvents: SharedFlow<GattEvent> = _gattEvents.asSharedFlow()

    private val _incomingMessages = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 50)
    val incomingMessages: SharedFlow<Pair<String, String>> = _incomingMessages.asSharedFlow()

    // Delegated properties to maintain compatibility
    val connectedServers: Map<String, BluetoothDevice> get() = connectionManager.connectedServers
    val activeClients: Map<String, BluetoothGatt> get() = connectionManager.activeClients
    val deviceStates: Map<String, BleConnectionState> get() = connectionManager.deviceStates

    fun getGattServer(): BluetoothGattServer? = gattServer

    /**
     * Invoked when a remote central connects to (`true`) or disconnects from (`false`) our GATT
     * server. Wired to [BleAdvertiserManager.onPeripheralLinkChanged] so the connectable
     * advertisement is re-armed if the platform consumed it for the inbound link.
     */
    @Volatile
    var onPeripheralLinkChanged: ((connected: Boolean) -> Unit)? = null

    private fun notifyPeripheralLinkChanged(connected: Boolean) {
        try {
            onPeripheralLinkChanged?.invoke(connected)
        } catch (e: Exception) {
            MeshLogger.w("BleGatt", "onPeripheralLinkChanged listener failed: ${e.message}")
        }
    }

    fun startServer() {
        if (!permissionChecker.hasRequiredPermissions(context)) {
            MeshLogger.w("BleGatt", "Missing permissions for starting GATT server")
            return
        }
        if (gattServer != null) return
        try {
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val newGattServer = bluetoothManager.openGattServer(context, serverCallback)
            gattServer = newGattServer
            val service = BluetoothGattService(BleConstants.MESH_SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY)
            
            val msgChar = BluetoothGattCharacteristic(
                BleConstants.MSG_CHAR_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                BluetoothGattCharacteristic.PERMISSION_READ or BluetoothGattCharacteristic.PERMISSION_WRITE
            )
            val cccd = BluetoothGattDescriptor(
                UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"),
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
            )
            msgChar.addDescriptor(cccd)
            service.addCharacteristic(msgChar)
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val ignored = gattServer?.addService(service)
            MeshLogger.d("BleGatt", "GATT Server started")
        } catch (e: SecurityException) {
            MeshLogger.e("BleGatt", "SecurityException starting GATT server", e)
        } catch (e: Exception) {
            MeshLogger.e("BleGatt", "Exception starting GATT server: ${e.message}", e)
        }
    }

    fun stopServer() {
        if (permissionChecker.hasRequiredPermissions(context)) {
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val ignoredClose = gattServer?.close()
        }
        gattServer = null
        
        connectionManager.activeClients.values.forEach { 
            if (permissionChecker.hasRequiredPermissions(context)) {
                @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                val ignoredDisconnect = it.disconnect()
                @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                val ignoredClientClose = it.close() 
            }
        }
        
        connectionManager.clear()
        mtuManager.clear()
        writeQueue.clear()
        appMessageQueue.clear()
        reassembler.clearAll()
        for (job in mtuTimeoutJobs.values) {
            job.cancel()
        }
        mtuTimeoutJobs.clear()
    }

    fun isQueueEmpty(address: String): Boolean {
        return !writeQueue.hasPendingForDevice(address) && !appMessageQueue.hasPendingForDevice(address)
    }

    fun connectToDevice(address: String) {
        if (!permissionChecker.hasRequiredPermissions(context)) {
            MeshLogger.w("BleGatt", "Missing permissions to connect to $address")
            return
        }
        if (connectionManager.getClient(address) != null) return
        try {
            val device = bluetoothManager.adapter.getRemoteDevice(address)
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val gatt = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                device.connectGatt(context, false, clientCallback, android.bluetooth.BluetoothDevice.TRANSPORT_LE)
            } else {
                device.connectGatt(context, false, clientCallback)
            }
            connectionManager.addActiveClient(address, gatt)
        } catch (e: SecurityException) {
            MeshLogger.e("BleGatt", "SecurityException connecting to $address", e)
        } catch (e: Exception) {
            MeshLogger.e("BleGatt", "Exception connecting to $address: ${e.message}", e)
        }
    }

    fun disconnectDevice(address: String) {
        if (!permissionChecker.hasRequiredPermissions(context)) {
            MeshLogger.w("BleGatt", "Missing permissions to disconnect from $address")
            return
        }
        connectionManager.getClient(address)?.let {
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val ignoredDisconnect = it.disconnect()
            @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
            val ignoredClose = it.close()
        }
        connectionManager.removeActiveClient(address)
    }

    fun broadcastPacket(jsonPacket: String, excludeAddress: String? = null, includeAddress: String? = null, priority: Int = 0): Boolean {
        val bytes = jsonPacket.toByteArray(Charsets.UTF_8)

        val matchesClient = includeAddress != null && connectionManager.activeClients.keys.any { it.equals(includeAddress, ignoreCase = true) }
        val matchesServer = includeAddress != null && connectionManager.connectedServers.keys.any { it.equals(includeAddress, ignoreCase = true) }
        val shouldDirectRoute = matchesClient || matchesServer

        var enqueuedCount = 0

        // Dispatch to Nodes we initiated connection to
        connectionManager.activeClients.forEach { (address, _) ->
            if (shouldDirectRoute) {
                if (address.equals(includeAddress, ignoreCase = true)) {
                    enqueueClientWrite(address, bytes, priority)
                    enqueuedCount++
                }
            } else if (excludeAddress == null || !address.equals(excludeAddress, ignoreCase = true)) {
                enqueueClientWrite(address, bytes, priority)
                enqueuedCount++
            }
        }
        
        // Dispatch to Nodes that connected to us
        val service = gattServer?.getService(BleConstants.MESH_SERVICE_UUID)
        val char = service?.getCharacteristic(BleConstants.MSG_CHAR_UUID)
        
        if (char != null) {
            connectionManager.connectedServers.forEach { (address, device) ->
                if (shouldDirectRoute) {
                    if (address.equals(includeAddress, ignoreCase = true)) {
                        sendFragmentedNotification(device, char, bytes, priority)
                        enqueuedCount++
                    }
                } else if (excludeAddress == null || !address.equals(excludeAddress, ignoreCase = true)) {
                    sendFragmentedNotification(device, char, bytes, priority)
                    enqueuedCount++
                }
            }
        }

        return enqueuedCount > 0
    }

    private fun sendFragmentedNotification(device: BluetoothDevice, char: BluetoothGattCharacteristic, data: ByteArray, priority: Int = 0) {
        applicationScope.launch {
            val mtu = mtuManager.getMtu(device.address)
            fragmenter.fragment(data, mtu) { fragment ->
                notificationManager.notifyCharacteristic(device, char, fragment, priority)
                BufferPool.returnBuffer(fragment)
            }
        }
    }

    private fun enqueueClientWrite(address: String, bytes: ByteArray, priority: Int = 0) {
        applicationScope.launch {
            mutex.withLock {
                val copy = bytes.copyOf()
                appMessageQueue.enqueue(com.meshlink.ble.data.gatt.PendingApplicationMessage(address, copy, priority))
                flushClientWriteQueueLocked()
            }
        }
    }

    private fun flushClientWriteQueue() {
        applicationScope.launch {
            mutex.withLock {
                flushClientWriteQueueLocked()
            }
        }
    }

    private suspend fun flushClientWriteQueueLocked() {
        val now = System.currentTimeMillis()
        
        // Pull and fragment from app queue for each ready device that has no pending writes in writeQueue
        val readyClients = connectionManager.activeClients.keys.filter { 
            connectionManager.getDeviceState(it) == BleConnectionState.READY 
        }
        for (address in readyClients) {
            if (!writeQueue.hasPendingForDevice(address) && appMessageQueue.hasPendingForDevice(address)) {
                val readyAppMessage = appMessageQueue.dequeueReady(address)
                if (readyAppMessage != null) {
                    val mtu = mtuManager.getMtu(readyAppMessage.address)
                    MeshLogger.d("BleGatt") { "Fragmenting message of size ${readyAppMessage.payload.size} for ${readyAppMessage.address} with MTU $mtu priority=${readyAppMessage.priority}" }
                    fragmenter.fragment(readyAppMessage.payload, mtu) { fragment ->
                        val queuedPacket = BufferPool.borrowBuffer(fragment.size)
                        System.arraycopy(fragment, 0, queuedPacket, 0, fragment.size)
                        BufferPool.returnBuffer(fragment)
                        writeQueue.enqueue(PendingClientWrite(readyAppMessage.address, queuedPacket, priority = readyAppMessage.priority))
                    }
                }
            }
        }

        val pending = writeQueue.dequeueReady(now) { address -> 
            connectionManager.getDeviceState(address) == BleConnectionState.READY 
        } ?: return

        val gatt = connectionManager.getClient(pending.address)
        if (gatt == null) {
            MeshLogger.w("BleGatt", "No GATT client for ${pending.address} — dropping fragment")
            BufferPool.returnBuffer(pending.bytes)
            return
        }

        val char = gatt.getService(BleConstants.MESH_SERVICE_UUID)?.getCharacteristic(BleConstants.MSG_CHAR_UUID)
        if (char == null) {
            try {
                MeshLogger.w("BleGatt", "Service not discovered for ${pending.address} — retrying discoverServices()")
                discoveryManager.discoverServices(gatt)
            } catch (e: Exception) {
                MeshLogger.w("BleGatt", "Service discovery retry failed for ${pending.address}: ${e.message}")
                BufferPool.returnBuffer(pending.bytes)
            }
            writeQueue.enqueue(pending)
            return
        }

        try {
            if (!permissionChecker.hasRequiredPermissions(context)) {
                MeshLogger.w("BleGatt", "Missing permissions to write characteristic for ${pending.address}")
                writeQueue.enqueue(pending)
                return
            }
            val writeStarted: Boolean
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                val statusCode = gatt.writeCharacteristic(char, pending.bytes, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                writeStarted = statusCode == android.bluetooth.BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                char.value = pending.bytes
                char.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION")
                @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                val writeRes = gatt.writeCharacteristic(char)
                writeStarted = writeRes
            }
            
            MeshLogger.d("BleGatt") { "writeCharacteristic for ${pending.address} started=$writeStarted size=${pending.bytes.size}" }
            
            if (writeStarted) {
                writeQueue.setActiveWrite(pending)
                // Timeout watchdog: In Android BLE, WRITE_TYPE_NO_RESPONSE onCharacteristicWrite can be dropped under load.
                // If the callback does not arrive within 3 seconds, clear the stuck write and unblock the queue.
                applicationScope.launch {
                    delay(3000L)
                    mutex.withLock {
                        val expired = writeQueue.clearIfActiveAndExpired(pending.address, pending, 3000L)
                        if (expired != null) {
                            MeshLogger.w("BleGatt", "Active write callback was lost for ${pending.address}; watchdog cleared stuck write to unblock queue")
                            BufferPool.returnBuffer(expired.bytes)
                            if (!writeQueue.hasPendingForDevice(pending.address)) {
                                _gattEvents.tryEmit(GattEvent.QueueEmpty(pending.address))
                            }
                            flushClientWriteQueueLocked()
                        }
                    }
                }
            } else {
                val backoff = writeQueue.requeueWithBackoff(pending)
                if (backoff < 0) {
                    MeshLogger.e("BleGatt", "writeCharacteristic permanently failed for ${pending.address}, dropping packet.")
                    BufferPool.returnBuffer(pending.bytes)
                } else {
                    MeshLogger.w("BleGatt", "writeCharacteristic returned false. Retry in ${backoff}ms")
                    applicationScope.launch {
                        delay(backoff)
                        flushClientWriteQueue()
                    }
                }
            }
        } catch (e: Exception) {
            BufferPool.returnBuffer(pending.bytes)
            MeshLogger.e("BleGatt", "Exception in writeCharacteristic: ${e.message}")
        }
    }

    private val serverCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectionManager.addConnectedServer(device.address, device)
                _gattEvents.tryEmit(GattEvent.Connected(device.address))
                notifyPeripheralLinkChanged(true)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionManager.removeConnectedServer(device.address)
                mtuManager.removeMtu(device.address)
                reassembler.clear(device.address)
                notificationManager.clear(device.address)
                mtuTimeoutJobs.remove(device.address)?.cancel()
                _gattEvents.tryEmit(GattEvent.Disconnected(device.address))
                notifyPeripheralLinkChanged(false)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            super.onMtuChanged(device, mtu)
            mtuManager.updateMtu(device.address, mtu)
            _gattEvents.tryEmit(GattEvent.MtuChanged(device.address, mtu))
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            super.onCharacteristicWriteRequest(device, requestId, characteristic, preparedWrite, responseNeeded, offset, value)
            if (characteristic.uuid == BleConstants.MSG_CHAR_UUID) {
                if (responseNeeded) {
                    if (permissionChecker.hasRequiredPermissions(context)) {
                        @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                        val ignoredResponse = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                    }
                }
                val reassembled = reassembler.handleFragment(device.address, value)
                if (reassembled != null) {
                    _incomingMessages.tryEmit(device.address to reassembled)
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray
        ) {
            super.onDescriptorWriteRequest(device, requestId, descriptor, preparedWrite, responseNeeded, offset, value)
            if (responseNeeded) {
                if (permissionChecker.hasRequiredPermissions(context)) {
                    @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                    val ignoredResponse = gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value)
                }
            }
            if (descriptor.uuid == UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) {
                connectionManager.updateDeviceState(device.address, BleConnectionState.READY)
                _gattEvents.tryEmit(GattEvent.Ready(device.address))
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            super.onNotificationSent(device, status)
            notificationManager.onNotificationSent(device, status)
        }
    }

    private val clientCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.CONNECTED)
                _gattEvents.tryEmit(GattEvent.Connected(gatt.device.address))
                
                connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.WAITING_FOR_MTU)
                val mtuRequested = mtuManager.requestMtu(gatt)
                if (mtuRequested) {
                    mtuTimeoutJobs[gatt.device.address] = applicationScope.launch {
                        delay(5000L) // 5 seconds MTU timeout fallback
                        MeshLogger.w("BleGatt", "MTU negotiation timed out for ${gatt.device.address}. Falling back to 23 bytes.")
                        mtuTimeoutJobs.remove(gatt.device.address)
                        handleMtuCompletion(gatt, BleConfig.DEFAULT_MTU, true)
                    }
                } else {
                    handleMtuCompletion(gatt, BleConfig.DEFAULT_MTU, true)
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.DISCONNECTED)
                connectionManager.removeActiveClient(gatt.device.address)
                mtuManager.removeMtu(gatt.device.address)
                reassembler.clear(gatt.device.address)
                mtuTimeoutJobs.remove(gatt.device.address)?.cancel()
                
                applicationScope.launch {
                    mutex.withLock {
                        val dropped = writeQueue.dropAllForDevice(gatt.device.address)
                        dropped.forEach { BufferPool.returnBuffer(it.bytes) }
                        appMessageQueue.dropAllForDevice(gatt.device.address)
                        flushClientWriteQueueLocked()
                    }
                }
                
                if (permissionChecker.hasRequiredPermissions(context)) {
                    @SuppressLint("MissingPermission") // Safe: checked via permissionChecker
                    val ignoredClose = gatt.close()
                } else {
                    // Safe fallback if permissions are revoked, gatt connection might be dead anyway
                    try {
                        @SuppressLint("MissingPermission")
                        val ignoredClose = gatt.close()
                    } catch (e: Exception) {
                        // Ignore
                    }
                }
                _gattEvents.tryEmit(GattEvent.Disconnected(gatt.device.address))
            }
        }

        private fun handleMtuCompletion(gatt: BluetoothGatt, mtu: Int, isFallback: Boolean) {
            val currentState = connectionManager.getDeviceState(gatt.device.address)
            if (currentState == BleConnectionState.DISCONNECTED) return
            
            if (isFallback) {
                mtuManager.updateMtu(gatt.device.address, mtu)
                _gattEvents.tryEmit(GattEvent.MtuChanged(gatt.device.address, mtu))
            }
            connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.MTU_NEGOTIATED)
            discoveryManager.discoverServices(gatt)
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            super.onMtuChanged(gatt, mtu, status)
            mtuTimeoutJobs.remove(gatt.device.address)?.cancel()
            if (status == BluetoothGatt.GATT_SUCCESS) {
                mtuManager.updateMtu(gatt.device.address, mtu)
                _gattEvents.tryEmit(GattEvent.MtuChanged(gatt.device.address, mtu))
                handleMtuCompletion(gatt, mtu, false)
            } else {
                MeshLogger.w("BleGatt", "MTU negotiation failed for ${gatt.device.address} with status $status")
                handleMtuCompletion(gatt, 23, true)
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.SERVICES_DISCOVERED)
                _gattEvents.tryEmit(GattEvent.ServicesDiscovered(gatt.device.address))
            }
            discoveryManager.onServicesDiscovered(gatt)
            flushClientWriteQueue()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            super.onDescriptorWrite(gatt, descriptor, status)
            if (status == BluetoothGatt.GATT_SUCCESS && descriptor.uuid == UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")) {
                connectionManager.updateDeviceState(gatt.device.address, BleConnectionState.READY)
                _gattEvents.tryEmit(GattEvent.Ready(gatt.device.address))
                flushClientWriteQueue()
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == BleConstants.MSG_CHAR_UUID) {
                characteristic.value?.let { value ->
                    val reassembled = reassembler.handleFragment(gatt.device.address, value)
                    if (reassembled != null) {
                        _incomingMessages.tryEmit(gatt.device.address to reassembled)
                    }
                }
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == BleConstants.MSG_CHAR_UUID) {
                val reassembled = reassembler.handleFragment(gatt.device.address, value)
                if (reassembled != null) {
                    _incomingMessages.tryEmit(gatt.device.address to reassembled)
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            super.onCharacteristicWrite(gatt, characteristic, status)
            if (characteristic.uuid == BleConstants.MSG_CHAR_UUID) {
                MeshLogger.d("BleGatt") { "onCharacteristicWrite for ${gatt.device.address} status=$status" }
                applicationScope.launch {
                    mutex.withLock {
                        val removed = writeQueue.removeActive(gatt.device.address)
                        if (status != BluetoothGatt.GATT_SUCCESS) {
                            MeshLogger.w("BleGatt", "Write callback returned error status $status for ${gatt.device.address}")
                            _gattEvents.tryEmit(GattEvent.WriteFailed(gatt.device.address, status))
                            if (removed != null) {
                                val backoff = writeQueue.requeueWithBackoff(removed)
                                if (backoff < 0) {
                                    BufferPool.returnBuffer(removed.bytes)
                                }
                            }
                        } else if (removed != null) {
                            BufferPool.returnBuffer(removed.bytes)
                        } else {
                            MeshLogger.e("BleGatt", "No active write found for ${gatt.device.address} on write callback!")
                        }
                        
                        if (!writeQueue.hasPendingForDevice(gatt.device.address)) {
                            _gattEvents.tryEmit(GattEvent.QueueEmpty(gatt.device.address))
                        }
                        
                        flushClientWriteQueueLocked()
                    }
                }
            }
        }
    }
}
