package com.example.wifidirectproxy

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.textfield.TextInputEditText

class MainActivity : AppCompatActivity() {

    private lateinit var etSsid: TextInputEditText
    private lateinit var etPassword: TextInputEditText
    private lateinit var etDataLimit: TextInputEditText
    private lateinit var tvStatus: TextView
    private lateinit var tvProxyInfo: TextView
    private lateinit var tvConnectedDevices: TextView
    private lateinit var tvDataUsage: TextView
    private lateinit var btnToggleService: Button
    private lateinit var btnBatteryOptimization: Button

    private var proxyService: ProxyService? = null
    private var isBound = false

    private val uiHandler = Handler(Looper.getMainLooper())
    private val statsRefreshRunnable = object : Runnable {
        override fun run() {
            proxyService?.let { service ->
                if (service.isServiceRunning()) {
                    service.fetchGroupDetails()
                    updateUi(
                        service.getCurrentBytes(),
                        service.connectedClientsCount,
                        service.statusMessage,
                        true
                    )
                }
            }
            uiHandler.postDelayed(this, 1500)
        }
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION) {
                proxyService?.fetchGroupDetails()
            }
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val localBinder = binder as ProxyService.LocalBinder
            proxyService = localBinder.getService()
            isBound = true

            proxyService?.onStatsUpdated = { bytes, clients, status, running ->
                runOnUiThread {
                    updateUi(bytes, clients, status, running)
                }
            }

            proxyService?.let { service ->
                updateUi(
                    service.getCurrentBytes(),
                    service.connectedClientsCount,
                    service.statusMessage,
                    service.isServiceRunning()
                )
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            proxyService?.onStatsUpdated = null
            proxyService = null
            isBound = false
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        val allGranted = permissions.values.all { it }
        if (allGranted) {
            startProxyService()
        } else {
            Toast.makeText(this, "يجب منح جميع الصلاحيات لعمل Wi-Fi Direct", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        initViews()
        setupListeners()
        checkBatteryOptimizationButtonState()
    }

    private fun initViews() {
        etSsid = findViewById(R.id.etSsid)
        etPassword = findViewById(R.id.etPassword)
        etDataLimit = findViewById(R.id.etDataLimit)
        tvStatus = findViewById(R.id.tvStatus)
        tvProxyInfo = findViewById(R.id.tvProxyInfo)
        tvConnectedDevices = findViewById(R.id.tvConnectedDevices)
        tvDataUsage = findViewById(R.id.tvDataUsage)
        btnToggleService = findViewById(R.id.btnToggleService)
        btnBatteryOptimization = findViewById(R.id.btnBatteryOptimization)
    }

    private fun setupListeners() {
        btnToggleService.setOnClickListener {
            if (proxyService?.isServiceRunning() == true) {
                stopProxyService()
            } else {
                checkPermissionsAndStart()
            }
        }

        btnBatteryOptimization.setOnClickListener {
            requestIgnoreBatteryOptimizations()
        }
    }

    private fun checkPermissionsAndStart() {
        val ssid = etSsid.text.toString().trim()
        val password = etPassword.text.toString().trim()

        if (ssid.isEmpty()) {
            etSsid.error = "أدخل اسم الشبكة"
            return
        }
        if (password.length < 8) {
            etPassword.error = "كلمة المرور يجب أن تكون 8 أحرف على الأقل"
            return
        }

        val requiredPermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requiredPermissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            requiredPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            requiredPermissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = requiredPermissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            startProxyService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startProxyService() {
        val ssid = etSsid.text.toString().trim()
        val password = etPassword.text.toString().trim()
        val limitMb = etDataLimit.text.toString().trim().toLongOrNull() ?: 0L

        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_START
            putExtra(ProxyService.EXTRA_SSID, ssid)
            putExtra(ProxyService.EXTRA_PASSWORD, password)
            putExtra(ProxyService.EXTRA_LIMIT_MB, limitMb)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        bindService(Intent(this, ProxyService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
    }

    private fun stopProxyService() {
        val intent = Intent(this, ProxyService::class.java).apply {
            action = ProxyService.ACTION_STOP
        }
        startService(intent)
    }

    @SuppressLint("BatteryLife")
    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } else {
                Toast.makeText(this, "التطبيق مستثنى بالفعل من توفير البطارية", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun checkBatteryOptimizationButtonState() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
                btnBatteryOptimization.text = "✓ مستثنى من توفير البطارية"
                btnBatteryOptimization.setTextColor(Color.parseColor("#2E7D32"))
            }
        }
    }

    private fun updateUi(bytes: Long, clients: Int, status: String, running: Boolean) {
        tvStatus.text = "الحالة: $status"
        tvConnectedDevices.text = "الأجهزة المتصلة حالياً: $clients"

        val formattedData = proxyService?.formatBytes(bytes) ?: "0.00 MB"
        tvDataUsage.text = "البيانات المستهلكة: $formattedData"

        if (running) {
            tvStatus.setTextColor(Color.parseColor("#2E7D32"))
            btnToggleService.text = "إيقاف البث والبروكسي"
            btnToggleService.setBackgroundColor(Color.parseColor("#C62828"))
            etSsid.isEnabled = false
            etPassword.isEnabled = false
            etDataLimit.isEnabled = false

            val activeSsid = proxyService?.currentSsid ?: etSsid.text.toString()
            val activePass = proxyService?.currentPassword ?: etPassword.text.toString()
            tvProxyInfo.text = "الشبكة: $activeSsid | الرمز: $activePass\nالبروكسي: 192.168.49.1 | المنفذ: 8080"
        } else {
            tvStatus.setTextColor(Color.parseColor("#D32F2F"))
            btnToggleService.text = "تشغيل البث والبروكسي"
            btnToggleService.setBackgroundColor(Color.parseColor("#2E7D32"))
            etSsid.isEnabled = true
            etPassword.isEnabled = true
            etDataLimit.isEnabled = true
            tvProxyInfo.text = "البروكسي: 192.168.49.1 | المنفذ: 8080"
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, ProxyService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)

        val filter = IntentFilter(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
        registerReceiver(p2pReceiver, filter)
uiHandler.post(statsRefreshRunnable)
}
override fun onResume() {
super.onResume()
checkBatteryOptimizationButtonState()
}
override fun onStop() {
super.onStop()
uiHandler.removeCallbacks(statsRefreshRunnable)
try {
unregisterReceiver(p2pReceiver)
} catch (_: Exception) {}
if (isBound) {
proxyService?.onStatsUpdated = null
unbindService(serviceConnection)
isBound = false
}
}
}
