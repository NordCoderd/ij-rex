package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.RexBundle
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ex.ToolWindowEx
import org.jetbrains.plugins.terminal.TerminalToolWindowInitializer
import org.jetbrains.plugins.terminal.TerminalToolWindowManager

class ToggleRexBackendAction : ToggleAction(
    RexBundle.message("rex.action.toggle.text"),
    RexBundle.message("rex.action.toggle.description"),
    null
), DumbAware {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun isSelected(e: AnActionEvent): Boolean = RexSettings.getInstance().enabled

    override fun setSelected(e: AnActionEvent, state: Boolean) {
        RexSettings.getInstance().enabled = state
        e.project?.let { RexProjectSessionService.getInstance(it).updateToolWindowCaption() }
    }
}

class RexTerminalToolWindowInitializer : TerminalToolWindowInitializer {
    override fun initialize(toolWindow: ToolWindow) {
        val toolWindowEx = toolWindow as? ToolWindowEx ?: return
        val group = ActionManager.getInstance().getAction("IjRex.TerminalActions") as? DefaultActionGroup
        if (group != null) {
            toolWindowEx.setAdditionalGearActions(group)
        }

        val project = toolWindowEx.project
        val sessionService = RexProjectSessionService.getInstance(project)
        sessionService.ensureStartedAndRestore()
        sessionService.updateToolWindowCaption()
        TerminalToolWindowManager.getInstance(project).addNewTerminalSetupHandler({ widget ->
            val command = widget.shellCommand ?: return@addNewTerminalSetupHandler
            val existing = toolWindow.contentManagerIfCreated
                ?.contents
                ?.mapNotNull { it.displayName?.takeIf(String::isNotBlank) }
                ?: emptyList()
            val title = RexTabTitleResolver.resolveTitleFromLaunch(command, emptyMap(), existing)
                ?: return@addNewTerminalSetupHandler
            RexTabTitleResolver.applyToTerminalTitle(widget.terminalTitle, title)
        }, toolWindow.disposable)
    }
}
