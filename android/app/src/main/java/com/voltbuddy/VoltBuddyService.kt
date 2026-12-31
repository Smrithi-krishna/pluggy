package com.voltbuddy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

class VoltBuddyService : Service() {

    interface Listener {
        fun onConnectionChanged(statusText: String, connected: Boolean)
        fun onSyncData(data: JSONObject)
        fun onLocalBattery(percentage: Int, charging: Boolean)
    }

    inner class LocalBinder : Binder() {
        fun service(): VoltBuddyService = this@VoltBuddyService
    }

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var socketOpen = false

    @Volatile
    private var connecting = false

    @Volatile
    private var shouldReconnect = false

    private var reconnectDelayMs = INITIAL_RECONNECT_MS
    private var host: String = ""
    private var token: String = ""
    private var listener: Listener? = null

    var lastStatusText: String = "Disconnected"
        private set
    var isConnected: Boolean = false
        private set
    var lastSyncData: JSONObject? = null
        private set
    var lastPluggySettings: JSONObject? = null
        private set
    var localPercentage: Int? = null
        private set
    var localCharging: Boolean? = null
        private set

    private var lastSentPercentage: Int? = null
    private var lastSentCharging: Boolean? = null
    private var lastNotificationKey: String = ""
    private var receiverRegistered = false
    private var networkCallbackRegistered = false
    private var foregroundStarted = false

    private val heartbeatRunnable = object : Runnable {
        override fun run() {
            if (socketOpen) {
                socket?.send(JSONObject().put("type", "heartbeat").toString())
                mainHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
            }
        }
    }

    private val reconnectRunnable = Runnable {
        if (shouldReconnect) {
            openSocket()
        }
    }

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            readAndSendBattery(force = false, showFeedback = false)
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (shouldReconnect && !socketOpen && !connecting) {
                    reconnectDelayMs = INITIAL_RECONNECT_MS
                    mainHandler.removeCallbacks(reconnectRunnable)
                    openSocket()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannels()
        registerBatteryReceiver()
        registerNetworkCallback()
        readLocalBatterySnapshot()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                disconnectAndStop()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> {
                val nextHost = intent.getStringExtra(EXTRA_HOST)?.trim().orEmpty()
                val nextToken = intent.getStringExtra(EXTRA_TOKEN)?.trim().orEmpty()
                if (nextHost.isNotBlank() && nextToken.length >= 32) {
                    connect(nextHost, nextToken)
                    return START_STICKY
                }
            }
            null -> {
                val autoConnect = prefs().getBoolean("auto_connect", false)
                host = prefs().getString("backend_host", "").orEmpty().trim()
                token = prefs().getString("pairing_token", "").orEmpty().trim()
                if (autoConnect && host.isNotBlank() && token.length >= 32) {
                    startForegroundCompat("Reconnecting to laptop…")
                    shouldReconnect = true
                    reconnectDelayMs = INITIAL_RECONNECT_MS
                    openSocket()
                    return START_STICKY
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder = binder

    fun setListener(newListener: Listener?) {
        listener = newListener
        if (newListener != null) {
            newListener.onConnectionChanged(lastStatusText, isConnected)
            val pct = localPercentage
            val chg = localCharging
            if (pct != null && chg != null) {
                newListener.onLocalBattery(pct, chg)
            }
            lastSyncData?.let { newListener.onSyncData(it) }
        }
    }

    fun connect(newHost: String, newToken: String) {
        val trimmedHost = newHost.trim()
        val trimmedToken = newToken.trim()
        if (trimmedHost.isBlank() || trimmedHost.contains("/") || trimmedHost.contains(" ")) {
            notifyConnection("Enter a valid laptop IP address", false)
            return
        }
        if (trimmedToken.length < 32) {
            notifyConnection("Enter the pairing token shown by the Windows backend", false)
            return
        }
        if ((socketOpen || connecting) && shouldReconnect && host == trimmedHost && token == trimmedToken) {
            startForegroundCompat(lastStatusText)
            return
        }
        host = trimmedHost
        token = trimmedToken
        prefs().edit()
            .putString("backend_host", host)
            .putString("pairing_token", token)
            .putBoolean("auto_connect", true)
            .apply()
        startForegroundCompat("Connecting to laptop…")
        shouldReconnect = true
        reconnectDelayMs = INITIAL_RECONNECT_MS
        openSocket()
    }

    fun disconnectAndStop() {
        shouldReconnect = false
        socketOpen = false
        connecting = false
        prefs().edit().putBoolean("auto_connect", false).apply()
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.removeCallbacks(reconnectRunnable)
        socket?.close(1000, "Disconnected by user")
        socket = null
        lastSentPercentage = null
        lastSentCharging = null
        notifyConnection("Disconnected", false)
        if (foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
            foregroundStarted = false
        }
        stopSelf()
    }

    fun sendBatteryUpdate(showFeedback: Boolean = false) {
        readAndSendBattery(force = true, showFeedback = showFeedback)
    }

    fun sendPluggyAction(action: String, alertId: String): Boolean {
        val sent = socketOpen && socket?.send(
            JSONObject()
                .put("type", "action")
                .put("action", action)
                .put("alert_id", alertId)
                .toString(),
        ) == true
        if (!sent) {
            notifyConnection("Not connected — Pluggy action wasn't sent", isConnected)
        }
        return sent
    }

    fun getOkHttpClient(): OkHttpClient = httpClient

    private fun openSocket() {
        if (!shouldReconnect) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(heartbeatRunnable)
        socket?.cancel()
        socket = null
        socketOpen = false
        connecting = true
        notifyConnection("Connecting…", false)

        val request = try {
            Request.Builder()
                .url("ws://$host:8000/ws/android")
                .header("Authorization", "Bearer $token")
                .build()
        } catch (_: IllegalArgumentException) {
            shouldReconnect = false
            connecting = false
            notifyConnection("Enter a valid laptop IP address", false)
            return
        }

        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (socket !== webSocket) {
                    webSocket.cancel()
                    return
                }
                connecting = false
                socketOpen = true
                reconnectDelayMs = INITIAL_RECONNECT_MS
                lastSentPercentage = null
                lastSentCharging = null
                mainHandler.post {
                    notifyConnection("Connected to laptop", true)
                    startHeartbeat()
                    readAndSendBattery(force = true, showFeedback = false)
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                val message = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (message.optString("type")) {
                    "error" -> {
                        val err = message.optString("message", "Backend error")
                        mainHandler.post { notifyConnection(err, socketOpen) }
                    }
                    "sync" -> {
                        val data = message.optJSONObject("data") ?: return
                        mainHandler.post { handleSync(data) }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket !== webSocket) return
                connecting = false
                socketOpen = false
                mainHandler.post {
                    stopHeartbeat()
                    if (shouldReconnect) {
                        val secs = (reconnectDelayMs / 1000L).coerceAtLeast(1L)
                        notifyConnection("Connection lost — retrying in ${secs}s…", false)
                        scheduleReconnect()
                    } else {
                        notifyConnection("Disconnected", false)
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket !== webSocket) return
                connecting = false
                socketOpen = false
                mainHandler.post {
                    stopHeartbeat()
                    if (shouldReconnect) {
                        val secs = (reconnectDelayMs / 1000L).coerceAtLeast(1L)
                        notifyConnection("Connection lost — retrying in ${secs}s…", false)
                        scheduleReconnect()
                    } else if (code != 1000) {
                        notifyConnection("Disconnected", false)
                    }
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.postDelayed(reconnectRunnable, reconnectDelayMs)
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(MAX_RECONNECT_MS)
    }

    private fun startHeartbeat() {
        mainHandler.removeCallbacks(heartbeatRunnable)
        mainHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        mainHandler.removeCallbacks(heartbeatRunnable)
    }

    private fun readLocalBatterySnapshot(): Pair<Int, Boolean>? {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) return null
        val percentage = (level * 100f / scale).toInt().coerceIn(0, 100)
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        localPercentage = percentage
        localCharging = charging
        return percentage to charging
    }

    private fun readAndSendBattery(force: Boolean, showFeedback: Boolean) {
        val snapshot = readLocalBatterySnapshot()
        if (snapshot == null) {
            if (showFeedback) {
                notifyConnection("Android battery reading unavailable", isConnected)
            }
            return
        }
        val (percentage, charging) = snapshot
        mainHandler.post { listener?.onLocalBattery(percentage, charging) }

        val changed = percentage != lastSentPercentage || charging != lastSentCharging
        if (!force && !changed) return

        val sent = if (socketOpen) {
            socket?.send(
                JSONObject()
                    .put("percentage", percentage)
                    .put("charging", charging)
                    .toString(),
            ) == true
        } else {
            false
        }
        if (sent) {
            lastSentPercentage = percentage
            lastSentCharging = charging
        }
        if (showFeedback) {
            notifyConnection(
                if (sent) "Battery update sent" else "Not connected — reading refreshed",
                isConnected,
            )
        }
    }

    private fun handleSync(data: JSONObject) {
        lastSyncData = data
        val pluggy = data.optJSONObject("pluggy")
        val settings = pluggy?.optJSONObject("settings")
        if (settings != null) {
            lastPluggySettings = settings
        }
        updateOngoingNotification(data)
        handleAlertNotification(pluggy, settings)
        listener?.onSyncData(data)
    }

    private fun handleAlertNotification(pluggy: JSONObject?, settings: JSONObject?) {
        val alerts = pluggy?.optJSONArray("alerts")
        val activeAlert = (0 until (alerts?.length() ?: 0))
            .mapNotNull { alerts?.optJSONObject(it) }
            .firstOrNull {
                val st = it.optString("status")
                st == "active" || st == "reminding" || st == "snoozed"
            }

        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (activeAlert == null || settings?.optBoolean("notifications_enabled", true) == false) {
            manager.cancel(ALERT_NOTIFICATION_ID)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val alertId = activeAlert.optString("id")
        val alertStatus = activeAlert.optString("status")
        val updatedAt = activeAlert.optString("updated_at")
        val message = activeAlert.optString("message")
        val eventKey = "$alertId:$alertStatus:$updatedAt"
        if (eventKey == lastNotificationKey) return

        val soundEnabled = (settings?.optBoolean("sound_enabled", true) != false) &&
            settings?.optString("intensity", "balanced") != "quiet"
        val channelId = if (soundEnabled) ALERT_CHANNEL_AUDIBLE_ID else ALERT_CHANNEL_SILENT_ID

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
            .setContentTitle("Pluggy has a battery tip")
            .setContentText(message)
            .setContentIntent(openAppIntent())
            .setAutoCancel(true)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O && soundEnabled) {
            @Suppress("DEPRECATION")
            builder.setDefaults(Notification.DEFAULT_SOUND)
        }
        manager.notify(ALERT_NOTIFICATION_ID, builder.build())
        lastNotificationKey = eventKey
    }

    private fun updateOngoingNotification(data: JSONObject?) {
        if (!foregroundStarted) return
        val text = if (!isConnected) {
            lastStatusText
        } else {
            val phone = data?.optJSONObject("android")?.takeIf { !it.isNull("percentage") }
                ?.let { "Phone ${it.optInt("percentage")}%" }
            val laptop = data?.optJSONObject("windows")?.takeIf { !it.isNull("percentage") }
                ?.let { "Laptop ${it.optInt("percentage")}%" }
            listOfNotNull("Connected", phone, laptop).joinToString(" · ")
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(SERVICE_NOTIFICATION_ID, buildServiceNotification(text))
    }

    private fun notifyConnection(statusText: String, connected: Boolean) {
        lastStatusText = statusText
        isConnected = connected
        if (foregroundStarted) {
            updateOngoingNotification(lastSyncData)
        }
        listener?.onConnectionChanged(statusText, connected)
    }

    private fun startForegroundCompat(initialText: String) {
        val notification = buildServiceNotification(initialText)
        if (!foregroundStarted) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    SERVICE_NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(SERVICE_NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
        } else {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(SERVICE_NOTIFICATION_ID, notification)
        }
    }

    private fun buildServiceNotification(contentText: String): Notification {
        val disconnectIntent = Intent(this, VoltBuddyService::class.java).apply {
            action = ACTION_DISCONNECT
        }
        val disconnectPending = PendingIntent.getService(
            this,
            1,
            disconnectIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, SERVICE_CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.ic_lock_idle_charging)
            .setContentTitle("VoltBuddy monitoring")
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Disconnect",
                    disconnectPending,
                ).build(),
            )
            .build()
    }

    private fun openAppIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun ensureNotificationChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(
            NotificationChannel(
                SERVICE_CHANNEL_ID,
                "VoltBuddy background sync",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
            },
        )
        manager.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_AUDIBLE_ID,
                "Pluggy battery reminders",
                NotificationManager.IMPORTANCE_DEFAULT,
            ),
        )
        manager.createNotificationChannel(
            NotificationChannel(
                ALERT_CHANNEL_SILENT_ID,
                "Pluggy silent battery reminders",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setSound(null, null)
            },
        )
    }

    private fun registerBatteryReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(batteryReceiver, filter)
        }
        receiverRegistered = true
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun prefs() = getSharedPreferences("MainActivity", Context.MODE_PRIVATE)

    override fun onDestroy() {
        shouldReconnect = false
        mainHandler.removeCallbacksAndMessages(null)
        if (receiverRegistered) {
            runCatching { unregisterReceiver(batteryReceiver) }
            receiverRegistered = false
        }
        if (networkCallbackRegistered) {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            runCatching { cm?.unregisterNetworkCallback(networkCallback) }
            networkCallbackRegistered = false
        }
        socket?.close(1000, "Service stopped")
        socket = null
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CONNECT = "com.voltbuddy.action.CONNECT"
        const val ACTION_DISCONNECT = "com.voltbuddy.action.DISCONNECT"
        const val EXTRA_HOST = "host"
        const val EXTRA_TOKEN = "token"

        private const val SERVICE_NOTIFICATION_ID = 3700
        private const val ALERT_NOTIFICATION_ID = 3701
        private const val SERVICE_CHANNEL_ID = "voltbuddy-service"
        private const val ALERT_CHANNEL_AUDIBLE_ID = "pluggy-battery-audible"
        private const val ALERT_CHANNEL_SILENT_ID = "pluggy-battery-silent"
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val INITIAL_RECONNECT_MS = 2_000L
        private const val MAX_RECONNECT_MS = 30_000L
    }
}
