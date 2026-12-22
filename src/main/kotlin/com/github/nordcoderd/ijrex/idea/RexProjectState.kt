package com.github.nordcoderd.ijrex.idea

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.components.StoragePathMacros
import com.intellij.openapi.project.Project

@Service(Service.Level.PROJECT)
@State(name = "IjRexProjectState", storages = [Storage(StoragePathMacros.WORKSPACE_FILE)])
class RexProjectState : PersistentStateComponent<RexProjectState.State> {

    data class State(
        var boundSessionId: String? = null
    )

    private var myState = State()

    var boundSessionId: String?
        get() = myState.boundSessionId
        set(value) {
            myState.boundSessionId = value
        }

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    companion object {
        fun getInstance(project: Project): RexProjectState =
            project.getService(RexProjectState::class.java)
    }
}
