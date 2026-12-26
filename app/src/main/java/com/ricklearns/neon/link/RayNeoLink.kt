// Copyright (c) 2026 T3 RayNeo Lens contributors
// Copyright (c) 2026 RayNeo iO HUD contributors
// Copyright 2026 Tobi1chi
// SPDX-License-Identifier: Apache-2.0
// RFCOMM UUID/read/write behaviour adapted from OpenRayneo; see NOTICE.
@file:Suppress("MissingPermission")
package com.ricklearns.neon.link


import com.ricklearns.neon.ConnectionState
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import com.ricklearns.neon.protocol.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

/** The socket seam permits unit tests without Bluetooth or Android runtime. */
interface RayNeoSocket : Closeable {
    val input: InputStream
    val output: OutputStream
    val mtu: Int
}
interface RayNeoSession : Closeable {
    val socket: RayNeoSocket
    val bleLost: Deferred<Unit>?
}
fun interface RayNeoConnector {
    suspend fun open(address: String, onBleFrame: (RayneoFrame) -> Unit): RayNeoSession
    /** The link calls this one; [attempt] says why and how cheaply to look for the glasses. */
    suspend fun open(address: String, attempt: LinkAttempt, onBleFrame: (RayneoFrame) -> Unit): RayNeoSession = open(address, onBleFrame)
}
class RayNeoLink(private val connector: RayNeoConnector,
                 private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
                 private val clock: () -> Long = ReconnectPolicy::linkNow) {
    constructor(context: Context, bleAddress: () -> String?) : this(AndroidConnector(context.applicationContext, bleAddress))
    private val state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState = state.asStateFlow()
    private val error = MutableStateFlow<String?>(null)
    val lastError = error.asStateFlow()
    // Buffer the first wake even if the session collector has not observed CONNECTED yet.
    @Volatile private var inbox = Channel<RayneoFrame>(128)
    val frames get() = inbox.receiveAsFlow()
    private var supervisor: Job? = null
    @Volatile private var session: RayNeoSession? = null
    @Volatile private var queue: Channel<Write>? = null
    private data class Write(val bytes: ByteArray, val done: CompletableDeferred<Unit> = CompletableDeferred())

    @Volatile var reconnectAttempt = 0; private set
    @Volatile var reconnectDelayMs = 0L; private set
    private fun setState(value: ConnectionState) { state.value = value }
    private fun setError(value: String?) { error.value = value }
    private var lastAddress: String? = null
    private val retryState = MutableStateFlow(RetryStatus())
    val retry = retryState.asStateFlow()
    private data class Wake(val reason: String, val userAction: Boolean)
    private val wakes = Channel<Wake>(Channel.CONFLATED)
    private fun setRetry(value: RetryStatus) { retryState.value = value }
    /** The attempt in flight, so a wake can hurry a passive background one. */
    @Volatile private var current: LinkAttempt? = null

    /** A controller press: try now, and restart a link that stopped on a terminal error. */
    fun retryIfIdle() = wake("controller key", userAction = true)

    @Synchronized fun wake(reason: String, userAction: Boolean = false) {
        val address = lastAddress ?: return
        val status = retryState.value
        when {
            supervisor?.isActive != true || status.phase == RetryPhase.STOPPED -> if (userAction) connect(address, reason)
            status.phase == RetryPhase.WAITING -> wakes.trySend(Wake(reason, userAction))
            status.phase == RetryPhase.ATTEMPTING && current?.passive == true -> current?.hurry?.complete(reason)
        }
    }

    fun connect(address: String) = connect(address, "connect")

    @Synchronized fun connect(address: String, reason: String) {
        disconnect()
        reconnectAttempt = 0; reconnectDelayMs = 0
        lastAddress = address
        while (wakes.tryReceive().isSuccess) Unit
        val prior = supervisor
        supervisor = scope.launch {
            prior?.join()
            var failures = 0
            var connectedAt: Long? = null
            var why = reason
            var urgent = true
            var user = true
            while (isActive) {
                connectedAt = null
                val background = failures >= ReconnectPolicy.FAST_ATTEMPTS
                val attempt = LinkAttempt(failures + 1, why, background, urgent, mayBond = !background || user)
                synchronized(this@RayNeoLink) {
                    ensureActive()
                    current = attempt
                    setState(ConnectionState.CONNECTING)
                    setRetry(RetryStatus(RetryPhase.ATTEMPTING, attempt.number, why, background, error = error.value))
                }
                try {
                    val incoming = Channel<RayneoFrame>(128)
                    val active = connector.open(address, attempt) { frame ->
                        check(incoming.trySend(frame).isSuccess) { "BLE receive queue full" }
                    }
                    reconnectDelayMs = 0
                    val writes = Channel<Write>(32, onUndeliveredElement = { it.done.completeExceptionally(IllegalStateException("Link disconnected")) })
                    try {
                        coroutineScope {
                            synchronized(this@RayNeoLink) {
                                ensureActive()
                                inbox = incoming
                                session = active
                                queue = writes
                                setState(ConnectionState.CONNECTED)
                                setError(null)
                                setRetry(RetryStatus(RetryPhase.CONNECTED, attempt.number, why, background))
                            }
                            connectedAt = clock()
                            launch {
                                for (write in writes) {
                                    try {
                                        for (chunk in FrameCodec.segment(write.bytes, active.socket.mtu)) active.socket.output.write(chunk)
                                        active.socket.output.flush()
                                        write.done.complete(Unit)
                                    } catch (e: Throwable) { write.done.completeExceptionally(e); throw e }
                                }
                            }
                            launch {
                                val decoder = FrameCodec.StreamDecoder()
                                val buffer = ByteArray(4096)
                                while (isActive) {
                                    val count = active.socket.input.read(buffer)
                                    check(count >= 0) { "RFCOMM stream closed" }
                                    if (count == 0) continue
                                    for (frame in decoder.append(buffer.copyOf(count))) {
                                        if (frame.acknowledgement) continue
                                        if (frame.flags and 1 != 0) {
                                            check(writes.trySend(Write(FrameCodec.encode(FrameCodec.acknowledgement(frame)))).isSuccess) { "ACK queue full" }
                                        }
                                        incoming.send(frame)
                                    }
                                }
                            }
                            active.bleLost?.let { lost -> launch {
                                try { lost.await() }
                                catch (e: TimeoutCancellationException) {
                                    // A child ending with CancellationException does not fail coroutineScope.
                                    throw IllegalStateException("BLE operation timed out", e)
                                }
                                error("BLE authentication link closed")
                            } }
                            try { awaitCancellation() } finally { active.close() }
                        }
                    } finally {
                        // Closing the socket unblocks native reads/writes before coroutine cancellation joins.
                        active.close()
                        incoming.cancel()
                        writes.cancel()
                        if (queue === writes) queue = null
                        if (session === active) session = null
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    val message = ReconnectPolicy.message(e)
                    val terminal = isTerminal(message)
                    // Disconnect can unblock a native read with EOF. Publish the failure atomically
                    // with the cancellation check so it cannot overwrite a deliberate disconnect.
                    synchronized(this@RayNeoLink) {
                        ensureActive()
                        if (terminal) {
                            val stopped = "$message. Press Connect to retry."
                            setError(stopped)
                            setRetry(RetryStatus(RetryPhase.STOPPED, attempt.number, why, background, error = stopped))
                        } else {
                            if (connectedAt?.let { clock() - it >= 30_000 } == true) failures = 0
                            setError(message)
                            reconnectDelayMs = reconnectDelay(failures++)
                            reconnectAttempt = failures
                            while (wakes.tryReceive().isSuccess) Unit
                            setRetry(RetryStatus(RetryPhase.WAITING, failures, why,
                                failures >= ReconnectPolicy.FAST_ATTEMPTS, clock() + reconnectDelayMs, message))
                        }
                        setState(ConnectionState.ERROR)
                    }
                    if (terminal) break
                    val wake = withTimeoutOrNull(reconnectDelayMs) { wakes.receive() }
                    why = wake?.reason ?: if (connectedAt != null) "link lost" else "backoff"; urgent = wake != null; user = wake?.userAction == true
                    // A person pressing a key or Connect gets the fast budget (and the pairing dialog) back.
                    if (user) failures = 0
                }
            }
        }
    }

    suspend fun send(frame: RayneoFrame) {
        if (frame.business == 9) require(Envelope.decode(frame.payload).type in setOf(1, 2, 11)) { "Unsafe OTA type" }
        val writes = queue ?: error("Glasses disconnected")
        val item = Write(FrameCodec.encode(frame))
        writes.send(item)
        item.done.await()
    }

    @Synchronized fun disconnect() {
        reconnectDelayMs = 0
        supervisor?.cancel()
        lastAddress = null; current = null
        session?.let { runCatching { it.close() } }; session = null
        queue = null
        setError(null)
        setState(ConnectionState.DISCONNECTED)
        setRetry(RetryStatus())
    }
    fun close() { disconnect(); scope.cancel() }
    companion object {
        /** Fast attempts before background retries (there is no final attempt any more). */
        const val MAX_ATTEMPTS = ReconnectPolicy.FAST_ATTEMPTS
        fun reconnectDelay(attempt: Int): Long = ReconnectPolicy.delayMs(attempt)
        fun isTerminal(message: String) = ReconnectPolicy.isTerminal(message)
    }
}

private class AndroidConnector(private val context: Context, private val bleAddress: () -> String?) : RayNeoConnector {
    override suspend fun open(address: String, onBleFrame: (RayneoFrame) -> Unit): RayNeoSession = open(address, LinkAttempt(1, "connect"), onBleFrame)
    override suspend fun open(address: String, attempt: LinkAttempt, onBleFrame: (RayneoFrame) -> Unit): RayNeoSession {
        val auth = BleAuthenticator(context)
        val (device, plan) = auth.locate(address, bleAddress(), attempt)
        val expected = device.classicAddress ?: address.takeUnless { it.equals(device.bleAddress, true) }
        val ble = auth.authenticate(device, expected, onBleFrame, attempt.mayBond, plan.autoConnect, plan.windowMs, attempt.hurry)
        var socket: BluetoothSocket? = null
        try {
            val adapter = checkNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            adapter.cancelDiscovery()
            val pending = adapter.getRemoteDevice(ble.classicAddress).createRfcommSocketToServiceRecord(UUID.fromString("99999999-9999-9999-9999-999999999999"))
            socket = pending
            coroutineScope {
                val timeout = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { delay(20_000) } finally {
                        if (!pending.isConnected) runCatching { pending.close() }
                    }
                }
                try { withContext(Dispatchers.IO) { pending.connect() }; ensureActive() }
                finally { timeout.cancel(); if (!isActive) pending.close() }
            }
            return object : RayNeoSession {
                override val socket = object : RayNeoSocket {
                    override val input get() = pending.inputStream
                    override val output get() = pending.outputStream
                    // Android's negotiated transmit size is not reliable on every RFCOMM stack.
                    // A whole frame is also supported upstream; conservative chunks preserve stream semantics.
                    override val mtu = runCatching { pending.maxTransmitPacketSize }.getOrDefault(0).takeIf { it > 0 } ?: 1011
                    override fun close() { runCatching { pending.close() } }
                }
                override val bleLost = ble.lost
                override fun close() { socket.close(); ble.close() }
            }
        } catch (e: Throwable) { runCatching { socket?.close() }; ble.close(); throw e }
    }
}
