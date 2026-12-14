package com.extender.wifi

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.VpnService
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Raw access to the VPN's tun device (poll based, so it can always be stopped cleanly). */
private class TunIo(private val pfd: ParcelFileDescriptor) {
    private val input = FileInputStream(pfd.fileDescriptor)
    private val output = FileOutputStream(pfd.fileDescriptor)
    private val pollFd = StructPollfd()
    private val fds = arrayOf(pollFd)

    @Volatile
    private var open = true

    init {
        pollFd.fd = pfd.fileDescriptor
        pollFd.events = OsConstants.POLLIN.toShort()
    }

    fun read(buf: ByteArray): Int {
        if (!open) return -1
        return try {
            pollFd.revents = 0
            val ready = Os.poll(fds, 500)
            if (ready <= 0) {
                0
            } else {
                val bad = OsConstants.POLLERR or OsConstants.POLLHUP or OsConstants.POLLNVAL
                if ((pollFd.revents.toInt() and bad) != 0) -1 else input.read(buf)
            }
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EINTR) 0 else -1
        } catch (e: IOException) {
            -1
        }
    }

    fun write(packet: ByteArray) {
        output.write(packet)
    }

    fun close() {
        open = false
        try {
            pfd.close()
        } catch (_: IOException) {
        }
    }
}

object NetUtil {

    @Suppress("DEPRECATION")
    fun findWifi(cm: ConnectivityManager): Network? {
        for (network in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(network) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            ) return network
        }
        return null
    }

    /** True when the extender can open a connection to the internet for us. */
    fun checkInternet(network: Network, host: String, port: Int): Boolean {
        var sock: Socket? = null
        return try {
            val created = network.socketFactory.createSocket()
            sock = created
            created.connect(InetSocketAddress(host, port), 5000)
            created.soTimeout = 8000
            created.getOutputStream().write(
                "CONNECT 1.1.1.1:443 HTTP/1.1\r\nHost: 1.1.1.1:443\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            )
            val buf = ByteArray(128)
            val n = created.getInputStream().read(buf)
            n > 0 && String(buf, 0, n, Charsets.ISO_8859_1).contains(" 200 ")
        } catch (e: IOException) {
            false
        } finally {
            try {
                sock?.close()
            } catch (_: IOException) {
            }
        }
    }

    /** Asks the extender's proxy for its status page; true when it answers like our proxy. */
    fun checkExtender(network: Network?, host: String, port: Int): Boolean {
        val sock: Socket = try {
            network?.socketFactory?.createSocket() ?: Socket()
        } catch (e: IOException) {
            return false
        }
        return try {
            sock.connect(InetSocketAddress(host, port), 5000)
            sock.soTimeout = 5000
            sock.getOutputStream().write(
                "GET / HTTP/1.1\r\nHost: extender\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            )
            val buf = ByteArray(512)
            val n = sock.getInputStream().read(buf)
            n > 0 && String(buf, 0, n, Charsets.ISO_8859_1).contains("Wi-Fi Extender")
        } catch (e: IOException) {
            false
        } finally {
            try {
                sock.close()
            } catch (_: IOException) {
            }
        }
    }
}

/**
 * Client side: joins the extender's Wi-Fi Direct network (from the scanned QR code),
 * then runs a VPN whose traffic is relayed through the extender phone.
 */
class ClientVpnService : VpnService() {

    private var worker: Thread? = null
    private var statsThread: Thread? = null
    private var probeThread: Thread? = null
    private var engine: TunEngine? = null
    private var tun: TunIo? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var latencyLock: WifiManager.WifiLock? = null

    @Volatile
    private var running = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = Prefs(this)
        val action = intent?.action
        if (action == ACTION_STOP) {
            prefs.wantConnected = false
            shutdown()
            ClientState.reset()
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        createChannel()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIF_ID,
                buildNotification(if (running) "Connected" else "Connecting…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } catch (e: Exception) {
            // continue without a notification
        }

        // Any other start (null intent or our alarm) means: restore after the system killed us.
        val config = if (action == ACTION_START) {
            intent.getStringExtra(EXTRA_CONFIG)?.let { ExtenderConfig.parse(it) }
        } else if (prefs.wantConnected && prepare(this) == null) {
            prefs.lastConfig()
        } else {
            null
        }
        if (config == null) {
            if (action == ACTION_START) {
                ClientState.modify { it.copy(phase = ClientPhase.ERROR, message = "Invalid QR code") }
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        prefs.wantConnected = true
        startVpn(config)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // swiped away from recent apps: ask the system to start us again if it kills us
        if (Prefs(this).wantConnected) scheduleRestart()
    }

    private fun scheduleRestart() {
        try {
            val intent = Intent(this, ClientVpnService::class.java).setAction(ACTION_RESTART)
            val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
            val pending = if (Build.VERSION.SDK_INT >= 26) {
                PendingIntent.getForegroundService(this, 4, intent, flags)
            } else {
                PendingIntent.getService(this, 4, intent, flags)
            }
            val alarm = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            alarm.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 1500L, pending)
        } catch (e: Exception) {
            // best effort
        }
    }

    override fun onRevoke() {
        Prefs(this).wantConnected = false
        fail("VPN was turned off")
        super.onRevoke()
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ start

    private fun startVpn(config: ExtenderConfig) {
        if (running) return
        running = true
        acquireLocks()
        ClientState.reset()
        ClientState.modify {
            it.copy(
                phase = ClientPhase.CONNECTING,
                ssid = config.ssid,
                host = config.host,
                message = "Joining the Extender network…"
            )
        }
        val thread = Thread({ runVpn(config) }, "vpn-main")
        worker = thread
        thread.start()
    }

    private fun runVpn(config: ExtenderConfig) {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val network = acquireNetwork(cm, config)
        if (!running) return
        if (network == null) {
            fail("Could not join the Extender's Wi-Fi. Make sure the Extender is running and the QR code is current.")
            return
        }

        ClientState.modify { it.copy(message = "Checking the Extender…") }
        if (!NetUtil.checkExtender(network, config.host, config.port)) {
            fail("The Extender is not responding. Keep both phones close and make sure the Extender is running.")
            return
        }

        val builder = Builder()
            .setSession("Wi-Fi Extender")
            .setMtu(TunEngine.MTU)
            .addAddress("10.77.0.2", 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("8.8.8.8")
            .addDnsServer("1.1.1.1")
            .setBlocking(true)
            .setUnderlyingNetworks(arrayOf(network))
        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)

        val fd = try {
            builder.establish()
        } catch (e: Exception) {
            null
        }
        if (fd == null) {
            fail("Could not start the VPN. Check that VPN permission is allowed.")
            return
        }

        val io = TunIo(fd)
        tun = io
        val eng = TunEngine(
            reader = { buf -> io.read(buf) },
            writer = { packet -> io.write(packet) },
            proxyHost = config.host,
            proxyPort = config.port,
            dnsPort = config.dnsPort,
            newSocket = { network.socketFactory.createSocket() },
            bindDatagram = { socket -> network.bindSocket(socket) }
        )
        engine = eng

        ClientState.modify { it.copy(phase = ClientPhase.CONNECTED, message = "") }
        updateNotification("Connected")
        startStats(eng)
        startProbe(network, config)

        eng.run()
        if (running) fail("Connection closed")
    }

    private fun startStats(eng: TunEngine) {
        val thread = Thread({
            var tick = 0
            var lastUp = 0L
            var lastDown = 0L
            var lastTime = System.currentTimeMillis()
            while (running) {
                val now = System.currentTimeMillis()
                val up = eng.bytesUp.get()
                val down = eng.bytesDown.get()
                val dt = maxOf(1L, now - lastTime)
                val speedUp = (up - lastUp) * 1000L / dt
                val speedDown = (down - lastDown) * 1000L / dt
                lastUp = up
                lastDown = down
                lastTime = now
                ClientState.modify {
                    it.copy(
                        sessions = eng.sessionCount,
                        bytesUp = up,
                        bytesDown = down,
                        speedUp = speedUp,
                        speedDown = speedDown,
                        dnsUdp = eng.dnsUdpOk.get(),
                        dnsTcp = eng.dnsTcpOk.get(),
                        dnsFail = eng.dnsFailed.get()
                    )
                }
                tick++
                if (tick % 5 == 0) eng.sweep()
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "vpn-stats")
        statsThread = thread
        thread.start()
    }

    /** Every few seconds: does the extender answer, and can it reach the internet? */
    private fun startProbe(network: Network, config: ExtenderConfig) {
        val thread = Thread({
            while (running) {
                var start = SystemClock.elapsedRealtime()
                val link = if (NetUtil.checkExtender(network, config.host, config.port)) {
                    maxOf(1L, SystemClock.elapsedRealtime() - start)
                } else {
                    -1L
                }
                start = SystemClock.elapsedRealtime()
                val internet = if (link > 0L && NetUtil.checkInternet(network, config.host, config.port)) {
                    maxOf(1L, SystemClock.elapsedRealtime() - start)
                } else {
                    -1L
                }
                if (!running) break
                ClientState.modify { it.copy(linkMs = link, internetMs = internet) }
                try {
                    Thread.sleep(5000)
                } catch (e: InterruptedException) {
                    break
                }
            }
        }, "vpn-probe")
        probeThread = thread
        thread.start()
    }

    // ---------------------------------------------------------------- network

    private fun acquireNetwork(cm: ConnectivityManager, config: ExtenderConfig): Network? {
        if (Build.VERSION.SDK_INT >= 29) {
            val found = AtomicReference<Network?>(null)
            val latch = CountDownLatch(1)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    found.set(network)
                    latch.countDown()
                }

                override fun onUnavailable() {
                    latch.countDown()
                }

                override fun onLost(network: Network) {
                    if (found.get() == network && running) {
                        fail("Lost connection to the Extender")
                    }
                }
            }
            try {
                val specifier = WifiNetworkSpecifier.Builder()
                    .setSsid(config.ssid)
                    .setWpa2Passphrase(config.pass)
                    .build()
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(specifier)
                    .build()
                netCallback = callback
                cm.requestNetwork(request, callback)
                latch.await(45, TimeUnit.SECONDS)
            } catch (e: Exception) {
                // fall through to the already-connected Wi-Fi
            }
            val network = found.get()
            if (network != null) return network
            try {
                cm.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
            netCallback = null
        }
        return NetUtil.findWifi(cm)
    }

    // --------------------------------------------------------------- shutdown

    private fun fail(message: String) {
        if (!running) return
        Prefs(this).wantConnected = false
        shutdown()
        ClientState.modify { it.copy(phase = ClientPhase.ERROR, message = message) }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun shutdown() {
        running = false
        engine?.stop()
        engine = null
        statsThread?.interrupt()
        statsThread = null
        probeThread?.interrupt()
        probeThread = null
        tun?.close()
        tun = null
        releaseLocks()
        val callback = netCallback
        if (callback != null) {
            try {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager)
                    .unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
            netCallback = null
        }
    }

    // ------------------------------------------------------------------ locks

    /** Keeps the CPU and the Wi-Fi radio awake while traffic is flowing through the tunnel. */
    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            val cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WifiExtender:client")
            cpu.setReferenceCounted(false)
            cpu.acquire()
            cpuLock = cpu

            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val high = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "WifiExtender:clientwifi")
            high.setReferenceCounted(false)
            high.acquire()
            wifiLock = high
            if (Build.VERSION.SDK_INT >= 29) {
                val low = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "WifiExtender:clientlatency")
                low.setReferenceCounted(false)
                low.acquire()
                latencyLock = low
            }
        } catch (e: Exception) {
            // best effort: the tunnel works without the locks
        }
    }

    private fun releaseLocks() {
        try {
            cpuLock?.let { if (it.isHeld) it.release() }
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
        cpuLock = null
        wifiLock = null
        latencyLock = null
    }

    // ----------------------------------------------------------- notification

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Wi-Fi Extender connection", NotificationManager.IMPORTANCE_LOW)
            )
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, ClientVpnService::class.java).setAction(ACTION_STOP),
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
            .addAction(0, "Disconnect", stopIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START = "com.extender.wifi.VPN_START"
        const val ACTION_STOP = "com.extender.wifi.VPN_STOP"
        private const val ACTION_RESTART = "com.extender.wifi.VPN_RESTART"
        const val EXTRA_CONFIG = "config"
        private const val CHANNEL_ID = "client"
        private const val NOTIF_ID = 2

        fun start(context: Context, config: ExtenderConfig) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, ClientVpnService::class.java)
                    .setAction(ACTION_START)
                    .putExtra(EXTRA_CONFIG, config.toUriString())
            )
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, ClientVpnService::class.java).setAction(ACTION_STOP)
            )
        }
    }
}
