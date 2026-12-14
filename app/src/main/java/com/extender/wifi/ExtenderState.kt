package com.extender.wifi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class Phase { STOPPED, STARTING, RUNNING, ERROR }

data class ExtenderUiState(
    val phase: Phase = Phase.STOPPED,
    val groupName: String = "",
    val passphrase: String = "",
    val gatewayIp: String = "",
    val proxyPort: Int = Prefs.PROXY_PORT,
    val dnsPort: Int = Prefs.DNS_PORT,
    val clients: Int = 0,
    val activeConnections: Int = 0,
    val bytesUp: Long = 0L,
    val bytesDown: Long = 0L,
    val speedUp: Long = 0L,
    val speedDown: Long = 0L,
    val upstream: String = "",
    val message: String = ""
)

object ExtenderState {
    private val _state = MutableStateFlow(ExtenderUiState())
    val state: StateFlow<ExtenderUiState> = _state.asStateFlow()

    fun modify(block: (ExtenderUiState) -> ExtenderUiState) {
        _state.update(block)
    }

    fun reset() {
        _state.value = ExtenderUiState()
    }
}
