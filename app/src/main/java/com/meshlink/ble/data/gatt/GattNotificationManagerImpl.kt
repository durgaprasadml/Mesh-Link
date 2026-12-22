package com.meshlink.ble.data.gatt

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothStatusCodes
import android.os.Build
import com.meshlink.common.logger.MeshLogger
import com.meshlink.common.pool.BufferPool
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class GattNotificationManagerImpl(
    private val gattServerProvider: () -> BluetoothGattServer?,
    private val applicationScope: CoroutineScope
) : GattNotificationManager {
    
    private data class QueuedNotification(
        val char: BluetoothGattCharacteristic,
        val value: ByteArray,
        val priority: Int = 0,
        var retryCount: Int = 0,
        val timestampMs: Long = System.currentTimeMillis()
    )

    private val mutex = Mutex()
    private val pendingNotifications = mutableMapOf<String, MutableList<QueuedNotification>>()
    private val activeNotifications = mutableMapOf<String, QueuedNotification>()

    override fun notifyCharacteristic(device: BluetoothDevice, char: BluetoothGattCharacteristic, value: ByteArray, priority: Int) {
        val copy = BufferPool.borrowBuffer(value.size)
        System.arraycopy(value, 0, copy, 0, value.size)
        
        applicationScope.launch {
            mutex.withLock {
                val queue = pendingNotifications.getOrPut(device.address) { mutableListOf() }
                queue.add(QueuedNotification(char, copy, priority))
                flushQueueLocked(device)
            }
        }
    }
    
    override fun onNotificationSent(device: BluetoothDevice, status: Int) {
        MeshLogger.d("GattNotificationManager", "<- onNotificationSent for ${device.address} status=$status")
        applicationScope.launch {
            mutex.withLock {
                val active = activeNotifications.remove(device.address)
                if (active != null) {
                    BufferPool.returnBuffer(active.value)
                } else {
                    MeshLogger.e("GattNotificationManager", "✗ No active notification found for ${device.address}")
                }
                flushQueueLocked(device)
            }
        }
    }

    override fun clear(address: String) {
        applicationScope.launch {
            mutex.withLock {
                pendingNotifications.remove(address)?.forEach { BufferPool.returnBuffer(it.value) }
                activeNotifications.remove(address)?.let { BufferPool.returnBuffer(it.value) }
            }
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun flushQueueLocked(device: BluetoothDevice) {
        val active = activeNotifications[device.address]
        if (active != null) {
            val now = System.currentTimeMillis()
            if (now - active.timestampMs >= 3000L) {
                MeshLogger.w("GattNotificationManager", "Active notification timed out for ${device.address} after 3s, clearing active lock.")
                activeNotifications.remove(device.address)
                BufferPool.returnBuffer(active.value)
            } else {
                return
            }
        }
        
        val queue = pendingNotifications[device.address] ?: return
        if (queue.isEmpty()) return
        
        var highestIndex = 0
        var highestPriority = queue[0].priority
        for (i in 1 until queue.size) {
            if (queue[i].priority > highestPriority) {
                highestPriority = queue[i].priority
                highestIndex = i
            }
        }
        val pending = queue.removeAt(highestIndex)
        
        try {
            val server = gattServerProvider()
            if (server != null) {
                val success: Boolean
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val result = server.notifyCharacteristicChanged(device, pending.char, false, pending.value)
                    success = result == BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    pending.char.value = pending.value
                    success = server.notifyCharacteristicChanged(device, pending.char, false)
                }
                
                MeshLogger.d("GattNotificationManager", "-> notifyCharacteristicChanged for ${device.address} started=$success size=${pending.value.size}")
                
                if (success) {
                    val activeNotif = pending.copy(timestampMs = System.currentTimeMillis())
                    activeNotifications[device.address] = activeNotif
                    applicationScope.launch {
                        delay(3000L)
                        mutex.withLock {
                            if (activeNotifications[device.address] === activeNotif) {
                                MeshLogger.w("GattNotificationManager", "Watchdog: Notification sent timed out for ${device.address}. Auto-clearing active lock.")
                                activeNotifications.remove(device.address)
                                BufferPool.returnBuffer(activeNotif.value)
                                flushQueueLocked(device)
                            }
                        }
                    }
                } else {
                    pending.retryCount++
                    if (pending.retryCount > 10) {
                        MeshLogger.e("GattNotificationManager", "⚠ notifyCharacteristicChanged permanently failed for ${device.address}, dropping packet.")
                        BufferPool.returnBuffer(pending.value)
                        // continue flushing remaining
                        applicationScope.launch {
                            mutex.withLock { flushQueueLocked(device) }
                        }
                    } else {
                        MeshLogger.w("GattNotificationManager", "⚠ notifyCharacteristicChanged returned false for ${device.address}. Retrying...")
                        queue.add(0, pending)
                        applicationScope.launch {
                            delay(50L * (1 shl pending.retryCount.coerceAtMost(6)))
                            mutex.withLock { flushQueueLocked(device) }
                        }
                    }
                }
            } else {
                MeshLogger.w("GattNotificationManager", "GATT server is null, cannot notify ${device.address}")
                BufferPool.returnBuffer(pending.value)
            }
        } catch (e: Exception) {
            MeshLogger.e("GattNotificationManager", "Error sending notification to ${device.address}: ${e.message}")
            BufferPool.returnBuffer(pending.value)
        }
    }
}
