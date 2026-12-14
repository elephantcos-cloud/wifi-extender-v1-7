package com.extender.wifi

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/**
 * Foreground service: creates a Wi-Fi Direct group (this phone = group owner), runs the
 * HTTP/CONNECT proxy and the DNS relay, and keeps everything alive with the screen off.
 */
class ExtenderService : Service() {

    private lateinit var prefs: Prefs
    private var p2p: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    @Volatile
    private var proxy: ProxyServer? = null
    private var watchdog: Thread? = null
    @Volatile
    private var aliveFails = 0
    private var dns: DnsRelay? = null
    private var selector: UpstreamSelector? = null
    private var scope: CoroutineScope? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var latencyLock: WifiManager.WifiLock? = null

    private var running = false
    private var groupSeen = false
    private var createAttempts = 0
    private var recoveries = 0
    private var firstRecoveryAt = 0L
    private var missingTicks = 0
    private var startedAt = 0L

    // Group-creation bookkeeping. Stage 0 = our own name/password, stage 1 = let the system choose.
    @Volatile
    private var p2pEnabled: Boolean? = null
    private var receiver: BroadcastReceiver? = null
    private var createStage = 0
    private var stageStartedAt = 0L
    private var createResult = "—"
    private var groupText = "—"
    private var groupIface: String? = null
    private var sysCredsKnown = false

    private var lastUp = 0L
    private var lastDown = 0L
    private var lastTick = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                prefs.wantRunning = false
                finish()
                ExtenderState.reset()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                prefs.wantRunning = true
                startExtender()
            }
            else -> {
                // restarted by the system after the process was killed
                if (prefs.wantRunning) {
                    startExtender()
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // swiped away from recent apps: ask the system to start us again right away
        if (prefs.wantRunning) scheduleRestart()
    }

    override fun onDestroy() {
        releaseAll()
        super.onDestroy()
    }

    private fun scheduleRestart() {
        try {
            val intent = Intent(this, ExtenderService::class.java).setAction(ACTION_START)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            val pending = if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(this, 3, intent, flags)
            } else {
                PendingIntent.getService(this, 3, intent, flags)
            }
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1500L, pending)
        } catch (e: Exception) {
            // best effort
        }
    }

    // ---------------------------------------------------------------- start

    private fun startExtender() {
        if (running) return
        running = true
        groupSeen = false
        createAttempts = 0
        recoveries = 0
        missingTicks = 0
        startedAt = System.currentTimeMillis()
        stageStartedAt = startedAt
        createStage = 0
        createResult = "—"
        groupText = "—"
        groupIface = null
        sysCredsKnown = false
        p2pEnabled = null
        lastUp = 0L
        lastDown = 0L
        lastTick = startedAt

        createChannel()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification("Starting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            running = false
            stopSelf()
            return
        }

        ExtenderState.reset()
        ExtenderState.modify {
            it.copy(
                phase = Phase.STARTING,
                groupName = Prefs.NETWORK_NAME,
                passphrase = prefs.passphrase,
                proxyPort = Prefs.PROXY_PORT,
                message = "Creating Wi-Fi Direct group…"
            )
        }
        acquireLocks()
        registerP2pReceiver()

        val manager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        if (manager == null) {
            fail("Wi-Fi Direct is not available on this phone")
            return
        }
        val ch = manager.initialize(this, Looper.getMainLooper()) { onChannelLost() }
        if (ch == null) {
            fail("Could not start Wi-Fi Direct")
            return
        }
        p2p = manager
        channel = ch
        selector = UpstreamSelector(getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)

        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = sc
        sc.launch {
            try {
                manager.removeGroup(ch, null)
            } catch (_: Exception) {
            }
            delay(800)
            // Some phones need a moment until Wi-Fi Direct itself reports "enabled".
            var waited = 0
            while (running && p2pEnabled == false && waited < 5000) {
                delay(250)
                waited += 250
            }
            stageStartedAt = System.currentTimeMillis()
            if (running) requestGroup(manager, ch)
            while (running) {
                val m = p2p
                val c = channel
                if (m != null && c != null) publish(m, c)
                delay(1000)
            }
        }
    }

    private fun requestGroup(manager: WifiP2pManager, ch: WifiP2pManager.Channel) {
        val stage = createStage
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                createResult = "step ${stage + 1}: ok"
            }

            override fun onFailure(reason: Int) {
                createResult = "step ${stage + 1}: code $reason"
                if (!running || stage != createStage) return
                createAttempts++
                if (createAttempts < 3) {
                    scope?.launch {
                        try {
                            manager.removeGroup(ch, null)
                        } catch (_: Exception) {
                        }
                        delay(1200)
                        if (running && stage == createStage) requestGroup(manager, ch)
                    }
                } else if (stage < maxStage()) {
                    nextStage(manager, ch)
                } else {
                    fail("Could not create the group. Check that Wi-Fi and Location are on, then try again. " + diagnostics())
                }
            }
        }
        try {
            if (stage == 0 && Build.VERSION.SDK_INT >= 29) {
                val builder = WifiP2pConfig.Builder()
                    .setNetworkName(Prefs.NETWORK_NAME)
                    .setPassphrase(prefs.passphrase)
                    .enablePersistentMode(false)
                // First try the router's own channel: one radio then does not have to hop
                // between two channels, which costs a lot of speed. Retries leave it to the system.
                if (createAttempts == 0) {
                    val frequency = routerFrequency()
                    if (frequency > 0) builder.setGroupOperatingFrequency(frequency)
                }
                val config = builder.build()
                manager.createGroup(ch, config, listener)
            } else {
                // Plain request: the system picks the network name and password itself.
                // Several phones (Realme/Oppo among them) only accept this form.
                manager.createGroup(ch, listener)
            }
        } catch (e: SecurityException) {
            fail("Required permission was not granted")
        } catch (e: IllegalArgumentException) {
            if (stage < maxStage()) {
                nextStage(manager, ch)
            } else {
                fail("Invalid network name or password")
            }
        }
    }

    /** Channel frequency (MHz) of the router we are connected to, or 0 if unknown. */
    @Suppress("DEPRECATION")
    private fun routerFrequency(): Int = try {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val f = wm.connectionInfo?.frequency ?: 0
        // 2.4 GHz only: forcing 5 GHz could hide the group from a phone that cannot use that channel
        if (f in 2412..2462) f else 0
    } catch (e: Exception) {
        0
    }

    private fun maxStage(): Int = if (Build.VERSION.SDK_INT >= 29) 1 else 0

    /** Our own name/password did not work: tear down and let the system choose them. */
    private fun nextStage(manager: WifiP2pManager, ch: WifiP2pManager.Channel) {
        createStage++
        createAttempts = 0
        stageStartedAt = System.currentTimeMillis()
        sysCredsKnown = false
        groupIface = null
        ExtenderState.modify {
            it.copy(message = "Trying another way to create the group…")
        }
        scope?.launch {
            try {
                manager.removeGroup(ch, null)
            } catch (_: Exception) {
            }
            delay(1500)
            if (running) requestGroup(manager, ch)
        }
    }

    /** Short technical summary, shown with the error so we can see what the phone did. */
    private fun diagnostics(): String {
        val p2pText = when (p2pEnabled) {
            true -> "on"
            false -> "off"
            null -> "unknown"
        }
        return "[P2P: $p2pText | createGroup: $createResult | group: $groupText | interfaces: " +
            describeInterfaces() + "]"
    }

    private fun registerP2pReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val i = intent ?: return
                if (i.action == WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION) {
                    val st = i.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    p2pEnabled = st == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                this,
                r,
                IntentFilter(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiver = r
        } catch (_: Exception) {
            // only used for diagnostics and a short wait; the service works without it
        }
    }

    // -------------------------------------------------------------- recovery

    private fun onChannelLost() {
        if (!running) return
        val manager = p2p ?: return
        stopRelays()
        groupSeen = false
        ExtenderState.modify {
            it.copy(phase = Phase.STARTING, gatewayIp = "", clients = 0, message = "Restarting Wi-Fi Direct…")
        }
        val ch = manager.initialize(this, Looper.getMainLooper()) { onChannelLost() }
        if (ch == null) {
            fail("Could not restart Wi-Fi Direct")
            return
        }
        channel = ch
        startedAt = System.currentTimeMillis()
        stageStartedAt = startedAt
        sysCredsKnown = false
        groupIface = null
        createAttempts = 0
        scope?.launch {
            delay(1000)
            if (running) requestGroup(manager, ch)
        }
    }

    private fun recoverGroup(manager: WifiP2pManager, ch: WifiP2pManager.Channel) {
        // Count recoveries within a time window: a successful restart must not erase the history.
        val now = System.currentTimeMillis()
        if (now - firstRecoveryAt > RECOVERY_WINDOW_MS) {
            firstRecoveryAt = now
            recoveries = 0
        }
        recoveries++
        if (recoveries > MAX_RECOVERIES) {
            fail("Wi-Fi Direct keeps stopping. Please start the Extender again.")
            return
        }
        stopRelays()
        groupSeen = false
        startedAt = System.currentTimeMillis()
        stageStartedAt = startedAt
        sysCredsKnown = false
        groupIface = null
        createAttempts = 0
        ExtenderState.modify {
            it.copy(phase = Phase.STARTING, gatewayIp = "", clients = 0, message = "Recreating group…")
        }
        scope?.launch {
            delay(1500)
            if (running) requestGroup(manager, ch)
        }
    }

    // --------------------------------------------------------------- monitor

    private fun publish(manager: WifiP2pManager, ch: WifiP2pManager.Channel) {
        val currentProxy = proxy
        val sel = selector
        val network = sel?.pick()
        val upstreamLabel = if (sel != null && network != null) sel.label(network) else ""

        val now = System.currentTimeMillis()
        val up = currentProxy?.bytesUp?.get() ?: 0L
        val down = currentProxy?.bytesDown?.get() ?: 0L
        val dt = maxOf(1L, now - lastTick)
        val speedUp = maxOf(0L, up - lastUp) * 1000L / dt
        val speedDown = maxOf(0L, down - lastDown) * 1000L / dt
        lastUp = up
        lastDown = down
        lastTick = now

        ExtenderState.modify {
            it.copy(
                activeConnections = currentProxy?.active?.get() ?: 0,
                bytesUp = up,
                bytesDown = down,
                speedUp = speedUp,
                speedDown = speedDown,
                upstream = upstreamLabel
            )
        }

        if (currentProxy == null) {
            // Still waiting for the group: look at the network interfaces first, then ask the system.
            // With a system-chosen name/password, wait until we know them so the QR code is right.
            val waitForCreds = (Build.VERSION.SDK_INT < 29 || createStage >= 1) &&
                !sysCredsKnown && now - stageStartedAt < CREDS_WAIT_MS
            val address = if (waitForCreds) null else findP2pAddress(groupIface)
            if (address != null) {
                startRelays(address)
            } else if (!waitForCreds) {
                try {
                    manager.requestConnectionInfo(ch) { info ->
                        val owner = info?.groupOwnerAddress
                        if (running && proxy == null && info != null && info.groupFormed &&
                            info.isGroupOwner && owner != null
                        ) {
                            startRelays(owner)
                        }
                    }
                } catch (e: Exception) {
                    // ignore, try again next second
                }
            }
            if (proxy == null && now - stageStartedAt > STAGE_TIMEOUT_MS) {
                if (createStage < maxStage()) {
                    nextStage(manager, ch)
                } else {
                    fail("The group was not created. Check that Wi-Fi and Location are on, then try again. " + diagnostics())
                }
                return
            }
        } else if (aliveFails >= 3) {
            // The watchdog could not reach our own proxy any more: the group is really gone.
            aliveFails = 0
            recoverGroup(manager, ch)
            return
        }

        // Client count only (best effort; when the system refuses in background we just keep the old value).
        try {
            manager.requestGroupInfo(ch) { group ->
                if (!running) return@requestGroupInfo
                if (group == null) {
                    groupText = "none"
                    return@requestGroupInfo
                }
                val iface: String? = group.getInterface()
                groupIface = iface
                groupText = "yes (" + (iface ?: "?") + (if (group.isGroupOwner) ", owner)" else ", client)")
                if (group.isGroupOwner) {
                    sysCredsKnown = true
                    ExtenderState.modify { s ->
                        s.copy(
                            groupName = group.networkName ?: s.groupName,
                            passphrase = group.passphrase ?: s.passphrase,
                            clients = group.clientList.size
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    /**
     * The group owner's IPv4 address, read from the network interfaces (no permission needed).
     * [preferredIface] is the interface name the system reported for the group (e.g. "p2p-wlan0-0",
     * "p2p0", "ap0"); without it we fall back to guessing by name / the usual 192.168.49.x address.
     */
    private fun findP2pAddress(preferredIface: String? = null): InetAddress? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            var guess: InetAddress? = null
            for (ni in java.util.Collections.list(interfaces)) {
                for (a in java.util.Collections.list(ni.inetAddresses)) {
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val host = a.hostAddress ?: continue
                    if (preferredIface != null && ni.name == preferredIface) return a
                    if (guess == null && (ni.name.contains("p2p") || host.startsWith("192.168.49."))) {
                        guess = a
                    }
                }
            }
            return guess
        } catch (e: Exception) {
            // no interface info available
        }
        return null
    }

    private fun describeInterfaces(): String {
        return try {
            val parts = ArrayList<String>()
            val interfaces = NetworkInterface.getNetworkInterfaces()
            if (interfaces != null) {
                for (ni in java.util.Collections.list(interfaces)) {
                    val v4 = java.util.Collections.list(ni.inetAddresses)
                        .filterIsInstance<Inet4Address>()
                        .joinToString("/") { it.hostAddress ?: "" }
                    parts.add(if (v4.isEmpty()) ni.name else ni.name + "=" + v4)
                }
            }
            parts.joinToString(", ").take(240)
        } catch (e: Exception) {
            "no info"
        }
    }

    // Checks every 2 s, off the main thread, that the group is still reachable.
    private fun startWatchdog(gateway: String) {
        stopWatchdog()
        aliveFails = 0
        val thread = Thread({
            while (running && proxy != null && !Thread.currentThread().isInterrupted) {
                val ok = proxy?.accepting == true && (findP2pAddress() != null || selfCheck(gateway))
                aliveFails = if (ok) 0 else aliveFails + 1
                try {
                    Thread.sleep(2000)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "extender-watchdog")
        thread.isDaemon = true
        watchdog = thread
        thread.start()
    }

    private fun stopWatchdog() {
        watchdog?.interrupt()
        watchdog = null
    }

    private fun selfCheck(host: String): Boolean {
        val socket = Socket()
        return try {
            socket.connect(InetSocketAddress(host, Prefs.PROXY_PORT), 1000)
            true
        } catch (e: IOException) {
            false
        } finally {
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }

    private fun startRelays(address: InetAddress) {
        val sel = selector ?: return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        val server = ProxyServer(sel)
        try {
            server.start(address, Prefs.PROXY_PORT)
        } catch (e: IOException) {
            server.stop()
            ExtenderState.modify {
                it.copy(message = "Could not open proxy port ${Prefs.PROXY_PORT}: ${e.message}")
            }
            return
        }

        var relay: DnsRelay? = null
        var relayPort = 0
        var dnsError: String? = null
        for (offset in 0 until 10) {
            val candidate = Prefs.DNS_PORT + offset
            val attempt = DnsRelay(cm, sel)
            try {
                attempt.start(address, candidate)
                relay = attempt
                relayPort = candidate
                break
            } catch (e: IOException) {
                attempt.stop()
                dnsError = e.message
            }
        }
        val readyRelay = relay
        if (readyRelay == null) {
            server.stop()
            ExtenderState.modify { it.copy(message = "Could not open DNS port: $dnsError") }
            return
        }

        proxy = server
        dns = readyRelay
        lastUp = 0L
        lastDown = 0L
        val ip = address.hostAddress ?: ""
        val usedDnsPort = relayPort
        ExtenderState.modify {
            it.copy(phase = Phase.RUNNING, gatewayIp = ip, dnsPort = usedDnsPort, message = "")
        }
        groupSeen = true
        startWatchdog(ip)
        updateNotification("Running — other phones can scan the QR code to connect")
    }

    private fun stopRelays() {
        stopWatchdog()
        proxy?.stop()
        proxy = null
        dns?.stop()
        dns = null
    }

    // -------------------------------------------------------------- shutdown

    private fun fail(message: String) {
        if (!running) return
        prefs.wantRunning = false
        finish()
        ExtenderState.modify { it.copy(phase = Phase.ERROR, message = message) }
    }

    private fun finish() {
        releaseAll()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun releaseAll() {
        if (!running) return
        running = false
        scope?.cancel()
        scope = null
        stopRelays()
        receiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        receiver = null

        val manager = p2p
        val ch = channel
        if (manager != null && ch != null) {
            try {
                manager.removeGroup(ch, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        closeChannel(ch)
                    }

                    override fun onFailure(reason: Int) {
                        closeChannel(ch)
                    }
                })
            } catch (e: Exception) {
                closeChannel(ch)
            }
        }
        p2p = null
        channel = null

        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        try {
            latencyLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wakeLock = null
        wifiLock = null
        latencyLock = null
    }

    private fun closeChannel(ch: WifiP2pManager.Channel) {
        if (Build.VERSION.SDK_INT >= 27) {
            try {
                ch.close()
            } catch (_: Exception) {
            }
        }
    }

    // ----------------------------------------------------------------- locks

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WifiExtender:cpu")
            cpu.setReferenceCounted(false)
            cpu.acquire()
            wakeLock = cpu

            // HIGH_PERF keeps the radio awake with the screen off; LOW_LATENCY helps while the screen is on.
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val high = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WifiExtender:wifi")
            high.setReferenceCounted(false)
            high.acquire()
            wifiLock = high
            if (Build.VERSION.SDK_INT >= 29) {
                val low = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WifiExtender:latency")
                low.setReferenceCounted(false)
                low.acquire()
                latencyLock = low
            }
        } catch (e: Exception) {
            // best effort: sharing still works without the locks
        }
    }

    // ---------------------------------------------------------- notification

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wi-Fi Extender", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ExtenderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Wi-Fi Extender")
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(0, "Stop", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "com.extender.wifi.START"
        const val ACTION_STOP = "com.extender.wifi.STOP"
        private const val CHANNEL_ID = "extender"
        private const val NOTIF_ID = 1
        private const val STAGE_TIMEOUT_MS = 20_000L
        private const val CREDS_WAIT_MS = 8_000L
        private const val MAX_RECOVERIES = 10
        private const val RECOVERY_WINDOW_MS = 600_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ExtenderService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ExtenderService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
