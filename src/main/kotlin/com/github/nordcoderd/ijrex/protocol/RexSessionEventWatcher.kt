package com.github.nordcoderd.ijrex.protocol

import java.io.Closeable
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

class RexSessionEventWatcher(
    private val socketPathProvider: () -> Path,
    private val onConnected: () -> Unit = {},
    private val onEvent: (RexServerEvent) -> Unit
) : Closeable {

    private val running = AtomicBoolean(false)
    @Volatile
    private var activeClient: RexControlClient? = null
    @Volatile
    private var workerThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        workerThread = Thread({ watchLoop() }, "ij-rex-event-watcher").apply {
            isDaemon = true
            start()
        }
    }

    private fun watchLoop() {
        while (running.get()) {
            val socketPath = socketPathProvider()
            if (!RexSocketLocator.isSocketReachable(socketPath)) {
                sleepQuietly(1500)
                continue
            }
            try {
                RexControlClient.connect(socketPath, clientName = "ij-rex-watcher").use { client ->
                    activeClient = client
                    client.attachAll("session")
                    onConnected()
                    while (running.get()) {
                        val event = client.readNextEvent() ?: break
                        onEvent(event)
                    }
                }
            } catch (_: Exception) {
                // Reconnect on transient drop or server restart
            } finally {
                activeClient = null
            }
            if (running.get()) {
                sleepQuietly(1500)
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { activeClient?.close() }
        workerThread?.interrupt()
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }
}
