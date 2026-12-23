package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.RexBundle
import com.github.nordcoderd.ijrex.protocol.RexSessionSummary
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPromoter
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.PlatformDataKeys
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.util.PopupUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.util.ui.EmptyIcon
import org.jetbrains.plugins.terminal.TerminalToolWindowManager
import org.jetbrains.plugins.terminal.ui.OpenPredefinedTerminalActionProvider
import java.awt.Point

object RexToolWindowCaption {
    const val REX_CAPTION = "Rex"
    const val DEFAULT_CAPTION = "Terminal"

    fun format(rexEnabled: Boolean): String =
        if (rexEnabled) REX_CAPTION else DEFAULT_CAPTION
}

object RexSessionDropdownBuilder {

    fun displayName(session: RexSessionSummary): String =
        session.label.trim().ifEmpty { session.sessionId }

    fun buildPopupItems(
        sessionsHeader: String,
        sessionActions: List<AnAction>,
        sessionManagementActions: List<AnAction> = emptyList(),
        shellActions: List<AnAction>,
        customActions: List<AnAction>,
        settingsAction: AnAction?
    ): List<AnAction> = buildList {
        val hasRexSection = sessionActions.isNotEmpty() || sessionManagementActions.isNotEmpty()
        if (hasRexSection) {
            add(Separator.create(sessionsHeader))
            addAll(sessionActions)
            if (sessionActions.isNotEmpty() && sessionManagementActions.isNotEmpty()) {
                add(Separator.create())
            }
            addAll(sessionManagementActions)
            if (shellActions.isNotEmpty() || customActions.isNotEmpty()) {
                add(Separator.create())
            }
        }
        addAll(shellActions)
        addAll(customActions)
        if (settingsAction != null) {
            if (hasRexSection || shellActions.isNotEmpty() || customActions.isNotEmpty()) {
                add(Separator.create())
            }
            add(settingsAction)
        }
    }
}

class RexTerminalNewTabAction : DumbAwareAction(
    RexBundle.message("rex.action.newTab.text"),
    RexBundle.message("rex.action.newTab.description"),
    AllIcons.General.Add
), ActionPromoter {

    override fun promote(actions: List<AnAction>, context: DataContext): List<AnAction> = listOf(this)

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun update(e: AnActionEvent) {
        val toolWindow = e.getData(PlatformDataKeys.TOOL_WINDOW)
        e.presentation.isEnabled = e.project != null && TerminalToolWindowManager.isTerminalToolWindow(toolWindow)
    }

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val contentManager = e.getData(PlatformDataKeys.TOOL_WINDOW_CONTENT_MANAGER)
        RexProjectSessionService.getInstance(project).openNewTab(contentManager = contentManager)
    }
}

class RexTerminalNewPredefinedSessionAction : DumbAwareAction() {

    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val toggleComponent = e.inputEvent?.component
        val popupPoint = toggleComponent?.let { RelativePoint(it, Point(0, it.height)) }
        val dataContext = e.dataContext

        ApplicationManager.getApplication().executeOnPooledThread {
            if (project.isDisposed) return@executeOnPooledThread

            val sessionService = RexProjectSessionService.getInstance(project)
            val sessions = sessionService.fetchAvailableSessions()
            val activeSessionId = sessionService.boundSessionId
            val sessionActions = sessions.orEmpty().map { session ->
                SwitchRexSessionAction(
                    session = session,
                    isActive = session.sessionId == activeSessionId
                )
            }
            val sessionManagementActions = buildList {
                if (sessions != null) {
                    add(NewRexSessionAction())
                    sessions.firstOrNull { it.sessionId == activeSessionId }?.let { activeSession ->
                        add(RenameRexSessionAction(activeSession.sessionId, activeSession.label))
                        add(KillRexSessionAction(activeSession.sessionId, RexSessionDropdownBuilder.displayName(activeSession)))
                    }
                }
            }

            val shellActions = detectShellActions()
            val customActions = runCatching {
                OpenPredefinedTerminalActionProvider.collectAll(project)
            }.getOrDefault(emptyList())
            val settingsAction = ActionManager.getInstance().getAction("Terminal.Settings")

            val popupItems = RexSessionDropdownBuilder.buildPopupItems(
                sessionsHeader = RexBundle.message("rex.dropdown.sessions.title"),
                sessionActions = sessionActions,
                sessionManagementActions = sessionManagementActions,
                shellActions = shellActions,
                customActions = customActions,
                settingsAction = settingsAction
            )

            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed) return@invokeLater
                val group = DefaultActionGroup().apply { addAll(popupItems) }
                val popup = JBPopupFactory.getInstance().createActionGroupPopup(
                    null,
                    group,
                    dataContext,
                    false,
                    true,
                    false,
                    null,
                    -1,
                    null
                )
                if (popupPoint != null) {
                    popup.show(popupPoint)
                } else {
                    popup.showInFocusCenter()
                }
                if (toggleComponent != null) {
                    PopupUtil.setPopupToggleComponent(popup, toggleComponent)
                }
            }
        }
    }

    private fun detectShellActions(): List<AnAction> {
        val allShells = RexLocalShellDetector.detectLocalShells()
        val byName = allShells.groupBy { it.name }
        return byName.flatMap { (_, infos) ->
            if (infos.size > 1) {
                infos.map { info ->
                    val label = "${info.name} (${info.path})"
                    OpenShellTabAction(label, info.path, info.options)
                }
            } else {
                val info = infos.first()
                listOf(OpenShellTabAction(info.name, info.path, info.options))
            }
        }
    }

    private class SwitchRexSessionAction(
        private val session: RexSessionSummary,
        isActive: Boolean
    ) : DumbAwareAction(
        RexSessionDropdownBuilder.displayName(session),
        RexBundle.message("rex.dropdown.session.switch.description", RexSessionDropdownBuilder.displayName(session)),
        if (isActive) AllIcons.Actions.Checked else EmptyIcon.ICON_16
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            RexProjectSessionService.getInstance(project).switchToSession(session.sessionId)
        }
    }

    private class NewRexSessionAction : DumbAwareAction(
        RexBundle.message("rex.dropdown.session.new.text"),
        RexBundle.message("rex.dropdown.session.new.description"),
        AllIcons.General.Add
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            val label = Messages.showInputDialog(
                project,
                RexBundle.message("rex.dialog.session.new.message"),
                RexBundle.message("rex.dialog.session.new.title"),
                null
            ) ?: return
            RexProjectSessionService.getInstance(project).createAndSwitchSession(label)
        }
    }

    private class RenameRexSessionAction(
        private val sessionId: String,
        private val currentLabel: String
    ) : DumbAwareAction(
        RexBundle.message("rex.dropdown.session.rename.text"),
        RexBundle.message("rex.dropdown.session.rename.description"),
        AllIcons.Actions.Edit
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            val newLabel = Messages.showInputDialog(
                project,
                RexBundle.message("rex.dialog.session.rename.message"),
                RexBundle.message("rex.dialog.session.rename.title"),
                null,
                currentLabel,
                null
            ) ?: return
            RexProjectSessionService.getInstance(project).renameSession(sessionId, newLabel)
        }
    }

    private class KillRexSessionAction(
        private val sessionId: String,
        private val currentLabel: String
    ) : DumbAwareAction(
        RexBundle.message("rex.dropdown.session.kill.text"),
        RexBundle.message("rex.dropdown.session.kill.description"),
        AllIcons.Actions.Cancel
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            val choice = Messages.showYesNoDialog(
                project,
                RexBundle.message("rex.dialog.session.kill.message", currentLabel),
                RexBundle.message("rex.dialog.session.kill.title"),
                Messages.getWarningIcon()
            )
            if (choice == Messages.YES) {
                RexProjectSessionService.getInstance(project).destroySession(sessionId)
            }
        }
    }

    private class OpenShellTabAction(
        private val presentableName: String,
        private val shellPath: String,
        private val shellOptions: List<String>
    ) : DumbAwareAction(
        presentableName,
        null,
        if (shellPath.endsWith("wsl.exe", ignoreCase = true)) AllIcons.RunConfigurations.Wsl else null
    ) {
        override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

        override fun actionPerformed(e: AnActionEvent) {
            val project = e.project ?: return
            val contentManager = e.getData(PlatformDataKeys.TOOL_WINDOW_CONTENT_MANAGER)
            RexProjectSessionService.getInstance(project).openNewTab(
                contentManager = contentManager,
                explicitShell = shellPath,
                explicitTabTitle = presentableName,
                fallbackCommand = listOf(shellPath) + shellOptions
            )
        }
    }
}
