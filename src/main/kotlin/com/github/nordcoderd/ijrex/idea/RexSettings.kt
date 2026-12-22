package com.github.nordcoderd.ijrex.idea

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@Service(Service.Level.APP)
@State(name = "IjRexSettings", storages = [Storage("ij-rex.xml")])
class RexSettings : PersistentStateComponent<RexSettings.State> {

    data class State(
        var enabled: Boolean = true,
        var customSocketPath: String = "",
        var sessionPrefix: String = "ij"
    )

    private var myState = State()

    var enabled: Boolean
        get() = myState.enabled
        set(value) {
            myState.enabled = value
        }

    var customSocketPath: String
        get() = myState.customSocketPath
        set(value) {
            myState.customSocketPath = value
        }

    var sessionPrefix: String
        get() = myState.sessionPrefix
        set(value) {
            myState.sessionPrefix = value
        }

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        fun getInstance(): RexSettings =
            ApplicationManager.getApplication().getService(RexSettings::class.java)
    }
}
