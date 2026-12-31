package com.github.nordcoderd.ijrex.idea

import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.IdeFrame
import com.intellij.terminal.frontend.toolwindow.TerminalTabsManagerListener
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTab
import com.intellij.terminal.frontend.toolwindow.TerminalToolWindowTabsManager
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import kotlinx.coroutines.launch
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.nio.file.Path

class RexTerminalTabTitleListener(
    private val project: Project
) : TerminalTabsManagerListener {

    override fun tabAdded(tab: TerminalToolWindowTab) {
        tab.view.coroutineScope.launch {
            val startup = runCatching { tab.view.startupOptionsDeferred.await() }.getOrNull() ?: return@launch
            val pidFile = RexBridgeCommandBuilder.extractPidFile(startup.shellCommand)
                ?: startup.envVariables[RexShellExecOptionsCustomizer.ENV_PID_FILE]
                    ?.takeIf { it.isNotBlank() }
                    ?.let(Path::of)
            val fallbackPid = startup.pid
            val sessionService = RexProjectSessionService.getInstance(project)
            val windowId = startup.envVariables[RexProjectSessionService.ENV_WINDOW_ID]
                ?.takeIf { it.isNotBlank() }
                ?: RexBridgeCommandBuilder.extractFlagValue(startup.shellCommand, "--block-id")
                    ?.let { sessionService.findWindowIdForBlock(it) }

            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || !tab.content.isValid) return@invokeLater

                val existingTitles = runCatching {
                    TerminalToolWindowTabsManager.getInstance(project)
                        .tabs
                        .filter { it !== tab }
                        .mapNotNull { it.view.title.buildTitle().takeIf(String::isNotBlank) }
                }.getOrDefault(emptyList())

                val rexTitle = RexTabTitleResolver.resolveTitleFromLaunch(
                    command = startup.shellCommand,
                    env = startup.envVariables,
                    existingTitles = existingTitles
                ) ?: return@invokeLater

                RexTabTitleResolver.applyToTerminalTitle(tab.view.title, rexTitle)

                if (windowId != null) {
                    if (!sessionService.registerIdeaTab(windowId, tab, pidFile, fallbackPid)) return@invokeLater
                }

                installFocusSyncOnEdt(sessionService, tab, pidFile, fallbackPid)
            }
        }
    }

    private fun installFocusSyncOnEdt(
        sessionService: RexProjectSessionService,
        tab: TerminalToolWindowTab,
        pidFile: Path?,
        fallbackPid: Long?
    ) {
        val os = System.getProperty("os.name").orEmpty().lowercase()
        if (!os.contains("mac") && !os.contains("linux")) return

        fun signalBridge() {
            ApplicationManager.getApplication().executeOnPooledThread {
                val pid = RexBridgeProcessTerminator.readPid(pidFile) ?: fallbackPid ?: return@executeOnPooledThread
                runCatching {
                    ProcessBuilder("/bin/kill", "-USR1", pid.toString()).start().waitFor()
                }
            }
        }

        val syncDisposable = Disposer.newDisposable("ij-rex-focus-sync")
        sessionService.trackDisposable(syncDisposable)
        Disposer.register(tab.content, syncDisposable)

        // 1. Focus inside IDEA (editor -> terminal click)
        val targetComponent = tab.view.preferredFocusableComponent
        val focusListener = object : FocusAdapter() {
            override fun focusGained(e: FocusEvent?) = signalBridge()
        }
        targetComponent.addFocusListener(focusListener)

        // 2. Switching back to IDEA from another macOS app (e.g. Rex.app via Cmd+Tab)
        val busConnection = ApplicationManager.getApplication().messageBus.connect(syncDisposable)
        busConnection.subscribe(ApplicationActivationListener.TOPIC, object : ApplicationActivationListener {
            override fun applicationActivated(ideFrame: IdeFrame) {
                if (ideFrame.project == project && tab.content.manager?.selectedContent == tab.content) {
                    signalBridge()
                }
            }
        })

        // 3. Switching between tabs in the Terminal tool window
        val contentManager = tab.content.manager
        val tabSelectionListener = object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                if (event.operation == ContentManagerEvent.ContentOperation.add && event.content == tab.content) {
                    signalBridge()
                }
            }
        }
        contentManager?.addContentManagerListener(tabSelectionListener)

        Disposer.register(syncDisposable) {
            targetComponent.removeFocusListener(focusListener)
            contentManager?.removeContentManagerListener(tabSelectionListener)
        }
    }
}
