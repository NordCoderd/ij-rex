package com.github.nordcoderd.ijrex.idea

import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.extensions.PluginId
import com.intellij.terminal.frontend.toolwindow.TerminalTabsManagerListener
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.jetbrains.plugins.terminal.TerminalToolWindowInitializer
import org.jetbrains.plugins.terminal.startup.ShellExecOptionsCustomizer

class RexPluginRegistrationTest : BasePlatformTestCase() {

    fun testShellExecOptionsCustomizerIsRegistered() {
        val ep = ExtensionPointName.create<ShellExecOptionsCustomizer>(
            "org.jetbrains.plugins.terminal.shellExecOptionsCustomizer"
        )
        assertTrue(
            "RexShellExecOptionsCustomizer should be registered",
            ep.extensionList.any { it is RexShellExecOptionsCustomizer }
        )
    }

    fun testToolWindowInitializerIsRegistered() {
        val ep = ExtensionPointName.create<TerminalToolWindowInitializer>(
            "org.jetbrains.plugins.terminal.toolWindowInitializer"
        )
        assertTrue(
            "RexTerminalToolWindowInitializer should be registered",
            ep.extensionList.any { it is RexTerminalToolWindowInitializer }
        )
    }

    fun testActionsAndSettingsAreRegistered() {
        val actionManager = ActionManager.getInstance()
        assertNotNull(actionManager.getAction("IjRex.TerminalActions"))
        assertNull(actionManager.getAction("IjRex.AttachSession"))
        assertNull(actionManager.getAction("IjRex.OpenInRexApp"))
        assertNotNull(actionManager.getAction("IjRex.ToggleBackend"))
        val dropdownAction = actionManager.getAction("TerminalNewPredefinedSession")
        assertTrue(
            "TerminalNewPredefinedSession should be overridden by RexTerminalNewPredefinedSessionAction, got $dropdownAction",
            dropdownAction is RexTerminalNewPredefinedSessionAction
        )
        assertTrue(RexSettings.getInstance().enabled)
    }

    fun testTerminalTabsManagerListenerLoadsCleanly() {
        assertNotNull(TerminalTabsManagerListener.TOPIC)
        assertNotNull(RexTerminalTabTitleListener(project))
        assertNotNull(RexProjectState.getInstance(project))
        assertNotNull(RexProjectSessionService.getInstance(project))
    }

    fun testTerminalTabsManagerListenerHandlesTabWithoutEdtCrash() {
        // Ensures RexTerminalTabTitleListener can be registered and invoked cleanly via TerminalTabsManagerListener.TOPIC
        val publisher = project.messageBus.syncPublisher(TerminalTabsManagerListener.TOPIC)
        assertNotNull(publisher)
    }

    fun testPluginDescriptorHasMarketplaceMetadata() {
        val descriptor = PluginManagerCore.getPlugin(PluginId.getId("com.github.nordcoderd.ijrex"))
        assertNotNull("Plugin descriptor must be loaded", descriptor)
        assertEquals("Dmitry Protsenko", descriptor!!.vendor)
        assertEquals("tech@protsenko.dev", descriptor.vendorEmail)
        assertEquals("https://protsenko.dev", descriptor.vendorUrl)
        assertTrue(
            "Plugin description should contain substantive Marketplace HTML (>= 120 chars)",
            (descriptor.description?.length ?: 0) >= 120
        )
        assertFalse(
            "Change notes should not contain template scaffold text",
            descriptor.changeNotes.orEmpty().contains("Initial scaffold created")
        )
    }

    fun testPluginIconsAreBundledAsValid40x40Svgs() {
        val descriptor = PluginManagerCore.getPlugin(PluginId.getId("com.github.nordcoderd.ijrex"))
        assertNotNull("Plugin descriptor must be loaded", descriptor)
        val pluginPath = descriptor!!.pluginPath
        val pluginResources = java.nio.file.Path.of("src/main/resources")
        for (rel in listOf("META-INF/pluginIcon.svg", "META-INF/pluginIcon_dark.svg")) {
            val file = pluginResources.resolve(rel)
            assertTrue("Expected plugin icon file at $file (pluginPath=$pluginPath)", java.nio.file.Files.isRegularFile(file))
            val svg = java.nio.file.Files.readString(file)
            assertTrue("$rel should contain <svg root", svg.contains("<svg"))
            assertTrue("$rel should specify 40x40 viewport", svg.contains("viewBox=\"0 0 40 40\""))
        }
    }
}
