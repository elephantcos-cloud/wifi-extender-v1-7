package com.extender.wifi

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class ClientPhase { STOPPED, CONNECTING, CONNECTED, ERROR }

data class ClientUiState(
    // round-trip checks in ms: 0 = not checked yet, -1 = failed
    val linkMs: Long = 0L,
    val internetMs: Long = 0L,
    val phase: ClientPhase = ClientPhase.STOPPED,
    val ssid: String = "",
    val host: String = "",
    val sessions: Int = 0,
    val bytesUp: Long = 0L,
    val bytesDown: Long = 0L,
    val speedUp: Long = 0L,
    val speedDown: Long = 0L,
    val dnsUdp: Int = 0,
    val dnsTcp: Int = 0,
    val dnsFail: Int = 0,
    val message: String = ""
)

object ClientState {
    private val _state = MutableStateFlow(ClientUiState())
    val state: StateFlow<ClientUiState> = _state.asStateFlow()

    fun modify(block: (ClientUiState) -> ClientUiState) {
        _state.update(block)
    }

    fun reset() {
        _state.value = ClientUiState()
    }
}
