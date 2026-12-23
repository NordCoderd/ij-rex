package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.RexBundle
import com.github.nordcoderd.ijrex.protocol.RexControlClient
import com.github.nordcoderd.ijrex.protocol.RexSessionEventWatcher
import com.github.nordcoderd.ijrex.protocol.RexSessionSummary
import com.github.nordcoderd.ijrex.protocol.RexSessionView
import com.github.nordcoderd.ijrex.protocol.RexSocketLocator
import com.intellij.ide.AppLifecycleListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectCloseListener
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.terminal.TerminalTitle
import com.intellij.terminal.TerminalTitleListener
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTab
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.util.concurrency.AppExecutorUtil
import org.jetbrains.plugins.terminal.TerminalProjectOptionsProvider
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import java.nio.file.Path
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

@Service(Service.Level.PROJECT)
class RexProjectSessionService(
    private val project: Project
) : Disposable, RexTabHost {

    private val windowTabs = ConcurrentHashMap<String, TerminalToolWindowTab>()
    private val windowPidInfo = ConcurrentHashMap<String, Pair<Path?, Long?>>()
    private val trackedDisposables = ConcurrentHashMap.newKeySet<Disposable>()
    private val observedManagers = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap<ContentManager, Boolean>()))
    private val watcherStarted = AtomicBoolean(false)
    private val terminalSetupInstalled = AtomicBoolean(false)
    private val shuttingDown = AtomicBoolean(false)
    private val reorderingLocally = AtomicBoolean(false)
    private val sessionOpExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("ij-rex-session-ops", 1)

    private val tabManagerListener = object : ContentManagerListener {
        override fun selectionChanged(event: ContentManagerEvent) {
            if (reorderingLocally.get()) return
            if (event.operation != ContentManagerEvent.ContentOperation.add) return
            val windowId = findWindowIdForContent(event.content) ?: return
            engine.onIdeaTabSelected(windowId) { sid, wid ->
                runOnBoundSession("ij-rex-focus", sid) { it.focusWindow(sid, wid) }
            }
        }

        override fun contentAdded(event: ContentManagerEvent) {
            if (reorderingLocally.get()) return
            val movedWindowId = findWindowIdForContent(event.content) ?: return
            val cm = event.content.manager ?: return
            val orderedIds = cm.contents.mapNotNull { findWindowIdForContent(it) }
            engine.onIdeaTabMoved(movedWindowId, orderedIds) { sid, wid, beforeWid ->
                runOnBoundSession("ij-rex-move", sid) { it.moveWindow(sid, wid, beforeWid) }
            }
        }
    }

    init {
        val appBus = ApplicationManager.getApplication().messageBus.connect(this)
        appBus.subscribe(AppLifecycleListener.TOPIC, object : AppLifecycleListener {
            override fun appClosing() {
                shuttingDown.set(true)
            }

            override fun appWillBeClosed(isRestart: Boolean) {
                shuttingDown.set(true)
            }
        })
        appBus.subscribe(ProjectCloseListener.TOPIC, object : ProjectCloseListener {
            override fun projectClosingBeforeSave(project: Project) {
                if (project == this@RexProjectSessionService.project) shuttingDown.set(true)
            }

            override fun projectClosing(project: Project) {
                if (project == this@RexProjectSessionService.project) shuttingDown.set(true)
            }

            override fun projectClosed(project: Project) {
                if (project == this@RexProjectSessionService.project) shuttingDown.set(true)
            }
        })
    }

    @Volatile
    private var watcher: RexSessionEventWatcher? = null

    val targetSessionLabel: String
        get() = RexSessionNameFormatter.formatSessionLabel(
            prefix = RexSettings.getInstance().sessionPrefix,
            projectBasePath = project.basePath,
            projectName = project.name
        )

    private val engine: RexSessionSyncEngine by lazy {
        val state = RexProjectState.getInstance(project)
        RexSessionSyncEngine(
            targetSessionLabel = targetSessionLabel,
            initialBoundSessionId = state.boundSessionId,
            tabHost = this,
            onBoundSessionChanged = { newId -> state.boundSessionId = newId },
            onActiveSessionLabelChanged = { updateToolWindowCaption() }
        )
    }

    val boundSessionId: String?
        get() = engine.boundSessionId

    /**
     * Fetches the current Rex sessions in server order, or returns `null` when
     * the Rex backend is disabled or Rex Server cannot be reached.
     */
    fun fetchAvailableSessions(): List<RexSessionSummary>? {
        if (!RexSettings.getInstance().enabled) return null
        val socketPath = resolveSocketPath()
        return runCatching {
            RexControlClient.connect(socketPath, clientName = "ij-rex-sessions").use { client ->
                client.listSessions()
            }
        }.getOrNull()
    }

    fun initializeTerminalToolWindow(toolWindow: ToolWindow) {
        if (project.isDisposed) return
        ensureStartedAndRestore()
        updateToolWindowCaption()
        if (terminalSetupInstalled.compareAndSet(false, true)) {
            TerminalToolWindowManager.getInstance(project).addNewTerminalSetupHandler({ widget ->
                val command = widget.shellCommand ?: return@addNewTerminalSetupHandler
                val existing = toolWindow.contentManagerIfCreated
                    ?.contents
                    ?.mapNotNull { it.displayName?.takeIf(String::isNotBlank) }
                    ?: emptyList()
                val title = RexTabTitleResolver.resolveTitleFromLaunch(command, emptyMap(), existing)
                    ?: return@addNewTerminalSetupHandler
                RexTabTitleResolver.applyToTerminalTitle(widget.terminalTitle, title)
            }, this)
        }
    }

    fun openNewTab(
        contentManager: ContentManager? = null,
        explicitShell: String? = null,
        explicitTabTitle: String? = null,
        fallbackCommand: List<String>? = null
    ) {
        if (project.isDisposed) return
        val existingTitles = readExistingTabTitles(contentManager)
        val workingDir = runCatching {
            TerminalProjectOptionsProvider.getInstance(project).startingDirectory?.takeIf { it.isNotBlank() }
        }.getOrNull() ?: project.basePath

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread

            val settings = RexSettings.getInstance()
            val socketPath = resolveSocketPath()
            if (!settings.enabled || !RexSocketLocator.isSocketReachable(socketPath)) {
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val builder = TerminalToolWindowTabsManager.getInstance(project)
                        .createTabBuilder()
                        .requestFocus(true)
                    if (fallbackCommand != null) {
                        builder.shellCommand(fallbackCommand)
                    }
                    if (!explicitTabTitle.isNullOrBlank()) {
                        builder.tabName(explicitTabTitle)
                    }
                    if (contentManager != null) {
                        builder.contentManager(contentManager)
                    }
                    builder.createTab()
                }
                return@executeOnPooledThread
            }

            val tabTitle = if (!explicitTabTitle.isNullOrBlank()) {
                RexTabTitleResolver.deduplicateTitle(explicitTabTitle, existingTitles)
            } else {
                RexTabTitleResolver.nextTabTitle(existingTitles, workingDir, project.basePath)
            }
            val launch = RexLaunchOptions(shell = explicitShell?.trim()?.takeIf { it.isNotEmpty() })
            val pidFile = RexBridgeCommandBuilder.createTempPidFile()
            val binding = claimOrCreateWindow(socketPath, workingDir, tabTitle, launch)

            val effectiveTitle: String
            val bridgeCommand: List<String>
            val envVars = linkedMapOf(
                "IJ_REX_BRIDGE" to "1",
                RexShellExecOptionsCustomizer.ENV_PID_FILE to pidFile.toString()
            )

            if (binding != null) {
                effectiveTitle = binding.label.ifBlank { tabTitle }
                bridgeCommand = RexBridgeCommandBuilder.buildAttachCommand(
                    javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
                    classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
                    socketPath = socketPath,
                    sessionId = binding.sessionId,
                    blockId = binding.blockId,
                    pidFile = pidFile
                )
                envVars[ENV_WINDOW_ID] = binding.windowId
            } else {
                effectiveTitle = tabTitle
                bridgeCommand = RexBridgeCommandBuilder.buildNewTabCommand(
                    javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
                    classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
                    socketPath = socketPath,
                    sessionLabel = targetSessionLabel,
                    workingDirectory = workingDir,
                    windowLabel = tabTitle,
                    explicitCommand = null,
                    pidFile = pidFile,
                    shell = launch.shell
                )
            }
            envVars[RexTabTitleResolver.ENV_TAB_TITLE] = effectiveTitle

            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val builder = TerminalToolWindowTabsManager.getInstance(project)
                    .createTabBuilder()
                    .workingDirectory(workingDir)
                    .tabName(effectiveTitle)
                    .shellCommand(bridgeCommand)
                    .envVariables(envVars)
                    .requestFocus(true)
                if (contentManager != null) {
                    builder.contentManager(contentManager)
                }
                val tab = builder.createTab()
                if (binding != null) {
                    registerIdeaTab(binding.windowId, tab, pidFile = pidFile)
                }
                RexTabTitleResolver.applyToTerminalTitle(tab.view.title, effectiveTitle)
            }
        }
    }

    fun createAndSwitchSession(label: String) {
        if (project.isDisposed || !RexSettings.getInstance().enabled) return
        startWatcherIfNeeded()
        submitSessionOperation("ij-rex-create-session", RexBundle.message("rex.error.session.new.title")) { client ->
            engine.createAndSwitchSession(client, label, defaultCwd = project.basePath)
        }
    }

    fun renameSession(sessionId: String, newLabel: String) {
        submitSessionOperation("ij-rex-session-rename", RexBundle.message("rex.error.session.rename.title")) { client ->
            engine.renameSession(client, sessionId, newLabel)
        }
    }

    fun destroySession(sessionId: String) {
        submitSessionOperation("ij-rex-destroy-session", RexBundle.message("rex.error.session.kill.title")) { client ->
            engine.destroySession(client, sessionId)
        }
    }

    fun switchToSession(sessionId: String) {
        if (project.isDisposed || !RexSettings.getInstance().enabled) return
        startWatcherIfNeeded()
        submitSessionOperation("ij-rex-switch", RexBundle.message("rex.error.session.switch.title")) { client ->
            engine.switchSession(client, sessionId, defaultCwd = project.basePath)
        }
    }

    private fun submitSessionOperation(
        clientName: String,
        errorTitle: String,
        action: (RexControlClient) -> Unit
    ) {
        if (shuttingDown.get() || project.isDisposed || !RexSettings.getInstance().enabled) return
        sessionOpExecutor.execute {
            if (shuttingDown.get() || project.isDisposed || !RexSettings.getInstance().enabled) return@execute
            runCatching {
                RexControlClient.connect(resolveSocketPath(), clientName = clientName).use { client ->
                    action(client)
                }
            }.onFailure { err ->
                LOG.warn("$errorTitle: ${err.message}", err)
                ApplicationManager.getApplication().invokeLater {
                    if (!shuttingDown.get() && !project.isDisposed) {
                        Messages.showErrorDialog(project, err.message ?: errorTitle, errorTitle)
                    }
                }
            }
        }
    }

    fun updateToolWindowCaption() {
        val desired = RexToolWindowCaption.format(rexEnabled = RexSettings.getInstance().enabled)
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return@invokeLater
            if (toolWindow.stripeTitle != desired) {
                toolWindow.stripeTitle = desired
            }
        }
    }

    fun ensureStartedAndRestore() {
        if (project.isDisposed || !RexSettings.getInstance().enabled) return
        startWatcherIfNeeded()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread
            val socketPath = resolveSocketPath()
            if (!RexSocketLocator.isSocketReachable(socketPath)) return@executeOnPooledThread
            runCatching {
                RexControlClient.connect(socketPath, clientName = "ij-rex-sync").use { client ->
                    engine.restoreUnattachedWindows(client)
                }
            }
        }
    }

    fun claimOrCreateWindow(
        socketPath: Path,
        cwd: String?,
        requestedLabel: String,
        launch: RexLaunchOptions = RexLaunchOptions()
    ): RexWindowBinding? {
        startWatcherIfNeeded()
        return runCatching {
            RexControlClient.connect(socketPath, clientName = "ij-rex-launcher").use { client ->
                engine.claimOrCreateWindowForIdeaTab(
                    control = client,
                    cwd = cwd,
                    requestedLabel = requestedLabel,
                    launch = launch
                )
            }
        }.getOrNull()
    }

    fun registerIdeaTab(
        windowId: String,
        tab: TerminalToolWindowTab,
        pidFile: Path? = null,
        fallbackPid: Long? = null
    ) {
        val previousTab = windowTabs.put(windowId, tab)
        if (pidFile != null || fallbackPid != null) {
            windowPidInfo[windowId] = pidFile to fallbackPid
        }
        if (previousTab !== tab) {
            tab.content.manager?.let { ensureContentManagerListener(it) }
            val tabDisposable = Disposer.newDisposable("ij-rex-tab-$windowId")
            trackDisposable(tabDisposable)
            tab.view.title.addTitleListener(
                object : TerminalTitleListener {
                    override fun onTitleChanged(terminalTitle: TerminalTitle) {
                        if (windowTabs[windowId] !== tab) return
                        val userTitle = terminalTitle.userDefinedTitle?.takeIf { it.isNotBlank() } ?: return
                        engine.onIdeaTabRenamed(windowId, userTitle) { sid, wid, label ->
                            runOnBoundSession("ij-rex-rename", sid) { it.setWindowLabel(sid, wid, label) }
                        }
                    }
                },
                tabDisposable
            )
            Disposer.register(tab.content, tabDisposable)
            Disposer.register(tabDisposable) {
                trackedDisposables.remove(tabDisposable)
                // Only treat as a user-initiated close if this exact tab is still the active mapping
                // (prevents detached tabs from a session switch from closing windows on Rex Server)
                val wasActiveTab = windowTabs.remove(windowId, tab)
                if (!wasActiveTab) return@register
                windowPidInfo.remove(windowId)
                val app = ApplicationManager.getApplication()
                val isClosing = shuttingDown.get() || project.isDisposed || app.isDisposed
                engine.onIdeaTabClosed(windowId, isShuttingDown = isClosing) { sid, wid ->
                    runOnBoundSession("ij-rex-close", sid) { it.closeWindow(sid, wid) }
                }
            }
        }
    }

    internal fun trackDisposable(disposable: Disposable) {
        trackedDisposables.add(disposable)
        Disposer.register(disposable) {
            trackedDisposables.remove(disposable)
        }
    }

    fun findWindowIdForBlock(blockId: String): String? = engine.findWindowIdForBlock(blockId)

    override fun openAttachedTab(
        sessionId: String,
        windowId: String,
        blockId: String,
        title: String,
        focus: Boolean
    ) {
        val socketPath = resolveSocketPath()
        val pidFile = RexBridgeCommandBuilder.createTempPidFile()
        val attachCommand = RexBridgeCommandBuilder.buildAttachCommand(
            javaExecutable = RexBridgeCommandBuilder.resolveRuntimeJavaExecutable(),
            classpath = RexBridgeCommandBuilder.resolveRuntimeClasspath(),
            socketPath = socketPath,
            sessionId = sessionId,
            blockId = blockId,
            pidFile = pidFile
        )
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            if (engine.boundSessionId != sessionId) return@invokeLater
            if (windowTabs.containsKey(windowId)) return@invokeLater
            val tabsManager = TerminalToolWindowTabsManager.getInstance(project)
            val tab = tabsManager.createTabBuilder()
                .workingDirectory(project.basePath)
                .tabName(title)
                .shellCommand(attachCommand)
                .envVariables(
                    mapOf(
                        "IJ_REX_BRIDGE" to "1",
                        RexTabTitleResolver.ENV_TAB_TITLE to title,
                        RexShellExecOptionsCustomizer.ENV_PID_FILE to pidFile.toString(),
                        ENV_WINDOW_ID to windowId
                    )
                )
                .requestFocus(focus)
                .createTab()
            registerIdeaTab(windowId, tab, pidFile = pidFile)
            RexTabTitleResolver.applyServerTitle(tab.view.title, title)
        }
    }

    override fun renameTab(windowId: String, newTitle: String) = withValidTabOnEdt(windowId) { tab ->
        RexTabTitleResolver.applyServerTitle(tab.view.title, newTitle)
    }

    override fun focusTab(windowId: String) = withValidTabOnEdt(windowId) { tab ->
        val cm = tab.content.manager ?: return@withValidTabOnEdt
        if (cm.selectedContent !== tab.content) {
            cm.setSelectedContent(tab.content, false)
        }
    }

    override fun reorderTabs(orderedWindowIds: List<String>) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val desiredContents = orderedWindowIds.mapNotNull { windowTabs[it]?.content?.takeIf(Content::isValid) }
            if (desiredContents.size <= 1) return@invokeLater
            val cm = desiredContents.first().manager ?: return@invokeLater
            val desiredSet = desiredContents.toSet()
            val currentContents = cm.contents.filter { it in desiredSet }
            if (currentContents == desiredContents) return@invokeLater

            val selected = cm.selectedContent
            reorderingLocally.set(true)
            try {
                desiredContents.forEachIndexed { targetIndex, content ->
                    if (cm.getIndexOfContent(content) != targetIndex) {
                        executeContentOperationSilently(content) {
                            cm.removeContent(content, false)
                            cm.addContent(content, targetIndex.coerceAtMost(cm.contentCount))
                        }
                    }
                }
                if (selected != null && selected.isValid && cm.selectedContent !== selected) {
                    cm.setSelectedContent(selected, false)
                }
            } finally {
                reorderingLocally.set(false)
            }
        }
    }

    private fun withValidTabOnEdt(windowId: String, action: (TerminalToolWindowTab) -> Unit) {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val tab = windowTabs[windowId] ?: return@invokeLater
            if (!tab.content.isValid) return@invokeLater
            action(tab)
        }
    }

    override fun closeTab(windowId: String) {
        val tab = windowTabs.remove(windowId) ?: return
        val pidInfo = windowPidInfo.remove(windowId)
        ApplicationManager.getApplication().executeOnPooledThread {
            // Ensure the bridge process exits BEFORE closing the IDEA tab so IDEA never
            // pops up the "Process 'Terminal ...' Is Running - Terminate?" modal dialog.
            RexBridgeProcessTerminator.terminateAndWait(
                pidFile = pidInfo?.first,
                fallbackPid = pidInfo?.second,
                timeoutMs = 1500L
            )
            // Brief grace period for IDEA's closeOnProcessTermination to auto-close cleanly
            runCatching { Thread.sleep(80) }
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                if (!tab.content.isValid) return@invokeLater
                runCatching {
                    TerminalToolWindowTabsManager.getInstance(project).closeTab(tab)
                }
            }
        }
    }

    private fun startWatcherIfNeeded() {
        if (!watcherStarted.compareAndSet(false, true)) return
        val newWatcher = RexSessionEventWatcher(
            socketPathProvider = { resolveSocketPath() },
            onConnected = {
                val socketPath = resolveSocketPath()
                runCatching {
                    RexControlClient.connect(socketPath, clientName = "ij-rex-resync").use { client ->
                        engine.restoreUnattachedWindows(client)
                    }
                }
            },
            onEvent = { event ->
                if (!project.isDisposed && RexSettings.getInstance().enabled) {
                    engine.onServerEvent(event) { sid -> fetchSessionView(sid) }
                }
            }
        )
        watcher = newWatcher
        newWatcher.start()
    }

    private fun fetchSessionView(sessionId: String): RexSessionView? {
        val socketPath = resolveSocketPath()
        if (!RexSocketLocator.isSocketReachable(socketPath)) return null
        return runCatching {
            RexControlClient.connect(socketPath, clientName = "ij-rex-view").use { client ->
                client.attachSession(sessionId)
            }
        }.getOrNull()
    }

    private fun runOnBoundSession(clientName: String, sessionId: String, action: (RexControlClient) -> Unit) {
        val socketPath = resolveSocketPath()
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!RexSocketLocator.isSocketReachable(socketPath)) return@executeOnPooledThread
            runCatching {
                RexControlClient.connect(socketPath, clientName = clientName).use { client ->
                    client.attachSession(sessionId)
                    action(client)
                }
            }
        }
    }

    private fun ensureContentManagerListener(contentManager: ContentManager) {
        if (observedManagers.add(contentManager)) {
            contentManager.addContentManagerListener(tabManagerListener)
        }
    }

    private fun readExistingTabTitles(contentManager: ContentManager?): Collection<String> {
        val cm = contentManager
            ?: ToolWindowManager.getInstance(project).getToolWindow("Terminal")?.contentManagerIfCreated
            ?: return emptyList()
        return cm.contents.mapNotNull { it.displayName?.takeIf(String::isNotBlank) }
    }

    private fun findWindowIdForContent(content: Content): String? =
        windowTabs.entries.firstOrNull { it.value.content === content }?.key

    private fun resolveSocketPath(): Path =
        RexSocketLocator.resolveSocketPath(RexSettings.getInstance().customSocketPath)

    override fun dispose() {
        shuttingDown.set(true)
        sessionOpExecutor.shutdown()
        runCatching { watcher?.close() }
        watcher = null
        synchronized(observedManagers) {
            observedManagers.forEach { runCatching { it.removeContentManagerListener(tabManagerListener) } }
            observedManagers.clear()
        }
        windowTabs.clear()
        windowPidInfo.clear()
        val toDispose = trackedDisposables.toList()
        trackedDisposables.clear()
        toDispose.forEach { runCatching { Disposer.dispose(it) } }
        if (!project.isDisposed) {
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return@invokeLater
                if (toolWindow.stripeTitle == RexToolWindowCaption.REX_CAPTION) {
                    toolWindow.stripeTitle = RexToolWindowCaption.DEFAULT_CAPTION
                }
            }
        }
    }

    companion object {
        private val LOG = Logger.getInstance(RexProjectSessionService::class.java)
        const val ENV_WINDOW_ID = "IJ_REX_WINDOW_ID"

        fun getInstance(project: Project): RexProjectSessionService =
            project.getService(RexProjectSessionService::class.java)

        internal inline fun executeContentOperationSilently(content: Content, operation: () -> Unit) {
            content.putUserData(Content.TEMPORARY_REMOVED_KEY, true)
            try {
                operation()
            } finally {
                content.putUserData(Content.TEMPORARY_REMOVED_KEY, null)
            }
        }
    }
}
