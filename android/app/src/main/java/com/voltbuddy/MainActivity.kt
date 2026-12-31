package com.voltbuddy

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.TextView
import android.widget.ArrayAdapter
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : Activity() {
    private val httpClient = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()
    @Volatile
    private var socket: WebSocket? = null
    private val reconnectHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var shouldReconnect = false
    @Volatile
    private var socketOpen = false
    private val heartbeatHandler = Handler(Looper.getMainLooper())
    private val heartbeatRunnable: Runnable = object : Runnable {
        override fun run() {
            sendHeartbeat()
            if (socketOpen) heartbeatHandler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }
    private lateinit var addressInput: EditText
    private lateinit var connectionLabel: TextView
    private lateinit var batteryLabel: TextView
    private lateinit var pairingTokenInput: EditText
    private lateinit var pluggyView: PluggyView
    private lateinit var pluggyMessage: TextView
    private lateinit var pluggyHint: TextView
    private lateinit var snoozeButton: Button
    private lateinit var dismissButton: Button
    private lateinit var remindButton: Button
    private lateinit var lowThresholdInput: EditText
    private lateinit var fullThresholdInput: EditText
    private lateinit var notificationsToggle: CheckBox
    private lateinit var soundToggle: CheckBox
    private lateinit var intensityInput: Spinner
    private var textToSpeech: TextToSpeech? = null
    private var currentAlertId: String? = null
    private var lastSpokenAlert = ""
    private var lastNotificationKey = ""
    private var applyingSyncedSettings = false
    private var receiverRegistered = false

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runOnUiThread { refreshBatteryLabel() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        addressInput.setText(getPreferences(MODE_PRIVATE).getString("backend_host", ""))
        pairingTokenInput.setText(getPreferences(MODE_PRIVATE).getString("pairing_token", ""))
        val batteryFilter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(batteryReceiver, batteryFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(batteryReceiver, batteryFilter)
        }
        receiverRegistered = true
        textToSpeech = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                textToSpeech?.language = Locale.getDefault()
                textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        runOnUiThread { pluggyView.expression = "speaking" }
                    }

                    override fun onDone(utteranceId: String?) {
                        runOnUiThread {
                            val alert = currentAlertExpression
                            pluggyView.expression = alert
                        }
                    }

                    @Deprecated("Required by the Android speech callback API.")
                    override fun onError(utteranceId: String?) {
                        onDone(utteranceId)
                    }
                })
            }
        }
        refreshBatteryLabel()
        if (addressInput.text.toString().isNotBlank() && pairingTokenInput.text.toString().isNotBlank()) {
            connectToBackend()
        }
    }

    private fun buildScreen() {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(28, 36, 28, 24)
            setBackgroundColor(0xFFF6F7FB.toInt())
        }
        val title = TextView(this).apply {
            text = "VoltBuddy"
            textSize = 28f
            setTextColor(0xFF202630.toInt())
            gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "Your phone and laptop, in sync."
            textSize = 15f
            setTextColor(0xFF858B99.toInt())
            gravity = Gravity.CENTER
        }
        addressInput = EditText(this).apply {
            hint = "Windows laptop IP address"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_URI
            setTextColor(0xFF202630.toInt())
        }
        connectionLabel = TextView(this).apply {
            textSize = 14f
            setTextColor(0xFF65707D.toInt())
            gravity = Gravity.CENTER
        }
        batteryLabel = TextView(this).apply {
            textSize = 22f
            setTextColor(0xFF202630.toInt())
            gravity = Gravity.CENTER
        }
        val connectButton = Button(this).apply {
            text = "Connect"
            setOnClickListener { connectToBackend() }
        }
        val disconnectButton = Button(this).apply {
            text = "Disconnect"
            setOnClickListener {
                shouldReconnect = false
                socketOpen = false
                reconnectHandler.removeCallbacksAndMessages(null)
                stopHeartbeat()
                socket?.close(1000, "Disconnected by user")
                socket = null
                updateConnectionLabel("Disconnected")
            }
        }
        val sendButton = Button(this).apply {
            text = "Send test update"
            setOnClickListener { sendBatteryUpdate(showFeedback = true) }
        }
        val help = TextView(this).apply {
            text = "Enter the laptop's current Wi-Fi IP. Keep both devices on the same network."
            textSize = 13f
            setTextColor(0xFF858B99.toInt())
            gravity = Gravity.CENTER
        }
        val pluggyTitle = TextView(this).apply {
            text = "Pluggy · your little battery pal"
            textSize = 18f
            setTextColor(0xFF202630.toInt())
            gravity = Gravity.CENTER
        }
        pluggyView = PluggyView(this)
        pluggyMessage = TextView(this).apply {
            text = "I’ll keep an eye on things."
            textSize = 14f
            setTextColor(0xFF65707D.toInt())
            gravity = Gravity.CENTER
        }
        pluggyHint = TextView(this).apply {
            text = "Friendly reminders, only when your battery needs a hand."
            textSize = 12f
            setTextColor(0xFF858B99.toInt())
            gravity = Gravity.CENTER
        }
        snoozeButton = Button(this).apply {
            text = "Snooze · 2 min"
            setOnClickListener { sendPluggyAction("snooze") }
        }
        dismissButton = Button(this).apply {
            text = "Dismiss"
            setOnClickListener { sendPluggyAction("dismiss") }
        }
        remindButton = Button(this).apply {
            text = "Remind me"
            setOnClickListener { sendPluggyAction("remind") }
        }
        val talkButton = Button(this).apply {
            text = "Talk to Pluggy"
            setOnClickListener { startSpeechCommand() }
        }
        lowThresholdInput = EditText(this).apply {
            hint = "Low % (20)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(0xFF202630.toInt())
        }
        fullThresholdInput = EditText(this).apply {
            hint = "Full % (100)"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setTextColor(0xFF202630.toInt())
        }
        pairingTokenInput = EditText(this).apply {
            hint = "Pairing token from Windows backend"
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(0xFF202630.toInt())
        }
        notificationsToggle = CheckBox(this).apply {
            text = "Notifications"
            setTextColor(0xFF65707D.toInt())
            setOnCheckedChangeListener { _, checked ->
                if (!applyingSyncedSettings && checked &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                        NOTIFICATION_PERMISSION_REQUEST,
                    )
                }
            }
        }
        soundToggle = CheckBox(this).apply {
            text = "Sound & voice"
            setTextColor(0xFF65707D.toInt())
        }
        intensityInput = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("quiet", "balanced", "playful"),
            )
        }
        val saveThresholds = Button(this).apply {
            text = "Save Pluggy preferences"
            setOnClickListener { savePluggySettings() }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            addView(snoozeButton, params(0, WRAP_CONTENT, 4, 0, 4, 0).apply { weight = 1f })
            addView(dismissButton, params(0, WRAP_CONTENT, 4, 0, 4, 0).apply { weight = 1f })
            addView(remindButton, params(0, WRAP_CONTENT, 4, 0, 4, 0).apply { weight = 1f })
        }
        val thresholdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(lowThresholdInput, params(0, WRAP_CONTENT, 4, 0, 4, 0).apply { weight = 1f })
            addView(fullThresholdInput, params(0, WRAP_CONTENT, 4, 0, 4, 0).apply { weight = 1f })
        }
        val preferenceRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(notificationsToggle, params(0, WRAP_CONTENT).apply { weight = 1f })
            addView(soundToggle, params(0, WRAP_CONTENT).apply { weight = 1f })
            addView(intensityInput, params(0, WRAP_CONTENT).apply { weight = 1f })
        }
        content.addView(title, params(WRAP_CONTENT, WRAP_CONTENT, 0, 0, 0, 8))
        content.addView(subtitle, params(WRAP_CONTENT, WRAP_CONTENT, 0, 0, 0, 24))
        content.addView(addressInput, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 12))
        content.addView(pairingTokenInput, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 8))
        content.addView(connectButton, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 4))
        content.addView(disconnectButton, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 15))
        content.addView(connectionLabel, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 12))
        content.addView(batteryLabel, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 12))
        content.addView(sendButton, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 20))
        content.addView(pluggyTitle, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 8))
        content.addView(pluggyView, params(116, 116, 0, 0, 0, 4))
        content.addView(pluggyMessage, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 4))
        content.addView(pluggyHint, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 6))
        content.addView(actions, params(MATCH_PARENT, WRAP_CONTENT))
        content.addView(talkButton, params(MATCH_PARENT, WRAP_CONTENT, 0, 4, 0, 10))
        content.addView(thresholdRow, params(MATCH_PARENT, WRAP_CONTENT, 0, 4, 0, 0))
        content.addView(preferenceRow, params(MATCH_PARENT, WRAP_CONTENT, 0, 4, 0, 0))
        content.addView(saveThresholds, params(MATCH_PARENT, WRAP_CONTENT, 0, 0, 0, 10))
        content.addView(help, params(MATCH_PARENT, WRAP_CONTENT))
        val scrollView = ScrollView(this).apply {
            addView(content, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(scrollView)
        actions.visibility = ViewGroup.GONE
    }

    private fun params(
        width: Int,
        height: Int,
        left: Int = 0,
        top: Int = 0,
        right: Int = 0,
        bottom: Int = 0,
    ) = LinearLayout.LayoutParams(width, height).apply {
        setMargins(left, top, right, bottom)
    }

    private fun connectToBackend() {
        val host = addressInput.text.toString().trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        val token = pairingTokenInput.text.toString().trim()
        if (host.isBlank() || host.contains("/") || host.contains(" ")) {
            updateConnectionLabel("Enter a valid laptop IP address")
            return
        }
        if (token.length < 32) {
            updateConnectionLabel("Enter the pairing token shown by the Windows backend")
            return
        }
        getPreferences(MODE_PRIVATE).edit().putString("backend_host", host).apply()
        getPreferences(MODE_PRIVATE).edit().putString("pairing_token", token).apply()
        shouldReconnect = true
        socket?.cancel()
        socketOpen = false
        updateConnectionLabel("Connecting…")
        val request = try {
            Request.Builder()
                .url("ws://$host:8000/ws/android")
                .header("Authorization", "Bearer $token")
                .build()
        } catch (_: IllegalArgumentException) {
            shouldReconnect = false
            updateConnectionLabel("Enter a valid laptop IP address")
            return
        }
        socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (socket !== webSocket) {
                    webSocket.cancel()
                    return
                }
                socketOpen = true
                runOnUiThread {
                    updateConnectionLabel("Connected to laptop")
                    startHeartbeat()
                }
                sendBatteryUpdate()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (socket !== webSocket) return
                val message = runCatching { JSONObject(text) }.getOrNull()
                when (message?.optString("type")) {
                    "error" -> updateConnectionLabel(message.optString("message"))
                    "sync" -> {
                        val data = message.optJSONObject("data") ?: return
                        runOnUiThread { renderPluggyState(data) }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket !== webSocket) return
                socketOpen = false
                runOnUiThread {
                    stopHeartbeat()
                    updateConnectionLabel("Connection lost — retrying…")
                    scheduleReconnect()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket !== webSocket) return
                socketOpen = false
                runOnUiThread {
                    stopHeartbeat()
                    if (shouldReconnect) {
                        updateConnectionLabel("Connection lost — retrying…")
                        scheduleReconnect()
                    } else if (code != 1000) {
                        updateConnectionLabel("Disconnected")
                    }
                }
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnectHandler.postDelayed({
            if (shouldReconnect) connectToBackend()
        }, 2000)
    }

    // Heartbeats refresh connection freshness on the backend only. They carry no battery
    // data, so they never create readings, alerts, or change the reading timestamp.
    private fun startHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
        heartbeatHandler.postDelayed(heartbeatRunnable, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        heartbeatHandler.removeCallbacks(heartbeatRunnable)
    }

    private fun sendHeartbeat() {
        if (!socketOpen) return
        socket?.send(JSONObject().put("type", "heartbeat").toString())
    }

    private fun sendBatteryUpdate(showFeedback: Boolean = false) {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level < 0 || scale <= 0) {
            updateConnectionLabel("Android battery reading unavailable")
            return
        }
        val percentage = (level * 100f / scale).toInt().coerceIn(0, 100)
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        runOnUiThread {
            batteryLabel.text = "$percentage% · ${if (charging) "Charging" else "On battery"}"
        }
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
        if (showFeedback) {
            updateConnectionLabel(if (sent) "Battery update sent" else "Not connected — reading refreshed")
        }
    }

    private fun refreshBatteryLabel() {
        sendBatteryUpdate()
        if (socket == null) {
            val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level >= 0 && scale > 0) {
                batteryLabel.text = "${(level * 100f / scale).toInt()}% · Not connected"
            }
        }
    }

    private fun renderPluggyState(data: JSONObject) {
        data.optJSONObject("android")?.let { battery ->
            if (!battery.isNull("percentage")) {
                val percent = battery.optInt("percentage")
                val charging = battery.optBoolean("charging")
                batteryLabel.text = "$percent% · ${if (charging) "Charging" else "On battery"}"
            }
        }
        val pluggy = data.optJSONObject("pluggy") ?: return
        val settings = pluggy.optJSONObject("settings") ?: return
        lastPluggySettings = settings
        if (!lowThresholdInput.hasFocus()) {
            lowThresholdInput.setText(settings.optInt("low_threshold", 20).toString())
        }
        if (!fullThresholdInput.hasFocus()) {
            fullThresholdInput.setText(settings.optInt("full_threshold", 100).toString())
        }
        applyingSyncedSettings = true
        notificationsToggle.isChecked = settings.optBoolean("notifications_enabled", true)
        soundToggle.isChecked = settings.optBoolean("sound_enabled", true)
        val intensity = settings.optString("intensity", "balanced")
        val intensityPosition = listOf("quiet", "balanced", "playful").indexOf(intensity)
        if (intensityPosition >= 0 && !intensityInput.hasFocus()) {
            intensityInput.setSelection(intensityPosition)
        }
        applyingSyncedSettings = false
        val alerts = pluggy.optJSONArray("alerts")
        val alert = (0 until (alerts?.length() ?: 0))
            .mapNotNull { alerts?.optJSONObject(it) }
            .firstOrNull {
                it.optString("status") == "active" ||
                    it.optString("status") == "reminding" ||
                    it.optString("status") == "snoozed"
            }
        val actions = snoozeButton.parent as? ViewGroup
        if (alert == null) {
            currentAlertId = null
            val androidConnected = data.optJSONObject("android")?.optBoolean("connected", false) == true
            val androidCharging = data.optJSONObject("android")?.optBoolean("charging", false) == true
            currentAlertExpression = when {
                !androidConnected -> "disconnected"
                androidCharging -> "charging"
                else -> "idle"
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
            pluggyView.expression = currentAlertExpression
            pluggyMessage.text = "I’ll keep an eye on things."
            pluggyHint.text = "Friendly reminders, only when your battery needs a hand."
            actions?.visibility = ViewGroup.GONE
            return
        }
        currentAlertId = alert.optString("id")
        val alertStatus = alert.optString("status")
        pluggyView.expression = when (alertStatus) {
            "snoozed" -> "sleeping"
            "reminding" -> "speaking"
            else -> alert.optString("expression", "concerned")
        }
        currentAlertExpression = alert.optString("expression", "concerned")
        pluggyMessage.text = alert.optString("message")
        pluggyHint.text = when (alertStatus) {
            "snoozed" -> "Taking a tiny nap. I’ll check again in two minutes."
            "reminding" -> "A little nudge is set for two minutes from now."
            else -> "Here’s a gentle heads-up from Pluggy."
        }
        actions?.visibility = ViewGroup.VISIBLE
        if (settings.optBoolean("notifications_enabled", true)) {
            postPluggyNotification(
                alert.optString("id"),
                alertStatus,
                alert.optString("updated_at"),
                alert.optString("message"),
            )
        } else {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(NOTIFICATION_ID)
        }
        val speechKey =
            "${alert.optString("id")}:$alertStatus:${alert.optString("updated_at")}"
        if (
            settings.optBoolean("sound_enabled", true) &&
            intensity != "quiet" &&
            alertStatus != "snoozed" &&
            speechKey != lastSpokenAlert
        ) {
            lastSpokenAlert = speechKey
            val phrase = if (intensity == "playful") "Hey! ${alert.optString("message")}" else alert.optString("message")
            speak(phrase)
        }
    }

    private fun postPluggyNotification(
        alertId: String,
        alertStatus: String,
        updatedAt: String,
        message: String,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.createNotificationChannel(
                NotificationChannel(
                    NOTIFICATION_CHANNEL,
                    "Pluggy battery reminders",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ),
            )
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(android.R.drawable.ic_lock_idle_low_battery)
            .setContentTitle("Pluggy has a battery tip")
            .setContentText(message)
            .setAutoCancel(true)
        val settings = (lastPluggySettings ?: return)
        val soundEnabled = settings.optBoolean("sound_enabled", true) &&
            settings.optString("intensity", "balanced") != "quiet"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (!soundEnabled) {
                builder.setSound(null)
            }
        } else if (soundEnabled) {
            @Suppress("DEPRECATION")
            builder.setDefaults(Notification.DEFAULT_SOUND)
        }
        val eventKey = "$alertId:$alertStatus:$updatedAt"
        if (eventKey == lastNotificationKey) return
        lastNotificationKey = eventKey
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(NOTIFICATION_ID, builder.build())
    }

    private var lastPluggySettings: JSONObject? = null
    private var currentAlertExpression = "idle"

    private fun sendPluggyAction(action: String) {
        val alertId = currentAlertId ?: return
        val sent = socketOpen && socket?.send(
            JSONObject()
                .put("type", "action")
                .put("action", action)
                .put("alert_id", alertId)
                .toString(),
        ) == true
        if (!sent) updateConnectionLabel("Not connected — Pluggy action wasn't sent")
    }

    private fun savePluggySettings() {
        val host = addressInput.text.toString().trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        val token = pairingTokenInput.text.toString().trim()
        val low = lowThresholdInput.text.toString().toIntOrNull()
        val full = fullThresholdInput.text.toString().toIntOrNull()
        if (
            host.isBlank() || token.length < 32 || low == null || full == null ||
            low !in 1..99 || full !in 50..100 || full <= low
        ) {
            updateConnectionLabel("Enter the pairing token and valid low/full thresholds")
            return
        }
        val json = JSONObject()
            .put("low_threshold", low)
            .put("full_threshold", full)
            .put("notifications_enabled", notificationsToggle.isChecked)
            .put("sound_enabled", soundToggle.isChecked)
            .put("intensity", intensityInput.selectedItem.toString())
        val request = Request.Builder()
            .url("http://$host:8000/api/pluggy/settings")
            .header("Authorization", "Bearer $token")
            .put(json.toString().toRequestBody("application/json".toMediaType()))
            .build()
        httpClient.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, error: java.io.IOException) {
                updateConnectionLabel("Could not save Pluggy settings")
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use {
                    updateConnectionLabel(
                        if (it.isSuccessful) "Pluggy's shared settings saved"
                        else "Settings rejected — check the values",
                    )
                }
            }
        })
    }

    @Deprecated("Use the Activity Result API in a future Android UI refresh.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (
            requestCode == NOTIFICATION_PERMISSION_REQUEST &&
            grantResults.firstOrNull() != PackageManager.PERMISSION_GRANTED
        ) {
            applyingSyncedSettings = true
            notificationsToggle.isChecked = false
            applyingSyncedSettings = false
            updateConnectionLabel("Notification permission denied")
        }
    }

    private fun startSpeechCommand() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Say snooze, dismiss, or remind me")
        }
        try {
            startActivityForResult(intent, SPEECH_REQUEST)
        } catch (_: ActivityNotFoundException) {
            updateConnectionLabel("Voice input unavailable — use Pluggy's buttons")
        }
    }

    @Deprecated("Uses the system speech recognition activity for an optional voice command.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SPEECH_REQUEST || resultCode != RESULT_OK) return
        val command = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull()?.lowercase(Locale.getDefault()) ?: return
        when {
            command.contains("snooze") -> sendPluggyAction("snooze")
            command.contains("dismiss") -> sendPluggyAction("dismiss")
            command.contains("remind") -> sendPluggyAction("remind")
            else -> speak("Try saying snooze, dismiss, or remind me.")
        }
    }

    private fun speak(message: String) {
        if (lastPluggySettings?.optBoolean("sound_enabled", true) != false &&
            lastPluggySettings?.optString("intensity", "balanced") != "quiet"
        ) {
            textToSpeech?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "pluggy-alert")
        }
    }

    private fun updateConnectionLabel(message: String) {
        runOnUiThread { connectionLabel.text = message }
    }

    override fun onDestroy() {
        shouldReconnect = false
        reconnectHandler.removeCallbacksAndMessages(null)
        stopHeartbeat()
        if (receiverRegistered) unregisterReceiver(batteryReceiver)
        socket?.close(1000, "App closed")
        textToSpeech?.shutdown()
        httpClient.dispatcher.executorService.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val SPEECH_REQUEST = 4107
        private const val NOTIFICATION_PERMISSION_REQUEST = 4108
        private const val NOTIFICATION_ID = 3701
        private const val NOTIFICATION_CHANNEL = "pluggy-battery"
        private const val HEARTBEAT_INTERVAL_MS = 30_000L
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
