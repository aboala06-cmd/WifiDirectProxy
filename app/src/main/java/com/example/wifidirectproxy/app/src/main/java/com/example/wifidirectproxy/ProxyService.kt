package com.example.wifidirectproxy

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class ProxyService : Service() {

    companion object {
        const val CHANNEL_ID = "WifiDirectProxyChannel"
        const val NOTIFICATION_ID = 101
        const val PROXY_PORT = 8080
        const val PROXY_HOST = "192.168.49.1"

        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
        const val EXTRA_SSID = "EXTRA_SSID"
        const val EXTRA_PASSWORD = "EXTRA_PASSWORD"
        const val EXTRA_LIMIT_MB = "EXTRA_LIMIT_MB"
    }

    inner class LocalBinder : Binder() {
        fun getService(): ProxyService = this@ProxyService
    }

    private val binder = LocalBinder()

    private lateinit var wifiP2pManager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val isRunning = AtomicBoolean(false)

    // إحصائيات البيانات والأجهزة
    private val totalBytesUsed = AtomicLong(0L)
    private var maxBytesLimit: Long = 0L

    @Volatile
    var connectedClientsCount: Int = 0
        private set

    @Volatile
    var currentSsid: String = ""
        private set

    @Volatile
    var currentPassword: String = ""
        private set

    @Volatile
    var statusMessage: String = "متوقف"
        private set

    var onStatsUpdated: ((bytes: Long, clients: Int, status: String, running: Boolean) -> Unit)? = null

    override fun onCreate() {
        super.onCreate()
        wifiP2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        channel = wifiP2pManager.initialize(this, Looper.getMainLooper(), null)
        createNotificationChannel()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val ssid = intent.getStringExtra(EXTRA_SSID) ?: "DIRECT-XY-ProxyNet"
                val pass = intent.getStringExtra(EXTRA_PASSWORD) ?: "12345678"
                val limitMb = intent.getLongExtra(EXTRA_LIMIT_MB, 0L)
                startProxyAndGroup(ssid, pass, limitMb)
            }
            ACTION_STOP -> {
                stopProxyAndGroup()
            }
        }
        return START_NOT_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun startProxyAndGroup(ssid: String, pass: String, limitMb: Long) {
        if (isRunning.get()) return

        currentSsid = ssid
        currentPassword = pass
        maxBytesLimit = if (limitMb > 0) limitMb * 1024L * 1024L else 0L
        totalBytesUsed.set(0L)
        isRunning.set(true)
        statusMessage = "جاري تشغيل الشبكة..."

        val notification = buildNotification("جاري تشغيل نقطة الاتصال...")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        acquireLocks()
        startHttpProxyServer()

        wifiP2pManager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                createWifiDirectGroup(ssid, pass)
            }

            override fun onFailure(reason: Int) {
                createWifiDirectGroup(ssid, pass)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun createWifiDirectGroup(ssid: String, pass: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val formattedSsid = if (ssid.startsWith("DIRECT-")) ssid else "DIRECT-XY-$ssid"
            val config = WifiP2pConfig.Builder()
                .setNetworkName(formattedSsid)
                .setPassphrase(pass)
                .enablePersistentMode(false)
                .build()

            wifiP2pManager.createGroup(channel, config, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    fetchGroupDetails()
                }

                override fun onFailure(reason: Int) {
                    statusMessage = "فشل إنشاء الشبكة (رمز: $reason)"
                    notifyListener()
                }
            })
        } else {
            wifiP2pManager.createGroup(channel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    fetchGroupDetails()
                }

                override fun onFailure(reason: Int) {
                    statusMessage = "فشل إنشاء الشبكة (رمز: $reason)"
                    notifyListener()
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    fun fetchGroupDetails() {
        if (!isRunning.get()) return
        wifiP2pManager.requestGroupInfo(channel) { group: WifiP2pGroup? ->
            if (group != null) {
                currentSsid = group.networkName ?: currentSsid
                currentPassword = group.passphrase ?: currentPassword
                connectedClientsCount = group.clientList?.size ?: 0
                statusMessage = "يعمل بنجاح ($currentSsid)"
            } else {
                connectedClientsCount = 0
            }
            updateNotification()
            notifyListener()
        }
    }

    private fun startHttpProxyServer() {
        executor.execute {
            try {
                serverSocket = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PROXY_PORT))
                }

                while (isRunning.get()) {
                    val clientSocket = serverSocket?.accept() ?: break
                    executor.execute { handleClientConnection(clientSocket) }
                }
            } catch (e: Exception) {
                if (isRunning.get()) {
                    statusMessage = "خطأ في الخادم: ${e.message}"
                    notifyListener()
                }
            }
        }
    }

    private fun handleClientConnection(clientSocket: Socket) {
        var remoteSocket: Socket? = null
        try {
            clientSocket.soTimeout = 30000
            val clientIn = clientSocket.getInputStream()
            val clientOut = clientSocket.getOutputStream()

            val headerLines = readHttpHeaders(clientIn)
            if (headerLines.isEmpty()) {
                clientSocket.close()
                return
            }

            val requestLine = headerLines[0]
            val parts = requestLine.split(" ")
            if (parts.size < 3) {
                clientSocket.close()
                return
            }

            val method = parts[0].uppercase(Locale.US)
            val target = parts[1]

            if (method == "CONNECT") {
                // دعم بروتوكول HTTPS عبر نفق TCP
                val hostPort = target.split(":")
                val host = hostPort[0]
                val port = if (hostPort.size > 1) hostPort[1].toIntOrNull() ?: 443 else 443

                remoteSocket = Socket()
                remoteSocket.connect(InetSocketAddress(host, port), 15000)

                val establishedResponse = "HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray()
                clientOut.write(establishedResponse)
                clientOut.flush()
                addDataUsage(establishedResponse.size.toLong())

                val remoteIn = remoteSocket.getInputStream()
                val remoteOut = remoteSocket.getOutputStream()

                val t1 = executor.submit { relayStream(clientIn, remoteOut) }
                val t2 = executor.submit { relayStream(remoteIn, clientOut) }
                t1.get()
                t2.get()
            } else {
                // دعم بروتوكول HTTP العادي
                var host = ""
                var port = 80
                var path = target

                if (target.startsWith("http://", ignoreCase = true)) {
                    val withoutScheme = target.substring(7)
                    val slashIndex = withoutScheme.indexOf('/')
                    val hostPart = if (slashIndex != -1) withoutScheme.substring(0, slashIndex) else withoutScheme
                    path = if (slashIndex != -1) withoutScheme.substring(slashIndex) else "/"

                    val colonIndex = hostPart.indexOf(':')
                    if (colonIndex != -1) {
                        host = hostPart.substring(0, colonIndex)
                        port = hostPart.substring(colonIndex + 1).toIntOrNull() ?: 80
                    } else {
                        host = hostPart
                    }
                } else {
                    for (line in headerLines) {
                        if (line.startsWith("Host:", ignoreCase = true)) {
val hostVal = line.substring(5).trim()
val colonIndex = hostVal.indexOf(':')
if (colonIndex != -1) {
host = hostVal.substring(0, colonIndex)
port = hostVal.substring(colonIndex + 1).toIntOrNull() ?: 80
} else {
host = hostVal
}
break
}
}
}
if (host.isEmpty()) {
clientSocket.close()
return
}
remoteSocket = Socket()
remoteSocket.connect(InetSocketAddress(host, port), 15000)
val remoteIn = remoteSocket.getInputStream()
val remoteOut = remoteSocket.getOutputStream()
val forwardBuilder = StringBuilder()
forwardBuilder.append("$method $path ${parts[2]}\r\n")
for (i in 1 until headerLines.size) {
val line = headerLines[i]
if (!line.startsWith("Proxy-Connection:", ignoreCase = true)) {
forwardBuilder.append(line).append("\r\n")
}
}
forwardBuilder.append("Connection: close\r\n\r\n")
val headerBytes = forwardBuilder.toString().toByteArray()
remoteOut.write(headerBytes)
remoteOut.flush()
addDataUsage(headerBytes.size.toLong())
val t1 = executor.submit { relayStream(clientIn, remoteOut) }
val t2 = executor.submit { relayStream(remoteIn, clientOut) }
t2.get()
t1.cancel(true)
}
} catch (: Exception) {
} finally {
try { clientSocket.close() } catch (: Exception) {}
try { remoteSocket?.close() } catch (_: Exception) {}
}
}
private fun readHttpHeaders(input: InputStream): List {
val lines = mutableListOf()
val lineBuffer = StringBuilder()
var prevChar = -1
var bytesReadCount = 0
while (true) {
val b = input.read()
if (b == -1) break
bytesReadCount++
if (prevChar == '\r'.code && b == '\n'.code) {
if (lineBuffer.isNotEmpty()) {
lineBuffer.deleteCharAt(lineBuffer.length - 1)
}
val line = lineBuffer.toString()
lineBuffer.clear()
if (line.isEmpty()) {
break
}
lines.add(line)
} else {
lineBuffer.append(b.toChar())
}
prevChar = b
}
if (bytesReadCount > 0) {
addDataUsage(bytesReadCount.toLong())
}
return lines
}
private fun relayStream(input: InputStream, output: OutputStream) {
val buffer = ByteArray(16384)
try {
while (isRunning.get()) {
val read = input.read(buffer)
if (read == -1) break
output.write(buffer, 0, read)
output.flush()
addDataUsage(read.toLong())
}
} catch (_: Exception) {
}
}
private fun addDataUsage(bytes: Long) {
val currentTotal = totalBytesUsed.addAndGet(bytes)
if (maxBytesLimit > 0 && currentTotal >= maxBytesLimit && isRunning.get()) {
statusMessage = "تم الوصول للحد الأقصى وفصل البث تلقائياً"
stopProxyAndGroup()
}
}
@SuppressLint("MissingPermission")
fun stopProxyAndGroup() {
if (!isRunning.getAndSet(false)) return
try {
serverSocket?.close()
} catch (_: Exception) {}
serverSocket = null
wifiP2pManager.removeGroup(channel, null)
releaseLocks()
connectedClientsCount = 0
if (!statusMessage.contains("الحد الأقصى")) {
statusMessage = "متوقف"
}
notifyListener()
stopForeground(STOP_FOREGROUND_REMOVE)
stopSelf()
}
private fun acquireLocks() {
try {
val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
wakeLock = powerManager.newWakeLock(
PowerManager.PARTIAL_WAKE_LOCK,
"WifiDirectProxy::WakeLock"
).apply {
acquire()
}
val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
val lockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
WifiManager.WIFI_MODE_FULL_LOW_LATENCY
} else {
@Suppress("DEPRECATION")
WifiManager.WIFI_MODE_FULL_HIGH_PERF
}
wifiLock = wifiManager.createWifiLock(lockMode, "WifiDirectProxy::WifiLock").apply {
acquire()
}
} catch (_: Exception) {}
}
private fun releaseLocks() {
try {
if (wakeLock?.isHeld == true) wakeLock?.release()
wakeLock = null
if (wifiLock?.isHeld == true) wifiLock?.release()
wifiLock = null
} catch (_: Exception) {}
}
private fun createNotificationChannel() {
if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
val channel = NotificationChannel(
CHANNEL_ID,
"خدمة بث Wi-Fi Direct Proxy",
NotificationManager.IMPORTANCE_LOW
)
val manager = getSystemService(NotificationManager::class.java)
manager.createNotificationChannel(channel)
}
}
private fun buildNotification(contentText: String): Notification {
val intent = Intent(this, MainActivity::class.java)
val pendingIntent = PendingIntent.getActivity(
this,
0,
intent,
PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
)
return NotificationCompat.Builder(this, CHANNEL_ID)
.setContentTitle("Wi-Fi Direct Proxy ($PROXY_HOST:$PROXY_PORT)")
.setContentText(contentText)
.setSmallIcon(android.R.drawable.stat_sys_tether_wifi)
.setContentIntent(pendingIntent)
.setOngoing(true)
.build()
}
fun updateNotification() {
if (!isRunning.get()) return
val formattedData = formatBytes(totalBytesUsed.get())
val text = "الأجهزة: $connectedClientsCount | الاستهلاك: $formattedData"
val manager = getSystemService(NotificationManager::class.java)
manager.notify(NOTIFICATION_ID, buildNotification(text))
}
private fun notifyListener() {
onStatsUpdated?.invoke(
totalBytesUsed.get(),
connectedClientsCount,
statusMessage,
isRunning.get()
)
}
fun getCurrentBytes(): Long = totalBytesUsed.get()
fun isServiceRunning(): Boolean = isRunning.get()
fun formatBytes(bytes: Long): String {
val mb = bytes / (1024.0 * 1024.0)
return if (mb >= 1024.0) {
String.format(Locale.US, "%.2f GB", mb / 1024.0)
} else {
String.format(Locale.US, "%.2f MB", mb)
}
}
override fun onDestroy() {
stopProxyAndGroup()
executor.shutdownNow()
super.onDestroy()
}
}
