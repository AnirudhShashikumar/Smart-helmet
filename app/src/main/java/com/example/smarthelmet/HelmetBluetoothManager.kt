package com.example.smarthelmet

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * Process-wide, thread-safe Bluetooth Classic SPP manager for the "SmartHelmet"
 * Raspberry Pi (BlueZ SPP) receiver.
 *
 * Owns a single RFCOMM BluetoothSocket and OutputStream shared by both
 * MainActivity (contact sync) and LocationService (live GPS LOC: stream),
 * serialized through a Mutex so writes never collide or open competing sockets.
 */
object HelmetBluetoothManager {

    private const val TAG = "HelmetBluetooth"
    internal const val DEVICE_NAME = "SmartHelmet"

    private val SPP_UUID: UUID =
        UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    private val mutex = Mutex()

    private val managerScope =
        CoroutineScope(Dispatchers.IO + SupervisorJob())

    private var socket: BluetoothSocket? = null
    private var outputStream: OutputStream? = null

    enum class SendResult {
        SUCCESS,
        PERMISSION_DENIED,
        BLUETOOTH_UNAVAILABLE,
        BLUETOOTH_DISABLED,
        DEVICE_NOT_PAIRED,
        CONNECTION_FAILED,
        WRITE_FAILED
    }

    fun hasBluetoothConnectPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true
        }
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * Sends a UTF-8 payload over the shared SPP connection.
     *
     * Lazily connects to the bonded "SmartHelmet" device if not already connected.
     * On IOException, closes and clears the socket so subsequent sends automatically
     * reconnect. If [retryOnStaleSocket] is true and a previously open socket fails
     * during write (e.g. BlueZ restarted), performs one immediate reconnect + retry.
     */
    @SuppressLint("MissingPermission")
    suspend fun send(
        context: Context,
        message: String,
        description: String = message.trim(),
        retryOnStaleSocket: Boolean = false
    ): SendResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext

        mutex.withLock {
            if (!hasBluetoothConnectPermission(appContext)) {
                Log.w(TAG, "Bluetooth send skipped ($description): BLUETOOTH_CONNECT not granted")
                return@withLock SendResult.PERMISSION_DENIED
            }

            val bluetoothManager =
                appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val adapter = bluetoothManager?.adapter

            if (adapter == null) {
                Log.w(TAG, "Bluetooth adapter is unavailable")
                return@withLock SendResult.BLUETOOTH_UNAVAILABLE
            }

            if (!adapter.isEnabled) {
                Log.w(TAG, "Bluetooth is disabled")
                closeLocked()
                return@withLock SendResult.BLUETOOTH_DISABLED
            }

            val hadExistingConnection =
                socket?.isConnected == true && outputStream != null

            if (!hadExistingConnection) {
                val connectResult = connectLocked(adapter)
                if (connectResult != SendResult.SUCCESS) {
                    return@withLock connectResult
                }
            }

            if (writeLocked(message, description)) {
                return@withLock SendResult.SUCCESS
            }

            // Write failed and socket has been closed & nulled.
            // If we wrote to a previously open socket and caller opted in,
            // reconnect once immediately (handles Pi/BlueZ restarts seamlessly).
            if (hadExistingConnection && retryOnStaleSocket) {
                Log.i(TAG, "Reused socket failed for $description; reconnecting once...")
                val reconnectResult = connectLocked(adapter)
                if (reconnectResult != SendResult.SUCCESS) {
                    return@withLock reconnectResult
                }
                if (writeLocked(message, description)) {
                    return@withLock SendResult.SUCCESS
                }
            }

            SendResult.WRITE_FAILED
        }
    }

    /**
     * Cleanly closes the shared socket without blocking the caller thread.
     */
    fun disconnectAsync() {
        managerScope.launch {
            disconnect()
        }
    }

    /**
     * Suspends until any in-flight write completes, then closes and nulls the socket.
     */
    suspend fun disconnect() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectLocked(
        adapter: android.bluetooth.BluetoothAdapter
    ): SendResult {
        closeLocked()

        val device = adapter.bondedDevices.find { it.name == DEVICE_NAME }
        if (device == null) {
            Log.w(TAG, "Paired $DEVICE_NAME device not found")
            return SendResult.DEVICE_NOT_PAIRED
        }

        return try {
            Log.d(TAG, "Connecting to $DEVICE_NAME over SPP...")
            val newSocket = device.createRfcommSocketToServiceRecord(SPP_UUID)
            newSocket.connect()

            socket = newSocket
            outputStream = newSocket.outputStream

            Log.d(TAG, "Connected to $DEVICE_NAME")
            SendResult.SUCCESS
        } catch (e: IOException) {
            Log.e(TAG, "SPP connection failed: ${e.message}", e)
            closeLocked()
            SendResult.CONNECTION_FAILED
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during SPP connect: ${e.message}", e)
            closeLocked()
            SendResult.CONNECTION_FAILED
        }
    }

    private fun writeLocked(
        message: String,
        description: String
    ): Boolean {
        val out = outputStream
        if (socket?.isConnected != true || out == null) {
            Log.w(TAG, "Bluetooth socket is not connected")
            closeLocked()
            return false
        }

        return try {
            out.write(message.toByteArray(Charsets.UTF_8))
            out.flush()
            Log.d(TAG, "Sent [$description]: ${message.trim()}")
            true
        } catch (e: IOException) {
            Log.e(TAG, "SPP write failed ($description): ${e.message}", e)
            closeLocked()
            false
        } catch (e: Exception) {
            Log.e(TAG, "Unexpected error during SPP write ($description): ${e.message}", e)
            closeLocked()
            false
        }
    }

    private fun closeLocked() {
        try {
            outputStream?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close Bluetooth OutputStream", e)
        }

        try {
            socket?.close()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to close BluetoothSocket", e)
        }

        outputStream = null
        socket = null
    }
}
