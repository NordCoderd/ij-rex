package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.RexBundle
import com.github.nordcoderd.ijrex.protocol.RexControlClient
import com.github.nordcoderd.ijrex.protocol.RexControlSession
import com.github.nordcoderd.ijrex.protocol.RexServerEvent
import com.github.nordcoderd.ijrex.protocol.RexSessionView
import com.github.nordcoderd.ijrex.protocol.RexWindowInfo
import java.io.IOException

interface RexTabHost {
    fun openAttachedTab(
        sessionId: String,
        windowId: String,
        blockId: String,
        title: String,
        focus: Boolean
    )

    fun renameTab(windowId: String, newTitle: String)
    fun closeTab(windowId: String)
    fun focusTab(windowId: String) {}
    fun reorderTabs(orderedWindowIds: List<String>) {}
}

data class RexLaunchOptions(
    val command: List<String>? = null,
    val shell: String? = null,
    val env: Map<String, String> = emptyMap()
) {
    val isDefaultInteractiveShell: Boolean
        get() = command.isNullOrEmpty() && shell.isNullOrBlank() && env.isEmpty()
}

data class RexWindowBinding(
    val sessionId: String,
    val windowId: String,
    val blockId: String,
    val label: String,
    val isRestoredExisting: Boolean
)

class RexSessionSyncEngine(
    private val targetSessionLabel: String,
    initialBoundSessionId: String?,
    private val tabHost: RexTabHost,
    private val onBoundSessionChanged: (String?) -> Unit = {},
    private val onActiveSessionLabelChanged: (String?) -> Unit = {}
) {
    private data class TrackedWindow(
        val windowId: String,
        val blockId: String,
        var label: String,
        var windowLabel: String = label,
        var blockLabel: String = "",
        var attached: Boolean
    )

    private val lock = Any()
    private val trackedWindows = LinkedHashMap<String, TrackedWindow>()
    private val closingFromIdea = mutableSetOf<String>()
    private var initialDiscoveryDone = false
    private var lastActiveWindowId: String? = null

    @Volatile
    var boundSessionId: String? = initialBoundSessionId
        private set

    @Volatile
    var activeSessionLabel: String? = null
        private set

    fun claimOrCreateWindowForIdeaTab(
        control: RexControlSession,
        cwd: String?,
        requestedLabel: String,
        launch: RexLaunchOptions = RexLaunchOptions()
    ): RexWindowBinding = synchronized(lock) {
        ensureInitialDiscovery(control)

        // During initial IDEA restore, bind IDEA's auto-created / persisted tabs to existing live Rex windows
        if (launch.isDefaultInteractiveShell) {
            val unclaimed = trackedWindows.values.firstOrNull { !it.attached }
            if (unclaimed != null) {
                val sid = boundSessionId!!
                unclaimed.attached = true
                return@synchronized RexWindowBinding(
                    sessionId = sid,
                    windowId = unclaimed.windowId,
                    blockId = unclaimed.blockId,
                    label = unclaimed.label,
                    isRestoredExisting = true
                )
            }
        }

        // Otherwise create a new window in the bound session (or create the session first)
        val existingSid = boundSessionId
        if (existingSid != null) {
            runCatching {
                control.attachSession(existingSid)
                val createdWin = control.newWindow(
                    sessionId = existingSid,
                    windowLabel = requestedLabel,
                    cwd = cwd,
                    command = launch.command,
                    shell = launch.shell,
                    env = launch.env
                )
                val bid = createdWin.blockIds.firstOrNull()
                    ?: error("Rex server returned no block_id for new window")
                trackedWindows[createdWin.windowId] = TrackedWindow(
                    windowId = createdWin.windowId,
                    blockId = bid,
                    label = requestedLabel,
                    attached = true
                )
                lastActiveWindowId = createdWin.windowId
                return@synchronized RexWindowBinding(
                    sessionId = existingSid,
                    windowId = createdWin.windowId,
                    blockId = bid,
                    label = requestedLabel,
                    isRestoredExisting = false
                )
            }.onFailure {
                // Bound session may have been destroyed; clear and recreate below
                updateBoundSessionId(null)
                trackedWindows.clear()
            }
        }

        val createdSession = control.createSession(
            label = targetSessionLabel,
            cwd = cwd,
            windowLabel = requestedLabel,
            command = launch.command,
            shell = launch.shell,
            env = launch.env
        )
        val wid = createdSession.firstWindowId
            ?: error("Rex server returned no initial window_id")
        val bid = createdSession.firstBlockId
            ?: error("Rex server returned no initial block_id")
        updateBoundSessionId(createdSession.sessionId)
        updateActiveSessionLabel(targetSessionLabel)
        trackedWindows[wid] = TrackedWindow(
            windowId = wid,
            blockId = bid,
            label = requestedLabel,
            attached = true
        )
        lastActiveWindowId = wid
        RexWindowBinding(
            sessionId = createdSession.sessionId,
            windowId = wid,
            blockId = bid,
            label = requestedLabel,
            isRestoredExisting = false
        )
    }

    fun restoreUnattachedWindows(control: RexControlSession) {
        val toOpen = mutableListOf<Triple<String, TrackedWindow, Boolean>>()
        synchronized(lock) {
            ensureInitialDiscovery(control)
            val sid = boundSessionId ?: return
            for (win in trackedWindows.values) {
                if (!win.attached) {
                    win.attached = true
                    toOpen.add(Triple(sid, win, win.windowId == lastActiveWindowId))
                }
            }
        }
        for ((sid, win, focus) in toOpen) {
            tabHost.openAttachedTab(sid, win.windowId, win.blockId, win.label, focus)
        }
    }

    fun createAndSwitchSession(
        control: RexControlSession,
        label: String,
        defaultCwd: String? = null
    ): String {
        val sanitized = RexControlClient.sanitizeLabel(label)
        val created = control.createSession(
            label = sanitized,
            cwd = defaultCwd,
            windowLabel = RexTabTitleResolver.DEFAULT_BASE_TITLE
        )
        return try {
            switchSession(control, created.sessionId, defaultCwd = defaultCwd)
        } catch (e: IOException) {
            throw IOException(
                RexBundle.message("rex.error.session.created.switch", sanitized.ifBlank { created.sessionId }),
                e
            )
        }
    }

    fun renameSession(
        control: RexControlSession,
        targetSessionId: String,
        newLabel: String
    ): Boolean {
        val sanitized = RexControlClient.sanitizeLabel(newLabel)
        if (sanitized.isEmpty()) return false
        val view = control.attachSession(targetSessionId)
        val changed = view.label != sanitized
        if (changed) control.setSessionLabel(targetSessionId, sanitized)

        synchronized(lock) {
            if (targetSessionId == boundSessionId) {
                updateActiveSessionLabel(sanitized)
            }
        }
        return changed
    }

    fun destroySession(
        control: RexControlSession,
        targetSessionId: String
    ) {
        control.attachSession(targetSessionId)
        control.destroySession(targetSessionId)
        clearIfBoundSessionDestroyed(targetSessionId)
    }

    fun switchSession(
        control: RexControlSession,
        targetSessionId: String,
        defaultCwd: String? = null
    ): String {
        val view = attachForTabs(control, targetSessionId)
        val resolvedLabel = view.label.ifBlank { targetSessionId }

        val toOpen = mutableListOf<Triple<String, TrackedWindow, Boolean>>()
        val toClose = mutableListOf<String>()

        synchronized(lock) {
            if (boundSessionId == targetSessionId && trackedWindows.isNotEmpty()) {
                updateActiveSessionLabel(resolvedLabel)
                lastActiveWindowId = view.activeWindowId
                for (win in trackedWindows.values) {
                    if (!win.attached) {
                        win.attached = true
                        toOpen.add(Triple(targetSessionId, win, win.windowId == lastActiveWindowId))
                    }
                }
            } else {
                var activeWindowId = view.activeWindowId
                val terminalWindows = view.windows.mapNotNullTo(mutableListOf()) { win ->
                    val block = primaryTerminalBlock(win) ?: return@mapNotNullTo null
                    toTrackedWindow(win, block, attached = true)
                }

                if (terminalWindows.isEmpty()) {
                    val created = control.newWindow(
                        sessionId = targetSessionId,
                        windowLabel = RexTabTitleResolver.DEFAULT_BASE_TITLE,
                        cwd = defaultCwd
                    )
                    val bid = created.blockIds.firstOrNull()
                        ?: throw IOException("Rex server returned no block_id for new window")
                    terminalWindows.add(
                        TrackedWindow(
                            windowId = created.windowId,
                            blockId = bid,
                            label = RexTabTitleResolver.DEFAULT_BASE_TITLE,
                            attached = true
                        )
                    )
                    activeWindowId = created.windowId
                }

                toClose.addAll(trackedWindows.keys)
                trackedWindows.clear()
                closingFromIdea.clear()
                updateBoundSessionId(targetSessionId)
                updateActiveSessionLabel(resolvedLabel)
                lastActiveWindowId = activeWindowId

                val focusWindowId = terminalWindows.firstOrNull { it.windowId == activeWindowId }?.windowId
                    ?: terminalWindows.first().windowId
                for (win in terminalWindows) {
                    if (trackedWindows.putIfAbsent(win.windowId, win) != null) continue
                    toOpen.add(Triple(targetSessionId, win, win.windowId == focusWindowId))
                }
            }
            initialDiscoveryDone = true
        }

        // Open target session tabs BEFORE closing old session tabs so the tool window never collapses
        for ((sid, win, focus) in toOpen) {
            tabHost.openAttachedTab(sid, win.windowId, win.blockId, win.label, focus)
        }
        for (oldWindowId in toClose) {
            tabHost.closeTab(oldWindowId)
        }
        return resolvedLabel
    }

    fun onServerEvent(event: RexServerEvent, fetchView: (String) -> RexSessionView?) {
        when (event) {
            is RexServerEvent.SessionCreated -> {
                var shouldSync = false
                synchronized(lock) {
                    if (boundSessionId == null && event.label == targetSessionLabel) {
                        updateBoundSessionId(event.sessionId)
                        updateActiveSessionLabel(event.label.ifBlank { targetSessionLabel })
                        initialDiscoveryDone = true
                        shouldSync = true
                    }
                }
                if (shouldSync) {
                    reconcileView(event.sessionId, fetchView)
                }
            }

            is RexServerEvent.SessionLabelChanged -> {
                synchronized(lock) {
                    if (event.sessionId == boundSessionId) {
                        updateActiveSessionLabel(event.label.ifBlank { targetSessionLabel })
                    }
                }
            }

            is RexServerEvent.SessionDestroyed -> {
                clearIfBoundSessionDestroyed(event.sessionId)
            }

            is RexServerEvent.WindowLabelChanged -> {
                val (shouldRefreshView, resolvedLabel) = synchronized(lock) {
                    if (event.sessionId != boundSessionId) return
                    val tracked = trackedWindows[event.windowId] ?: return
                    val rawWin = event.label.trim()
                    tracked.windowLabel = rawWin
                    val needsFallback = rawWin.isEmpty() || isGeneratedDefaultLabel("Window", event.windowId, rawWin)
                    val resolved = resolveWindowDisplayLabel(event.windowId, rawWin, tracked.blockId, tracked.blockLabel)
                    val changed = tracked.label != resolved
                    if (changed) tracked.label = resolved
                    needsFallback to (resolved.takeIf { changed })
                }
                if (resolvedLabel != null) {
                    tabHost.renameTab(event.windowId, resolvedLabel)
                }
                if (shouldRefreshView) {
                    reconcileView(event.sessionId, fetchView)
                }
            }

            is RexServerEvent.WindowClosed -> {
                val removed = synchronized(lock) {
                    if (event.sessionId != boundSessionId) return
                    closingFromIdea.remove(event.windowId)
                    trackedWindows.remove(event.windowId) != null
                }
                if (removed) {
                    tabHost.closeTab(event.windowId)
                }
            }

            is RexServerEvent.WindowCreated,
            is RexServerEvent.SessionViewChanged -> {
                val isBound = synchronized(lock) { event.sessionId == boundSessionId }
                if (!isBound) return
                reconcileView(event.sessionId, fetchView)
            }

            is RexServerEvent.ActiveWindowChanged -> {
                val targetWindowId = synchronized(lock) {
                    if (event.sessionId != boundSessionId) return
                    val wid = event.windowId
                    if (wid == null || wid == lastActiveWindowId) return
                    lastActiveWindowId = wid
                    wid.takeIf { trackedWindows.containsKey(it) }
                }
                if (targetWindowId != null) {
                    tabHost.focusTab(targetWindowId)
                }
            }

            is RexServerEvent.BlockClosed -> Unit
        }
    }

    fun onIdeaTabMoved(
        movedWindowId: String,
        orderedWindowIdsInIdea: List<String>,
        moveRemoteWindow: (sessionId: String, windowId: String, beforeWindowId: String?) -> Unit
    ) {
        val (targetSessionId, beforeWindowId) = synchronized(lock) {
            if (!trackedWindows.containsKey(movedWindowId)) return
            val sid = boundSessionId ?: return
            val newOrder = orderedWindowIdsInIdea.filter { it in trackedWindows }
            if (newOrder.size <= 1) return
            val currentOrder = trackedWindows.keys.toList()
            if (newOrder == currentOrder) return

            val idx = newOrder.indexOf(movedWindowId)
            if (idx < 0) return
            val beforeId = newOrder.getOrNull(idx + 1)
            reorderTrackedWindowsLocked(newOrder)
            sid to beforeId
        }
        moveRemoteWindow(targetSessionId, movedWindowId, beforeWindowId)
    }

    fun onIdeaTabSelected(
        windowId: String,
        focusRemoteWindow: (sessionId: String, windowId: String) -> Unit
    ) {
        val targetSessionId = synchronized(lock) {
            if (!trackedWindows.containsKey(windowId)) return
            val sid = boundSessionId ?: return
            if (lastActiveWindowId == windowId) return
            lastActiveWindowId = windowId
            sid
        }
        focusRemoteWindow(targetSessionId, windowId)
    }

    fun onIdeaTabRenamed(
        windowId: String,
        newLabel: String,
        renameRemoteWindow: (sessionId: String, windowId: String, label: String) -> Unit
    ) {
        val sanitized = RexControlClient.sanitizeWindowLabel(newLabel)
        if (sanitized.isEmpty()) return
        val targetSessionId = synchronized(lock) {
            val tracked = trackedWindows[windowId] ?: return
            val sid = boundSessionId ?: return
            if (tracked.windowLabel == sanitized) return
            tracked.windowLabel = sanitized
            tracked.label = sanitized
            sid
        }
        renameRemoteWindow(targetSessionId, windowId, sanitized)
    }

    fun onIdeaTabClosed(
        windowId: String,
        isShuttingDown: Boolean = false,
        closeRemoteWindow: (sessionId: String, windowId: String) -> Unit = { _, _ -> }
    ) {
        val targetSessionId = synchronized(lock) {
            val wasTracked = trackedWindows.remove(windowId) != null
            val sid = boundSessionId
            if (!wasTracked || sid == null || isShuttingDown) {
                return
            }
            closingFromIdea.add(windowId)
            sid
        }
        closeRemoteWindow(targetSessionId, windowId)
    }

    fun findWindowIdForBlock(blockId: String): String? = synchronized(lock) {
        trackedWindows.values.firstOrNull { it.blockId == blockId }?.windowId
    }

    internal fun attachForTabs(control: RexControlSession, sessionId: String): RexSessionView {
        val view = control.attachSession(sessionId)
        return view.copy(windows = view.windows.map { window ->
            val label = window.label.trim()
            if (label.isNotEmpty() && !isGeneratedDefaultLabel("Window", window.windowId, label)) return@map window
            val block = primaryTerminalBlock(window) ?: return@map window
            if (block.label.isNotBlank() && block.label != "shell" &&
                !isGeneratedDefaultLabel("Block", block.blockId, block.label)) return@map window

            // Session views omit the application title. Older servers may not support the title RPC.
            val title = try {
                control.terminalTitle(sessionId, block.blockId)?.let(RexControlClient::sanitizeLabel)
            } catch (_: IOException) {
                null
            }
            if (title.isNullOrEmpty()) return@map window
            window.copy(blocks = window.blocks.map { if (it === block) it.copy(label = title) else it })
        })
    }

    private fun ensureInitialDiscovery(control: RexControlSession) {
        if (initialDiscoveryDone) return
        initialDiscoveryDone = true

        val sessions = runCatching { control.listSessions() }.getOrDefault(emptyList())
        val matched = boundSessionId?.let { id -> sessions.firstOrNull { it.sessionId == id } }
            ?: sessions.firstOrNull { it.label == targetSessionLabel }

        if (matched == null) {
            if (boundSessionId != null) updateBoundSessionId(null)
            updateActiveSessionLabel(null)
            return
        }

        updateBoundSessionId(matched.sessionId)
        updateActiveSessionLabel(matched.label.ifBlank { targetSessionLabel })
        val view = runCatching { attachForTabs(control, matched.sessionId) }.getOrNull() ?: return
        lastActiveWindowId = view.activeWindowId
        for (win in view.windows) {
            val block = primaryTerminalBlock(win) ?: continue
            trackedWindows.putIfAbsent(win.windowId, toTrackedWindow(win, block, attached = false))
        }
    }

    private fun reconcileView(sessionId: String, fetchView: (String) -> RexSessionView?) {
        // A snapshot cannot prove that a window claimed during the fetch has disappeared.
        val beforeFetch = synchronized(lock) { trackedWindows.toMap() }
        val view = fetchView(sessionId) ?: return
        val toOpen = mutableListOf<TrackedWindow>()
        val toRename = mutableListOf<Pair<String, String>>()
        val toClose = mutableListOf<String>()
        var reorderedIds: List<String>? = null

        synchronized(lock) {
            if (sessionId != boundSessionId) return
            if (view.label.isNotBlank()) {
                updateActiveSessionLabel(view.label)
            }
            lastActiveWindowId = view.activeWindowId
            val previousOrder = trackedWindows.keys.toList()
            val currentIds = mutableSetOf<String>()
            val desiredOrder = mutableListOf<String>()

            for (win in view.windows) {
                val existing = trackedWindows[win.windowId]
                val block = existing?.let { tracked ->
                    win.blocks.firstOrNull { it.blockId == tracked.blockId && it.creatorName == "com.superlogical.terminal" }
                } ?: primaryTerminalBlock(win) ?: continue
                currentIds.add(win.windowId)
                if (win.windowId in closingFromIdea) continue
                desiredOrder.add(win.windowId)
                val rawWin = win.label.trim()
                val label = resolveWindowDisplayLabel(win.windowId, rawWin, block.blockId, block.label)
                if (existing == null) {
                    val created = toTrackedWindow(win, block, attached = true)
                    trackedWindows[win.windowId] = created
                    toOpen.add(created)
                } else {
                    existing.windowLabel = rawWin
                    existing.blockLabel = block.label
                    if (existing.label != label) {
                        existing.label = label
                        toRename.add(win.windowId to label)
                    }
                }
            }

            closingFromIdea.retainAll(currentIds)

            val removedIds = beforeFetch.keys.filter { it !in currentIds && trackedWindows[it] === beforeFetch[it] }
            for (rid in removedIds) {
                trackedWindows.remove(rid)
                toClose.add(rid)
            }

            reorderTrackedWindowsLocked(desiredOrder)
            val previousSurviving = previousOrder.filter { it in trackedWindows }
            val newOrder = trackedWindows.keys.toList()
            if (newOrder.size > 1 && newOrder.take(previousSurviving.size) != previousSurviving) {
                reorderedIds = newOrder
            }
        }

        for (win in toOpen) {
            tabHost.openAttachedTab(sessionId, win.windowId, win.blockId, win.label, focus = false)
        }
        for ((wid, newLabel) in toRename) {
            tabHost.renameTab(wid, newLabel)
        }
        for (wid in toClose) {
            tabHost.closeTab(wid)
        }
        reorderedIds?.let { tabHost.reorderTabs(it) }
    }

    private fun clearIfBoundSessionDestroyed(sessionId: String) {
        val toClose = synchronized(lock) {
            if (sessionId != boundSessionId) return
            val ids = trackedWindows.keys.toList()
            trackedWindows.clear()
            closingFromIdea.clear()
            lastActiveWindowId = null
            updateBoundSessionId(null)
            updateActiveSessionLabel(null)
            ids
        }
        toClose.forEach { tabHost.closeTab(it) }
    }

    private fun reorderTrackedWindowsLocked(desiredOrder: List<String>) {
        val snapshot = LinkedHashMap(trackedWindows)
        trackedWindows.clear()
        for (wid in desiredOrder) {
            snapshot.remove(wid)?.let { trackedWindows[wid] = it }
        }
        trackedWindows.putAll(snapshot)
    }

    private fun toTrackedWindow(win: RexWindowInfo, block: com.github.nordcoderd.ijrex.protocol.RexBlockInfo, attached: Boolean): TrackedWindow {
        val rawWin = win.label.trim()
        return TrackedWindow(
            windowId = win.windowId,
            blockId = block.blockId,
            label = resolveWindowDisplayLabel(win.windowId, rawWin, block.blockId, block.label),
            windowLabel = rawWin,
            blockLabel = block.label,
            attached = attached
        )
    }

    private fun primaryTerminalBlock(window: RexWindowInfo) =
        window.blocks.firstOrNull { it.blockId == window.focusedBlockId && it.creatorName == "com.superlogical.terminal" }
            ?: window.blocks.firstOrNull { it.creatorName == "com.superlogical.terminal" }

    private fun updateBoundSessionId(newId: String?) {
        if (boundSessionId != newId) {
            boundSessionId = newId
            onBoundSessionChanged(newId)
        }
    }

    private fun updateActiveSessionLabel(newLabel: String?) {
        if (activeSessionLabel != newLabel) {
            activeSessionLabel = newLabel
            onActiveSessionLabelChanged(newLabel)
        }
    }

    companion object {
        internal fun resolveWindowDisplayLabel(
            windowId: String,
            windowLabel: String,
            blockId: String,
            blockLabel: String
        ): String {
            val win = windowLabel.trim()
            val blk = blockLabel.trim()
            return when {
                win.isNotEmpty() && !isGeneratedDefaultLabel("Window", windowId, win) -> win
                blk.isNotEmpty() && !isGeneratedDefaultLabel("Block", blockId, blk) -> blk
                win.isNotEmpty() -> win
                else -> RexTabTitleResolver.DEFAULT_BASE_TITLE
            }
        }

        internal fun isGeneratedDefaultLabel(prefix: String, entityId: String, label: String): Boolean {
            val idChars = entityId.substringAfter(':', entityId).filter { it.isLetterOrDigit() }
            if (idChars.length < 8) return false
            val first8 = idChars.take(8)
            val last8 = idChars.takeLast(8)
            return label.equals("$prefix $first8", ignoreCase = true) ||
                label.equals("$prefix $last8", ignoreCase = true)
        }
    }
}
