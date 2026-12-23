package com.github.nordcoderd.ijrex.idea

import com.github.nordcoderd.ijrex.RexBundle
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.startup.ProjectActivity
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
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

class RexTerminalToolWindowListener(
    private val project: Project
) : ToolWindowManagerListener {

    override fun toolWindowsRegistered(ids: MutableList<String>, toolWindowManager: ToolWindowManager) {
        if ("Terminal" !in ids) return
        val sessionService = RexProjectSessionService.getInstance(project)
        sessionService.updateToolWindowCaption()
        val toolWindow = toolWindowManager.getToolWindow("Terminal") ?: return
        if (toolWindow.isVisible || toolWindow.contentManagerIfCreated != null) {
            sessionService.initializeTerminalToolWindow(toolWindow)
        }
    }

    override fun toolWindowShown(toolWindow: ToolWindow) {
        if (!TerminalToolWindowManager.isTerminalToolWindow(toolWindow)) return
        RexProjectSessionService.getInstance(project).initializeTerminalToolWindow(toolWindow)
    }
}

class RexProjectStartupActivity : ProjectActivity {
    override suspend fun execute(project: Project) {
        if (project.isDisposed) return
        val sessionService = RexProjectSessionService.getInstance(project)
        sessionService.updateToolWindowCaption()
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow("Terminal") ?: return
        if (toolWindow.isVisible || toolWindow.contentManagerIfCreated != null) {
            sessionService.initializeTerminalToolWindow(toolWindow)
        }
    }
}
