package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.protocol.RexBlockInfo
import com.github.nordcoderd.ijrex.protocol.RexControlSession
import com.github.nordcoderd.ijrex.protocol.RexControlWelcome
import com.github.nordcoderd.ijrex.protocol.RexCreatedSession
import com.github.nordcoderd.ijrex.protocol.RexCreatedWindow
import com.github.nordcoderd.ijrex.protocol.RexDataTicket
import com.github.nordcoderd.ijrex.protocol.RexServerEvent
import com.github.nordcoderd.ijrex.protocol.RexSessionSummary
import com.github.nordcoderd.ijrex.protocol.RexSessionView
import com.github.nordcoderd.ijrex.protocol.RexWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class RexSessionSyncEngineTest {

    @Test
    fun `switching opens each window ID once even when distinct windows share a title`() {
        val window = terminalWindow("w1", "shell", "b1")
        val server = FakeSyncControlSession()
        server.views["s"] = RexSessionView("s", "project", "w1", listOf(
            window, window.copy(), terminalWindow("w2", "shell", "b2")
        ))
        val host = RecordingTabHost()
        RexSessionSyncEngine("project", null, host).switchSession(server, "s")

        assertEquals(listOf("open:w1:b1:shell:focus=true", "open:w2:b2:shell:focus=false"), host.actions)
    }

    @Test
    fun `a view fetched during IDEA launch cannot detach and reopen the same window`() {
        val server = FakeSyncControlSession()
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("project", null, host)
        val sid = engine.claimOrCreateWindowForIdeaTab(server, null, "Rex").sessionId

        engine.onServerEvent(RexServerEvent.SessionViewChanged(sid, 1)) {
            val snapshot = server.getSessionView(it)
            // The new tab is claimed before the watcher applies its older snapshot.
            engine.claimOrCreateWindowForIdeaTab(server, null, "Logs")
            snapshot
        }
        engine.onServerEvent(RexServerEvent.SessionViewChanged(sid, 2), server::getSessionView)

        assertEquals(emptyList<String>(), host.actions)
        assertEquals("window:new-2", engine.findWindowIdForBlock("block:new-2"))
    }

    @Test
    fun `restores three running Rex tabs on IDEA reopen without creating duplicates`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:ideaprojects:ij-rex")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:ideaprojects:ij-rex",
                    activeWindowId = "window:w2",
                    windows = listOf(
                        terminalWindow("window:w1", "Rex", "block:b1"),
                        terminalWindow("window:w2", "Rex #2", "block:b2"),
                        terminalWindow("window:w3", "Logs", "block:b3")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine(
            targetSessionLabel = "ij:ideaprojects:ij-rex",
            initialBoundSessionId = null,
            tabHost = host
        )

        // Simulate IDEA auto-creating 1 startup tab which hits customizer first
        val firstClaim = engine.claimOrCreateWindowForIdeaTab(
            control = server,
            cwd = "/Users/dev/IdeaProjects/ij-rex",
            requestedLabel = "Rex"
        )
        assertEquals("session:s1", firstClaim.sessionId)
        assertEquals("window:w1", firstClaim.windowId)
        assertEquals("block:b1", firstClaim.blockId)
        assertEquals("Rex", firstClaim.label)
        assertTrue(firstClaim.isRestoredExisting)

        // Now tool-window initializer restores the remaining 2 unattached Rex windows
        engine.restoreUnattachedWindows(server)

        assertEquals(0, server.createdWindowsCount)
        assertEquals(
            listOf(
                "open:window:w2:block:b2:Rex #2:focus=true",
                "open:window:w3:block:b3:Logs:focus=false"
            ),
            host.actions
        )
    }

    @Test
    fun `creating tab from IDEA does not spawn a duplicate when server echoes window_created`() {
        val server = FakeSyncControlSession()
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine(
            targetSessionLabel = "ij:ideaprojects:ij-rex",
            initialBoundSessionId = null,
            tabHost = host
        )

        val created = engine.claimOrCreateWindowForIdeaTab(
            control = server,
            cwd = "/Users/dev/IdeaProjects/ij-rex",
            requestedLabel = "Rex"
        )
        assertFalse(created.isRestoredExisting)
        assertEquals("session:created-1", engine.boundSessionId)

        // Server echoes window_created and session_view_changed for the window IDEA just created
        engine.onServerEvent(
            RexServerEvent.WindowCreated(created.sessionId, created.windowId, "Rex"),
            fetchView = { server.getSessionView(it) }
        )
        engine.onServerEvent(
            RexServerEvent.SessionViewChanged(created.sessionId, 1),
            fetchView = { server.getSessionView(it) }
        )

        assertTrue("Expected no duplicate tabs opened by echo, got: ${host.actions}", host.actions.isEmpty())
    }

    @Test
    fun `reflects server-side new tab, rename, close, and session rename live in IDEA`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:ideaprojects:ij-rex")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:ideaprojects:ij-rex",
                    activeWindowId = "window:w1",
                    windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine(
            targetSessionLabel = "ij:ideaprojects:ij-rex",
            initialBoundSessionId = "session:s1",
            tabHost = host
        )
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        // 1. Agent renames the Rex session itself -> engine must stay bound to session:s1
        engine.onServerEvent(
            RexServerEvent.SessionLabelChanged("session:s1", "having-fun"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals("session:s1", engine.boundSessionId)

        // 2. Agent creates a new tab in Rex ("rex window new Tests")
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "having-fun",
            activeWindowId = "window:w2",
            windows = listOf(
                terminalWindow("window:w1", "Rex", "block:b1"),
                terminalWindow("window:w2", "Tests", "block:b2")
            )
        )
        engine.onServerEvent(
            RexServerEvent.WindowCreated("session:s1", "window:w2", "Tests"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals(listOf("open:window:w2:block:b2:Tests:focus=false"), host.actions)
        host.actions.clear()

        // 3. Agent renames tab window:w2 -> "Unit Tests"
        engine.onServerEvent(
            RexServerEvent.WindowLabelChanged("session:s1", "window:w2", "Unit Tests"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals(listOf("rename:window:w2:Unit Tests"), host.actions)
        host.actions.clear()

        // 4. Tab window:w2 is closed on Rex side
        engine.onServerEvent(
            RexServerEvent.WindowClosed("session:s1", "window:w2"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals(listOf("close:window:w2"), host.actions)
        host.actions.clear()

        // 5. Session destroyed -> closes remaining tab and clears binding
        engine.onServerEvent(
            RexServerEvent.SessionDestroyed("session:s1"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals(listOf("close:window:w1"), host.actions)
        assertNull(engine.boundSessionId)
    }

    @Test
    fun `closing tab in IDEA closes Rex window and ignores in-flight view events without reopening`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:ideaprojects:ij-rex")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:ideaprojects:ij-rex",
                    activeWindowId = "window:w2",
                    windows = listOf(
                        terminalWindow("window:w1", "Rex", "block:b1"),
                        terminalWindow("window:w2", "Rex #2", "block:b2")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:ideaprojects:ij-rex", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        val closedRemotely = mutableListOf<Pair<String, String>>()
        engine.onIdeaTabClosed(
            windowId = "window:w2",
            isShuttingDown = false,
            closeRemoteWindow = { sid, wid -> closedRemotely.add(sid to wid) }
        )
        assertEquals(listOf("session:s1" to "window:w2"), closedRemotely)

        // Simulate stale session_view_changed arriving BEFORE Rex finishes removing window:w2
        // Must NOT reopen window:w2 in IDEA!
        engine.onServerEvent(
            RexServerEvent.SessionViewChanged("session:s1", 9),
            fetchView = { server.getSessionView(it) }
        )
        assertTrue("Closed IDEA tab must not reopen on stale view event: ${host.actions}", host.actions.isEmpty())

        // Now Rex finishes closing window:w2 and emits window_closed
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "ij:ideaprojects:ij-rex",
            activeWindowId = "window:w1",
            windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
        )
        engine.onServerEvent(
            RexServerEvent.WindowClosed("session:s1", "window:w2"),
            fetchView = { server.getSessionView(it) }
        )
        assertTrue(host.actions.isEmpty())
    }

    @Test
    fun `closing project or IDE keeps Rex windows alive without calling closeRemoteWindow`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:ideaprojects:ij-rex")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:ideaprojects:ij-rex",
                    activeWindowId = "window:w1",
                    windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:ideaprojects:ij-rex", "session:s1", host)
        engine.restoreUnattachedWindows(server)

        val closedRemotely = mutableListOf<Pair<String, String>>()
        engine.onIdeaTabClosed(
            windowId = "window:w1",
            isShuttingDown = true,
            closeRemoteWindow = { sid, wid -> closedRemotely.add(sid to wid) }
        )
        assertTrue("Shutdown must keep Rex windows alive", closedRemotely.isEmpty())
    }

    @Test
    fun `server-initiated window_closed does not trigger redundant closeRemoteWindow when IDEA disposes tab`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:ideaprojects:ij-rex")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:ideaprojects:ij-rex",
                    activeWindowId = "window:w1",
                    windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:ideaprojects:ij-rex", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        // Rex closes window:w1 -> engine closes IDEA tab
        engine.onServerEvent(
            RexServerEvent.WindowClosed("session:s1", "window:w1"),
            fetchView = { server.getSessionView(it) }
        )
        assertEquals(listOf("close:window:w1"), host.actions)

        // IDEA disposes tab content and calls onIdeaTabClosed
        val closedRemotely = mutableListOf<Pair<String, String>>()
        engine.onIdeaTabClosed(
            windowId = "window:w1",
            isShuttingDown = false,
            closeRemoteWindow = { sid, wid -> closedRemotely.add(sid to wid) }
        )
        assertTrue("Server-initiated close must not echo session.close_window back", closedRemotely.isEmpty())
    }

    @Test
    fun `switching sessions opens target session tabs first, detaches old tabs without remote close, and isolates events`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(
                RexSessionSummary("session:s1", "ij:work:alpha"),
                RexSessionSummary("session:s2", "ij:work:beta")
            ),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:a1",
                    windows = listOf(
                        terminalWindow("window:a1", "Alpha 1", "block:ba1"),
                        terminalWindow("window:a2", "Alpha 2", "block:ba2")
                    )
                ),
                "session:s2" to RexSessionView(
                    sessionId = "session:s2",
                    label = "ij:work:beta",
                    activeWindowId = "window:b2",
                    windows = listOf(
                        terminalWindow("window:b1", "Beta 1", "block:bb1"),
                        terminalWindow("window:b2", "Beta 2", "block:bb2")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val persistedIds = mutableListOf<String?>()
        val captionLabels = mutableListOf<String?>()
        val engine = RexSessionSyncEngine(
            targetSessionLabel = "ij:work:alpha",
            initialBoundSessionId = "session:s1",
            tabHost = host,
            onBoundSessionChanged = { persistedIds.add(it) },
            onActiveSessionLabelChanged = { captionLabels.add(it) }
        )

        engine.restoreUnattachedWindows(server)
        assertEquals("ij:work:alpha", engine.activeSessionLabel)
        host.actions.clear()

        // Switch to session:s2
        val switchedLabel = engine.switchSession(server, "session:s2", defaultCwd = "/tmp/beta")

        assertEquals("ij:work:beta", switchedLabel)
        assertEquals("session:s2", engine.boundSessionId)
        assertEquals("ij:work:beta", engine.activeSessionLabel)
        assertEquals("session:s2", persistedIds.last())
        assertEquals("ij:work:beta", captionLabels.last())

        // Target session tabs open FIRST (preventing tool window collapse), old session tabs close AFTER
        assertEquals(
            listOf(
                "open:window:b1:block:bb1:Beta 1:focus=false",
                "open:window:b2:block:bb2:Beta 2:focus=true",
                "close:window:a1",
                "close:window:a2"
            ),
            host.actions
        )

        // Old tab Disposer firing onIdeaTabClosed MUST NOT close Session A windows on Rex server
        val remoteClosed = mutableListOf<Pair<String, String>>()
        engine.onIdeaTabClosed("window:a1", isShuttingDown = false) { sid, wid -> remoteClosed.add(sid to wid) }
        engine.onIdeaTabClosed("window:a2", isShuttingDown = false) { sid, wid -> remoteClosed.add(sid to wid) }
        assertTrue("Switching sessions must keep old session windows alive on Rex", remoteClosed.isEmpty())

        // Events on old session A are strictly isolated/ignored
        host.actions.clear()
        engine.onServerEvent(RexServerEvent.WindowLabelChanged("session:s1", "window:a1", "Ignored")) { server.getSessionView(it) }
        engine.onServerEvent(RexServerEvent.WindowClosed("session:s1", "window:a1")) { server.getSessionView(it) }
        engine.onServerEvent(RexServerEvent.SessionLabelChanged("session:s1", "renamed-alpha")) { server.getSessionView(it) }
        assertTrue(host.actions.isEmpty())
        assertEquals("ij:work:beta", engine.activeSessionLabel)

        // Renaming active session B updates caption live
        engine.onServerEvent(RexServerEvent.SessionLabelChanged("session:s2", "beta-renamed")) { server.getSessionView(it) }
        assertEquals("beta-renamed", engine.activeSessionLabel)
        assertEquals("beta-renamed", captionLabels.last())

        // Opening a new tab (+) now creates a window inside session B
        val newBinding = engine.claimOrCreateWindowForIdeaTab(server, "/tmp/beta", "Rex #3")
        assertEquals("session:s2", newBinding.sessionId)
    }

    @Test
    fun `switching to the bound session restores missing tabs and keeps existing tabs intact`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:a1",
                    windows = listOf(terminalWindow("window:a1", "Alpha 1", "block:ba1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)

        assertEquals("ij:work:alpha", engine.switchSession(server, "session:s1", defaultCwd = "/tmp"))
        assertEquals(listOf("open:window:a1:block:ba1:Alpha 1:focus=true"), host.actions)
        host.actions.clear()

        val label = engine.switchSession(server, "session:s1", defaultCwd = "/tmp")
        assertEquals("ij:work:alpha", label)
        assertTrue("Switching to already-active session should not close or reopen tabs", host.actions.isEmpty())
    }

    @Test
    fun `switching to a session with no terminal windows creates a new window in that session`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(
                RexSessionSummary("session:s1", "ij:work:alpha"),
                RexSessionSummary("session:s2", "ij:work:empty")
            ),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:a1",
                    windows = listOf(terminalWindow("window:a1", "Alpha 1", "block:ba1"))
                ),
                "session:s2" to RexSessionView(
                    sessionId = "session:s2",
                    label = "ij:work:empty",
                    activeWindowId = null,
                    windows = emptyList()
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        server.failNextNewWindow = true
        assertThrows(IOException::class.java) { engine.switchSession(server, "session:s2", defaultCwd = "/tmp/empty") }
        assertEquals("session:s1", engine.boundSessionId)
        assertEquals("ij:work:alpha", engine.activeSessionLabel)
        assertTrue(host.actions.isEmpty())

        engine.switchSession(server, "session:s2", defaultCwd = "/tmp/empty")

        assertEquals("session:s2", engine.boundSessionId)
        assertEquals(1, server.createdWindowsCount)
        assertEquals(2, host.actions.size)
        assertTrue(host.actions[0].startsWith("open:"))
        assertEquals("close:window:a1", host.actions[1])
    }

    @Test
    fun `renaming tab in IDEA pushes sanitized label to Rex and suppresses echo loop`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:w1",
                    windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        val remoteRenames = mutableListOf<Triple<String, String, String>>()
        engine.onIdeaTabRenamed("window:w1", "  Logs\n") { sid, wid, label ->
            remoteRenames.add(Triple(sid, wid, label))
        }
        assertEquals(listOf(Triple("session:s1", "window:w1", "Logs")), remoteRenames)

        // Blank rename is ignored
        engine.onIdeaTabRenamed("window:w1", "   ") { sid, wid, label ->
            remoteRenames.add(Triple(sid, wid, label))
        }
        assertEquals(1, remoteRenames.size)

        // Same-label rename does not re-send
        engine.onIdeaTabRenamed("window:w1", "Logs") { sid, wid, label ->
            remoteRenames.add(Triple(sid, wid, label))
        }
        assertEquals(1, remoteRenames.size)

        // Server echo of WindowLabelChanged with "Logs" does not re-invoke tabHost.renameTab
        engine.onServerEvent(RexServerEvent.WindowLabelChanged("session:s1", "window:w1", "Logs")) {
            server.getSessionView(it)
        }
        assertTrue("Echoed WindowLabelChanged should not trigger redundant IDEA rename", host.actions.isEmpty())
    }

    @Test
    fun `syncs active tab focus bidirectionally between Rex and IDEA without echo loops`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:w1",
                    windows = listOf(
                        terminalWindow("window:w1", "Tab 1", "block:b1"),
                        terminalWindow("window:w2", "Tab 2", "block:b2")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        // Rex switches active window to window:w2 -> IDEA focuses tab w2
        engine.onServerEvent(RexServerEvent.ActiveWindowChanged("session:s1", "window:w2")) {
            server.getSessionView(it)
        }
        assertEquals(listOf("focus:window:w2"), host.actions)

        // IDEA reporting selection of already-active window:w2 does NOT echo back to Rex
        val remoteFocus = mutableListOf<Pair<String, String>>()
        engine.onIdeaTabSelected("window:w2") { sid, wid -> remoteFocus.add(sid to wid) }
        assertTrue("Selecting already-active tab must not echo focus_window", remoteFocus.isEmpty())

        // User selects window:w1 in IDEA -> pushes focus_window to Rex
        host.actions.clear()
        engine.onIdeaTabSelected("window:w1") { sid, wid -> remoteFocus.add(sid to wid) }
        assertEquals(listOf("session:s1" to "window:w1"), remoteFocus)

        // Rex echoing ActiveWindowChanged(window:w1) does NOT re-focus in IDEA
        engine.onServerEvent(RexServerEvent.ActiveWindowChanged("session:s1", "window:w1")) {
            server.getSessionView(it)
        }
        assertTrue("Echoed ActiveWindowChanged must not re-focus IDEA tab", host.actions.isEmpty())

        // Events from another session are ignored
        engine.onServerEvent(RexServerEvent.ActiveWindowChanged("session:other", "window:w2")) {
            server.getSessionView(it)
        }
        assertTrue(host.actions.isEmpty())
    }

    @Test
    fun `syncs tab order bidirectionally between Rex and IDEA without echo loops`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:w1",
                    windows = listOf(
                        terminalWindow("window:w1", "Tab 1", "block:b1"),
                        terminalWindow("window:w2", "Tab 2", "block:b2"),
                        terminalWindow("window:w3", "Tab 3", "block:b3")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        // Rex reorders tabs to [w3, w1, w2] -> IDEA reorders tabs
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "ij:work:alpha",
            activeWindowId = "window:w1",
            windows = listOf(
                terminalWindow("window:w3", "Tab 3", "block:b3"),
                terminalWindow("window:w1", "Tab 1", "block:b1"),
                terminalWindow("window:w2", "Tab 2", "block:b2")
            )
        )
        engine.onServerEvent(RexServerEvent.SessionViewChanged("session:s1", 2)) {
            server.getSessionView(it)
        }
        assertEquals(listOf("reorder:window:w3,window:w1,window:w2"), host.actions)

        // IDEA reporting the already-matching order does NOT echo move_window back to Rex
        val remoteMoves = mutableListOf<Triple<String, String, String?>>()
        engine.onIdeaTabMoved("window:w3", listOf("window:w3", "window:w1", "window:w2")) { sid, wid, beforeWid ->
            remoteMoves.add(Triple(sid, wid, beforeWid))
        }
        assertTrue("Matching order must not echo move_window", remoteMoves.isEmpty())

        // User drags window:w2 before window:w1 -> [w3, w2, w1] -> calls move_window(w2, before=w1)
        host.actions.clear()
        engine.onIdeaTabMoved("window:w2", listOf("window:w3", "window:w2", "window:w1")) { sid, wid, beforeWid ->
            remoteMoves.add(Triple(sid, wid, beforeWid))
        }
        assertEquals(listOf(Triple("session:s1", "window:w2", "window:w1")), remoteMoves)

        // Rex echoes SessionViewChanged with [w3, w2, w1] -> no redundant IDEA reorder
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "ij:work:alpha",
            activeWindowId = "window:w1",
            windows = listOf(
                terminalWindow("window:w3", "Tab 3", "block:b3"),
                terminalWindow("window:w2", "Tab 2", "block:b2"),
                terminalWindow("window:w1", "Tab 1", "block:b1")
            )
        )
        engine.onServerEvent(RexServerEvent.SessionViewChanged("session:s1", 3)) {
            server.getSessionView(it)
        }
        assertTrue("Echoed order change must not re-reorder IDEA tabs", host.actions.isEmpty())

        // User drags window:w3 to the end -> [w2, w1, w3] -> calls move_window(w3, before=null)
        remoteMoves.clear()
        engine.onIdeaTabMoved("window:w3", listOf("window:w2", "window:w1", "window:w3")) { sid, wid, beforeWid ->
            remoteMoves.add(Triple(sid, wid, beforeWid))
        }
        assertEquals(listOf(Triple("session:s1", "window:w3", null)), remoteMoves)
    }

    @Test
    fun `falls back to block label when window label is blank or auto-generated and syncs block renames`() {
        val w2Id = "window:01234567-0000-0000-0000-000089abcdef"
        val w3Id = "window:12345678-0000-0000-0000-000000000001"
        val b3Id = "block:deadbeef-0000-0000-0000-000000000001"
        val w4Id = "window:cafebabe-0000-0000-0000-000000000001"
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:w1",
                    windows = listOf(
                        terminalWindow("window:w1", "", "block:b1", blockLabel = "Tests"),
                        terminalWindow(w2Id, "Window 89abcdef", "block:b2", blockLabel = "Logs"),
                        terminalWindow(w3Id, "Window 12345678", b3Id, blockLabel = "Block deadbeef"),
                        terminalWindow(w4Id, "Window deadbeef", "block:b4", blockLabel = "shell")
                    )
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)

        assertEquals(
            listOf(
                "open:window:w1:block:b1:Tests:focus=true",
                "open:$w2Id:block:b2:Logs:focus=false",
                "open:$w3Id:$b3Id:Window 12345678:focus=false",
                // "Window deadbeef" does not match w4Id's own ID, so it is treated as an explicit user label
                "open:$w4Id:block:b4:Window deadbeef:focus=false"
            ),
            host.actions
        )
        host.actions.clear()

        // Explicitly renaming IDEA tab to the current fallback label still pushes set_window_label so future block renames don't overwrite it
        val remoteRenames = mutableListOf<Triple<String, String, String>>()
        engine.onIdeaTabRenamed("window:w1", "Tests") { sid, wid, lbl ->
            remoteRenames.add(Triple(sid, wid, lbl))
        }
        assertEquals(listOf(Triple("session:s1", "window:w1", "Tests")), remoteRenames)

        // `rex block rename` updates block.label and emits session_view_changed -> IDEA renames w2, preserves explicit w1 & w4
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "ij:work:alpha",
            activeWindowId = "window:w1",
            windows = listOf(
                terminalWindow("window:w1", "Tests", "block:b1", blockLabel = "Unit Tests"),
                terminalWindow(w2Id, "Window 89abcdef", "block:b2", blockLabel = "Monitor"),
                terminalWindow(w3Id, "Window 12345678", b3Id, blockLabel = "Block deadbeef"),
                terminalWindow(w4Id, "Window deadbeef", "block:b4", blockLabel = "FreshBlockLabel")
            )
        )
        engine.onServerEvent(RexServerEvent.SessionViewChanged("session:s1", 5)) {
            server.getSessionView(it)
        }
        assertEquals(listOf("rename:$w2Id:Monitor"), host.actions)
        host.actions.clear()

        // Clearing an explicit window label with whitespace-only or own generated default refreshes from view and falls back to fresh block label
        server.views["session:s1"] = RexSessionView(
            sessionId = "session:s1",
            label = "ij:work:alpha",
            activeWindowId = "window:w1",
            windows = listOf(
                terminalWindow("window:w1", "Tests", "block:b1", blockLabel = "Unit Tests"),
                terminalWindow(w2Id, "Window 89abcdef", "block:b2", blockLabel = "Monitor"),
                terminalWindow(w3Id, "Window 12345678", b3Id, blockLabel = "Block deadbeef"),
                terminalWindow(w4Id, "Window cafebabe", "block:b4", blockLabel = "UpdatedBlockLabel")
            )
        )
        engine.onServerEvent(RexServerEvent.WindowLabelChanged("session:s1", w4Id, "   ")) {
            server.getSessionView(it)
        }
        assertEquals("UpdatedBlockLabel", host.actions.last().substringAfter("rename:$w4Id:"))
    }

    @Test
    fun `explicit shell or custom env opens a new Rex window instead of claiming an unattached restored window`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:w1",
                    windows = listOf(terminalWindow("window:w1", "Rex", "block:b1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)

        val shellBinding = engine.claimOrCreateWindowForIdeaTab(
            control = server,
            cwd = "/tmp",
            requestedLabel = "fish",
            launch = RexLaunchOptions(shell = "/opt/homebrew/bin/fish", env = mapOf("VIRTUAL_ENV" to "/tmp/.venv"))
        )

        assertFalse("Explicit shell must create a fresh window rather than stealing an existing window", shellBinding.isRestoredExisting)
        assertEquals(1, server.createdWindowsCount)
        assertEquals("/opt/homebrew/bin/fish", server.lastShell)
        assertEquals(mapOf("VIRTUAL_ENV" to "/tmp/.venv"), server.lastEnv)

        val envOnlyBinding = engine.claimOrCreateWindowForIdeaTab(
            control = server,
            cwd = "/tmp",
            requestedLabel = "Rex #2",
            launch = RexLaunchOptions(env = mapOf("CUSTOM_MODE" to "dev"))
        )
        assertFalse("Env-only override must create a fresh window rather than attaching to an existing PTY", envOnlyBinding.isRestoredExisting)
        assertEquals(2, server.createdWindowsCount)
        assertEquals(mapOf("CUSTOM_MODE" to "dev"), server.lastEnv)
    }

    @Test
    fun `creates and switches to a new session, renames active session, and destroys active session cleanly`() {
        val server = FakeSyncControlSession(
            sessions = mutableListOf(RexSessionSummary("session:s1", "ij:work:alpha")),
            views = mutableMapOf(
                "session:s1" to RexSessionView(
                    sessionId = "session:s1",
                    label = "ij:work:alpha",
                    activeWindowId = "window:a1",
                    windows = listOf(terminalWindow("window:a1", "Alpha 1", "block:ba1"))
                )
            )
        )
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", "session:s1", host)
        engine.restoreUnattachedWindows(server)
        host.actions.clear()

        // Create and switch to a new session
        val createdLabel = engine.createAndSwitchSession(server, "  fix-login-redirect\n", defaultCwd = "/tmp/work")
        assertEquals("fix-login-redirect", createdLabel)
        assertEquals("session:created-1", engine.boundSessionId)
        assertEquals("fix-login-redirect", engine.activeSessionLabel)
        assertEquals(
            listOf(
                "open:window:created-1:block:created-1:Rex:focus=true",
                "close:window:a1"
            ),
            host.actions
        )

        // Rename active session (sanitized, deduped, ignores blank, only caches label after RPC succeeds)
        server.failNextSetSessionLabel = true
        val failed = runCatching { engine.renameSession(server, "session:created-1", "deploy-pipeline") }.isFailure
        assertTrue("Expected failed RPC to propagate", failed)
        assertEquals("Failed rename must not update cached activeSessionLabel", "fix-login-redirect", engine.activeSessionLabel)

        assertTrue(engine.renameSession(server, "session:created-1", "  deploy-pipeline\t"))
        assertFalse(engine.renameSession(server, "session:created-1", "deploy-pipeline"))
        assertFalse(engine.renameSession(server, "session:created-1", "   "))
        assertEquals(listOf("session:created-1" to "deploy-pipeline"), server.renamedSessions)
        assertEquals("deploy-pipeline", engine.activeSessionLabel)

        server.views["session:created-1"] = server.views.getValue("session:created-1").copy(label = "external-rename")
        assertTrue(engine.renameSession(server, "session:created-1", "deploy-pipeline"))
        assertEquals("deploy-pipeline", server.views.getValue("session:created-1").label)

        // Destroy active session -> destroys on server, closes local tabs, clears binding
        host.actions.clear()
        engine.destroySession(server, "session:created-1")
        assertEquals(listOf("session:created-1"), server.destroyedSessions)
        assertEquals(listOf("close:window:created-1"), host.actions)
        assertNull(engine.boundSessionId)
        assertNull(engine.activeSessionLabel)
    }

    @Test
    fun `a newly created session can be selected again when the initial attach fails`() {
        val server = FakeSyncControlSession()
        val host = RecordingTabHost()
        val engine = RexSessionSyncEngine("ij:work:alpha", null, host)
        server.failNextAttach = true

        val error = assertThrows(IOException::class.java) { engine.createAndSwitchSession(server, "deploy") }
        assertTrue(error.message.orEmpty().contains("Rex session \"deploy\" was created"))
        assertNull(engine.boundSessionId)
        assertTrue(host.actions.isEmpty())

        val created = server.listSessions().single()
        assertEquals("deploy", engine.switchSession(server, created.sessionId))
        assertEquals(created.sessionId, engine.boundSessionId)
        assertEquals(listOf(created), server.listSessions())
    }

    private fun terminalWindow(
        windowId: String,
        label: String,
        blockId: String,
        blockLabel: String = "shell"
    ): RexWindowInfo =
        RexWindowInfo(
            windowId = windowId,
            label = label,
            focusedBlockId = blockId,
            blocks = listOf(
                RexBlockInfo(
                    blockId = blockId,
                    label = blockLabel,
                    creatorName = "com.superlogical.terminal",
                    flavor = "com.superlogical.terminal.shell"
                )
            )
        )

    private class RecordingTabHost : RexTabHost {
        val actions = mutableListOf<String>()

        override fun openAttachedTab(
            sessionId: String,
            windowId: String,
            blockId: String,
            title: String,
            focus: Boolean
        ) {
            actions.add("open:$windowId:$blockId:$title:focus=$focus")
        }

        override fun renameTab(windowId: String, newTitle: String) {
            actions.add("rename:$windowId:$newTitle")
        }

        override fun closeTab(windowId: String) {
            actions.add("close:$windowId")
        }

        override fun focusTab(windowId: String) {
            actions.add("focus:$windowId")
        }

        override fun reorderTabs(orderedWindowIds: List<String>) {
            actions.add("reorder:${orderedWindowIds.joinToString(",")}")
        }
    }

    private class FakeSyncControlSession(
        val sessions: MutableList<RexSessionSummary> = mutableListOf(),
        val views: MutableMap<String, RexSessionView> = mutableMapOf()
    ) : RexControlSession {
        override val welcome = RexControlWelcome("client:sync", "tok", 1_048_576, 31)
        var createdWindowsCount = 0
        var lastShell: String? = null
        var lastEnv: Map<String, String> = emptyMap()
        val destroyedSessions = mutableListOf<String>()
        val renamedSessions = mutableListOf<Pair<String, String>>()
        var failNextSetSessionLabel = false
        var failNextNewWindow = false
        var failNextAttach = false
        private var seq = 1

        override fun listSessions(): List<RexSessionSummary> = sessions.toList()

        override fun createSession(
            label: String,
            cwd: String?,
            cols: Int,
            rows: Int,
            windowLabel: String?,
            command: List<String>?,
            keepOpen: Boolean,
            shell: String?,
            env: Map<String, String>
        ): RexCreatedSession {
            lastShell = shell
            lastEnv = env
            val id = seq++
            val sid = "session:created-$id"
            val wid = "window:created-$id"
            val bid = "block:created-$id"
            sessions.add(RexSessionSummary(sid, label))
            views[sid] = RexSessionView(
                sessionId = sid,
                label = label,
                activeWindowId = wid,
                windows = listOf(
                    RexWindowInfo(
                        wid,
                        windowLabel ?: "Rex",
                        bid,
                        listOf(RexBlockInfo(bid, "shell", "com.superlogical.terminal", "com.superlogical.terminal.shell"))
                    )
                )
            )
            return RexCreatedSession(sid, wid, bid)
        }

        override fun newWindow(
            sessionId: String,
            windowLabel: String?,
            cwd: String?,
            cols: Int,
            rows: Int,
            command: List<String>?,
            keepOpen: Boolean,
            shell: String?,
            env: Map<String, String>
        ): RexCreatedWindow {
            if (failNextNewWindow) {
                failNextNewWindow = false
                throw IOException("transient window failure")
            }
            createdWindowsCount++
            lastShell = shell
            lastEnv = env
            val id = seq++
            val wid = "window:new-$id"
            val bid = "block:new-$id"
            val cur = views[sessionId]
            val win = RexWindowInfo(
                wid,
                windowLabel ?: "Rex",
                bid,
                listOf(RexBlockInfo(bid, "shell", "com.superlogical.terminal", "com.superlogical.terminal.shell"))
            )
            views[sessionId] = RexSessionView(sessionId, cur?.label.orEmpty(), wid, (cur?.windows ?: emptyList()) + win)
            return RexCreatedWindow(wid, listOf(bid))
        }

        override fun attachSession(sessionId: String): RexSessionView {
            if (failNextAttach) {
                failNextAttach = false
                throw IOException("transient attach failure")
            }
            return getSessionView(sessionId)
        }

        override fun getSessionView(sessionId: String): RexSessionView =
            views[sessionId] ?: RexSessionView(sessionId, "", null, emptyList())

        override fun attachAll(eventScope: String): List<RexSessionSummary> = listSessions()
        override fun ownBlocks(sessionId: String, blockIds: List<String>, mode: String) {}
        override fun connectData(sessionId: String, blockId: String): RexDataTicket = RexDataTicket("AAECAwQFBgcICQoLDA0ODw", 60_000)
        override fun terminalWrite(sessionId: String, blockId: String, data: String): Int = data.length
        override fun terminalResize(sessionId: String, blockId: String, cols: Int, rows: Int) {}
        override fun terminalFormatVt(sessionId: String, blockId: String): String = ""
        override fun terminalFormatMirrorVt(sessionId: String, blockId: String): String = ""
        override fun setSessionLabel(sessionId: String, label: String) {
            if (failNextSetSessionLabel) {
                failNextSetSessionLabel = false
                throw IOException("transient rename failure")
            }
            renamedSessions.add(sessionId to label)
            views[sessionId] = views.getValue(sessionId).copy(label = label)
        }
        override fun setWindowLabel(sessionId: String, windowId: String, label: String) {}
        override fun focusWindow(sessionId: String, windowId: String) {}
        override fun moveWindow(sessionId: String, windowId: String, beforeWindowId: String?) {}
        override fun closeWindow(sessionId: String, windowId: String) {}
        override fun destroySession(sessionId: String) {
            destroyedSessions.add(sessionId)
            sessions.removeIf { it.sessionId == sessionId }
            views.remove(sessionId)
        }
        override fun close() {}
    }
}
