package com.extender.wifi

import android.app.Application
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class EnvStatus(
    val wifiOn: Boolean = true,
    val locationOn: Boolean = true,
    val hasP2p: Boolean = true,
    val permissionOk: Boolean = false,
    val batteryOk: Boolean = true,
    val overlayOk: Boolean = true,
    val dataOk: Boolean = true
)

class ExtenderViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = Prefs(app)

    val state: StateFlow<ExtenderUiState> = ExtenderState.state
    val clientState: StateFlow<ClientUiState> = ClientState.state

    private val _env = MutableStateFlow(EnvStatus())
    val env: StateFlow<EnvStatus> = _env.asStateFlow()

    private val _password = MutableStateFlow(prefs.passphrase)
    val password: StateFlow<String> = _password.asStateFlow()

    private val _savedConfig = MutableStateFlow(prefs.lastConfig())
    val savedConfig: StateFlow<ExtenderConfig?> = _savedConfig.asStateFlow()

    fun setPassword(value: String) {
        _password.value = value
    }

    fun regeneratePassword() {
        _password.value = prefs.newPassphrase()
    }

    fun refreshEnv() {
        val ctx = getApplication<Application>()
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val locationNeeded = Build.VERSION.SDK_INT < 33
        _env.value = EnvStatus(
            wifiOn = wm.isWifiEnabled,
            locationOn = !locationNeeded || LocationManagerCompat.isLocationEnabled(lm),
            hasP2p = ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT),
            permissionOk = PermissionUtil.hasCore(ctx),
            batteryOk = pm.isIgnoringBatteryOptimizations(ctx.packageName),
            overlayOk = Settings.canDrawOverlays(ctx),
            dataOk = cm.restrictBackgroundStatus != ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        )
    }

    // ------------------------------------------------------------ extender

    fun start() {
        refreshEnv()
        val e = _env.value
        val pass = _password.value
        val problem = when {
            !e.hasP2p -> "This phone does not support Wi-Fi Direct"
            !e.wifiOn -> "Turn on Wi-Fi and connect to your router first"
            !e.locationOn -> "Turn on Location (GPS)"
            pass.length !in 8..63 || !pass.all { it.code in 32..126 } ->
                "Password must be 8 to 63 English characters"
            else -> null
        }
        if (problem != null) {
            ExtenderState.modify { it.copy(phase = Phase.ERROR, message = problem) }
            return
        }
        prefs.passphrase = pass
        ExtenderService.start(getApplication<Application>())
    }

    fun stop() {
        ExtenderService.stop(getApplication<Application>())
    }

    // -------------------------------------------------------------- client

    fun connect(config: ExtenderConfig) {
        prefs.saveConfig(config)
        _savedConfig.value = config
        ClientVpnService.start(getApplication<Application>(), config)
    }

    fun disconnect() {
        ClientVpnService.stop(getApplication<Application>())
    }

    fun reportClientError(message: String) {
        ClientState.modify { it.copy(phase = ClientPhase.ERROR, message = message) }
    }
}
