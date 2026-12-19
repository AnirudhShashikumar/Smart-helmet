package com.example.smarthelmet.navigation

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import com.example.smarthelmet.HelmetBluetoothManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

enum class PiVoiceStatus(val label: String) {
    IDLE("Raspberry Pi voice"),
    CONNECTING("Connecting to Raspberry Pi…"),
    READY("Raspberry Pi voice ready"),
    PERMISSION_REQUIRED("Allow Bluetooth for Pi voice"),
    BLUETOOTH_OFF("Turn on Bluetooth for Pi voice"),
    NOT_PAIRED("Pair SmartHelmet for Pi voice"),
    UNSUPPORTED("Bluetooth is unavailable"),
    RETRYING("Pi voice unavailable · retrying")
}

/**
 * Sends narration text to the Pi. The Pi synthesizes the sound locally.
 * This socket uses a separate UUID from the shared GPS/contact SPP connection.
 * Public session commands are called on the service's main dispatcher.
 */
class VoiceGuidance(context: Context) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableMuted = MutableStateFlow(false)
    val muted = mutableMuted.asStateFlow()
    private val mutableStatus = MutableStateFlow(PiVoiceStatus.IDLE)
    val status = mutableStatus.asStateFlow()

    private class Link {
        val socket = AtomicReference<BluetoothSocket?>()
        val commands = Channel<Command>(Channel.CONFLATED)
        var worker: Job? = null
    }

    private data class Command(val line: String, val createdMs: Long, val speech: Boolean)

    @Volatile private var link: Link? = null

    fun prepare() {
        if (link != null) return
        val newLink = Link()
        link = newLink
        mutableStatus.value = PiVoiceStatus.CONNECTING
        newLink.worker = scope.launch { connectAndSend(newLink) }
    }

    fun speak(message: String) {
        if (muted.value) return
        val line = PiVoiceProtocol.speechLine(message) ?: return
        link?.commands?.trySend(Command(line, SystemClock.elapsedRealtime(), speech = true))
    }

    fun stop() {
        // Replace any waiting speech with silence when the rider mutes or the fix is lost.
        link?.commands?.trySend(Command(PiVoiceProtocol.STOP, SystemClock.elapsedRealtime(), speech = false))
    }

    fun toggleMute() {
        mutableMuted.value = !muted.value
        if (muted.value) stop()
    }

    fun endSession() {
        val previous = link ?: return
        link = null
        mutableStatus.value = PiVoiceStatus.IDLE
        previous.worker?.cancel()
        previous.commands.cancel()
        scope.launch { previous.socket.getAndSet(null)?.closeQuietly() }
    }

    fun close() {
        val previous = link
        endSession()
        // Allow the close to interrupt a blocking socket operation before closing the scope.
        scope.launch {
            previous?.socket?.getAndSet(null)?.closeQuietly()
            scope.cancel()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun connectAndSend(current: Link) {
        var retryMs = 1_000L
        while (currentCoroutineContext().isActive) {
            val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
            val prerequisite = when {
                !HelmetBluetoothManager.hasBluetoothConnectPermission(appContext) -> PiVoiceStatus.PERMISSION_REQUIRED
                adapter == null -> PiVoiceStatus.UNSUPPORTED
                else -> null
            }
            if (prerequisite != null || adapter == null) {
                publish(current, prerequisite ?: PiVoiceStatus.UNSUPPORTED)
                delay(3_000)
                continue
            }

            var socket: BluetoothSocket? = null
            try {
                if (!adapter.isEnabled) {
                    publish(current, PiVoiceStatus.BLUETOOTH_OFF)
                    delay(3_000)
                    continue
                }
                val pi = adapter.bondedDevices.singleOrNull { it.name == HelmetBluetoothManager.DEVICE_NAME }
                if (pi == null) {
                    publish(current, PiVoiceStatus.NOT_PAIRED)
                    delay(3_000)
                    continue
                }

                socket = pi.createRfcommSocketToServiceRecord(UUID.fromString(PiVoiceProtocol.UUID))
                val activeSocket = socket
                current.socket.set(activeSocket)
                currentCoroutineContext().ensureActive()
                publish(current, PiVoiceStatus.CONNECTING)
                withSocketDeadline(activeSocket, 8_000L) {
                    activeSocket.connect()
                    val input = activeSocket.inputStream
                    if (PiVoiceProtocol.READY.any { input.read() != it.code }) {
                        throw IOException("Unexpected Pi voice greeting")
                    }
                }
                publish(current, PiVoiceStatus.READY)
                retryMs = 1_000L
                val output = activeSocket.outputStream
                while (currentCoroutineContext().isActive) {
                    val command = withTimeoutOrNull(4_000L) { current.commands.receive() }
                    if (command?.speech == true &&
                        (muted.value || !PiVoiceProtocol.isFresh(command.createdMs, SystemClock.elapsedRealtime()))
                    ) continue
                    val line = command?.line ?: PiVoiceProtocol.PING
                    withSocketDeadline(activeSocket, 4_000L) {
                        output.write(line.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SecurityException) {
                publish(current, PiVoiceStatus.PERMISSION_REQUIRED)
            } catch (_: IOException) {
                publish(current, PiVoiceStatus.RETRYING)
            } finally {
                current.socket.compareAndSet(socket, null)
                socket?.closeQuietly()
            }
            delay(retryMs)
            retryMs = (retryMs * 2).coerceAtMost(12_000L)
        }
    }

    private inline fun withSocketDeadline(socket: BluetoothSocket, timeoutMs: Long, action: () -> Unit) {
        val watchdog = scope.launch {
            delay(timeoutMs)
            socket.closeQuietly()
        }
        try { action() } finally { watchdog.cancel() }
    }

    private suspend fun publish(current: Link, value: PiVoiceStatus) = withContext(Dispatchers.Main.immediate) {
        if (link === current) mutableStatus.value = value
    }

    private fun BluetoothSocket.closeQuietly() {
        runCatching { close() }
    }
}
