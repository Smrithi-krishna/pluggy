package com.voltbuddy

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class MainActivity : Activity(), VoltBuddyService.Listener {

    private val uiHandler = Handler(Looper.getMainLooper())
    private var service: VoltBuddyService? = null
    private var bound = false
    private var isConnected = false
    private var lastSyncData: JSONObject? = null
    private var lastPluggySettings: JSONObject? = null
    private var currentAlertId: String? = null
    private var currentAlertExpression = "disconnected"
    private var lastSpokenAlert = ""
    private var isSpeaking = false
    private var speechToken = 0
    private var speechFallbackRunnable: Runnable? = null
    private var applyingSyncedSettings = false
    private var settingsDirty = false
    private var spinnerInitialized = false
    private var programmaticSpinnerPosition: Int? = null
    private var notificationPermissionRequestedThisSession = false
    private var textToSpeech: TextToSpeech? = null

    private val freshnessTick = object : Runnable {
        override fun run() {
            lastSyncData?.let { renderPluggyState(it) }
            refreshBatteryOptimizationNote()
            uiHandler.postDelayed(this, 15_000L)
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val local = (binder as? VoltBuddyService.LocalBinder)?.service() ?: return
            service = local
            bound = true
            local.setListener(this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            service = null
        }
    }

    // Header & status
    private lateinit var statusPill: TextView
    private lateinit var statusDot: View
    private lateinit var connectionLabel: TextView

    // Pluggy card
    private lateinit var pluggyView: PluggyView
    private lateinit var pluggyMessage: TextView
    private lateinit var pluggyHint: TextView
    private lateinit var actionsRow: LinearLayout
    private lateinit var snoozeButton: Button
    private lateinit var dismissButton: Button
    private lateinit var remindButton: Button

    // Device cards
    private lateinit var phoneConnText: TextView
    private lateinit var phoneConnDot: View
    private lateinit var phonePercentText: TextView
    private lateinit var phonePercentSub: TextView
    private lateinit var phoneProgress: ProgressBar
    private lateinit var phoneChargeText: TextView
    private lateinit var phoneFreshText: TextView

    private lateinit var laptopConnText: TextView
    private lateinit var laptopConnDot: View
    private lateinit var laptopPercentText: TextView
    private lateinit var laptopPercentSub: TextView
    private lateinit var laptopProgress: ProgressBar
    private lateinit var laptopChargeText: TextView
    private lateinit var laptopFreshText: TextView

    // Connection & background
    private lateinit var addressInput: EditText
    private lateinit var pairingTokenInput: EditText
    private lateinit var batteryOptHint: TextView
    private lateinit var batteryOptButton: Button

    // Settings
    private lateinit var lowThresholdInput: EditText
    private lateinit var fullThresholdInput: EditText
    private lateinit var notificationsToggle: CheckBox
    private lateinit var soundToggle: CheckBox
    private lateinit var intensityInput: Spinner
    private lateinit var settingsStatusText: TextView

    // Alert history
    private lateinit var historyContainer: LinearLayout

    private val Int.dp: Int
        get() = (this * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()

        val prefs = getPreferences(MODE_PRIVATE)
        addressInput.setText(prefs.getString("backend_host", ""))
        pairingTokenInput.setText(prefs.getString("pairing_token", ""))

        textToSpeech = TextToSpeech(this) { result ->
            if (result == TextToSpeech.SUCCESS) {
                textToSpeech?.language = Locale.getDefault()
                textToSpeech?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val token = utteranceId?.removePrefix("pluggy-alert:")?.toIntOrNull() ?: return
                        runOnUiThread {
                            if (token == speechToken) {
                                isSpeaking = true
                                pluggyView.expression = "speaking"
                            }
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        val token = utteranceId?.removePrefix("pluggy-alert:")?.toIntOrNull() ?: return
                        runOnUiThread { finishSpeaking(token) }
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        onDone(utteranceId)
                    }

                    @Deprecated("Required by the Android speech callback API.")
                    override fun onError(utteranceId: String?) {
                        onDone(utteranceId)
                    }
                })
            }
        }

        val autoConnect = prefs.getBoolean("auto_connect", false)
        val savedHost = addressInput.text.toString().trim()
        val savedToken = pairingTokenInput.text.toString().trim()
        if (savedInstanceState == null &&
            (autoConnect || savedHost.isNotBlank()) &&
            savedHost.isNotBlank() &&
            savedToken.length >= 32
        ) {
            connectToBackend()
        }
        refreshBatteryOptimizationNote()
    }

    override fun onResume() {
        super.onResume()
        refreshNotificationPermissionUi(lastPluggySettings)
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, VoltBuddyService::class.java)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        uiHandler.postDelayed(freshnessTick, 15_000L)
    }

    override fun onStop() {
        uiHandler.removeCallbacks(freshnessTick)
        if (bound) {
            service?.setListener(null)
            unbindService(serviceConnection)
            bound = false
            service = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        speechToken += 1
        speechFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        speechFallbackRunnable = null
        isSpeaking = false
        textToSpeech?.stop()
        textToSpeech?.shutdown()
        super.onDestroy()
    }

    // VoltBuddyService.Listener callbacks
    override fun onConnectionChanged(statusText: String, connected: Boolean) {
        runOnUiThread {
            isConnected = connected
            connectionLabel.text = statusText
            statusPill.text = if (connected) "Live sync" else "Offline"
            statusPill.setTextColor(if (connected) COLOR_MINT_DARK else COLOR_MUTED)
            statusDot.background = circleDrawable(if (connected) COLOR_MINT else 0xFFC4C9D3.toInt())
            if (!connected && lastSyncData == null) {
                pluggyView.expression = "disconnected"
            } else {
                lastSyncData?.let { renderPluggyState(it) }
            }
        }
    }

    override fun onLocalBattery(percentage: Int, charging: Boolean) {
        runOnUiThread {
            if (lastSyncData == null || !isConnected) {
                phonePercentText.text = "$percentage%"
                phonePercentSub.text = if (isConnected) "live" else "local"
                phoneProgress.progress = percentage
                phoneChargeText.text = if (charging) "⚡ Charging" else "◉ On battery"
                phoneFreshText.text = if (isConnected) "Waiting for sync…" else "Not connected to laptop"
            }
        }
    }

    override fun onSyncData(data: JSONObject) {
        runOnUiThread {
            lastSyncData = data
            renderPluggyState(data)
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 20.dp, 16.dp, 28.dp)
            setBackgroundColor(COLOR_BG)
        }

        // Top header bar
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val appTitle = TextView(this@MainActivity).apply {
                text = "VoltBuddy"
                textSize = 24f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_INK)
            }
            val subtitle = TextView(this@MainActivity).apply {
                text = "Phone & laptop battery sync"
                textSize = 13f
                setTextColor(COLOR_MUTED)
            }
            addView(appTitle)
            addView(subtitle)
        }
        statusDot = View(this).apply {
            background = circleDrawable(0xFFC4C9D3.toInt())
        }
        statusPill = TextView(this).apply {
            text = "Offline"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_MUTED)
        }
        val pillWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(12.dp, 7.dp, 12.dp, 7.dp)
            background = cardDrawable(COLOR_WHITE, COLOR_BORDER, 20.dp)
            addView(statusDot, params(8.dp, 8.dp, right = 6.dp))
            addView(statusPill)
        }
        header.addView(titleCol, params(0, WRAP_CONTENT).apply { weight = 1f })
        header.addView(pillWrap, params(WRAP_CONTENT, WRAP_CONTENT))
        root.addView(header, params(MATCH_PARENT, WRAP_CONTENT, bottom = 14.dp))

        // Pluggy hero card
        val pluggyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 16.dp, 16.dp, 16.dp)
            background = cardDrawable(COLOR_MINT_SOFT, COLOR_MINT_BORDER, 20.dp)
        }
        val pluggyTop = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pluggyView = PluggyView(this)
        val pluggyTextCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val kicker = TextView(this@MainActivity).apply {
                text = "PLUGGY · BATTERY PAL"
                textSize = 10f
                typeface = Typeface.DEFAULT_BOLD
                letterSpacing = 0.08f
                setTextColor(COLOR_MINT_DARK)
            }
            pluggyMessage = TextView(this@MainActivity).apply {
                text = "I’ll keep an eye on things."
                textSize = 16f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_INK)
            }
            pluggyHint = TextView(this@MainActivity).apply {
                text = "Friendly reminders, only when a battery needs a hand."
                textSize = 12f
                setTextColor(COLOR_SLATE)
            }
            addView(kicker, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
            addView(pluggyMessage, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
            addView(pluggyHint, params(MATCH_PARENT, WRAP_CONTENT))
        }
        pluggyTop.addView(pluggyView, params(92.dp, 92.dp, right = 12.dp))
        pluggyTop.addView(pluggyTextCol, params(0, WRAP_CONTENT).apply { weight = 1f })
        pluggyCard.addView(pluggyTop, params(MATCH_PARENT, WRAP_CONTENT))

        snoozeButton = styledButton("Snooze · 2m", COLOR_MINT_DARK, COLOR_WHITE) { sendPluggyAction("snooze") }
        dismissButton = styledButton("Dismiss", 0xFFEAF0EE.toInt(), COLOR_SLATE) { sendPluggyAction("dismiss") }
        remindButton = styledButton("Remind me", COLOR_CORAL_SOFT, COLOR_CORAL_DARK) { sendPluggyAction("remind") }
        actionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            addView(snoozeButton, params(0, WRAP_CONTENT, right = 6.dp).apply { weight = 1f })
            addView(dismissButton, params(0, WRAP_CONTENT, right = 6.dp).apply { weight = 1f })
            addView(remindButton, params(0, WRAP_CONTENT).apply { weight = 1f })
        }
        pluggyCard.addView(actionsRow, params(MATCH_PARENT, WRAP_CONTENT, top = 12.dp))

        val talkButton = styledButton("Talk to Pluggy", COLOR_WHITE, COLOR_MINT_DARK, COLOR_MINT_BORDER) {
            startSpeechCommand()
        }
        pluggyCard.addView(talkButton, params(MATCH_PARENT, WRAP_CONTENT, top = 10.dp))
        root.addView(pluggyCard, params(MATCH_PARENT, WRAP_CONTENT, bottom = 14.dp))

        // Device cards row (Phone & Laptop)
        val devicesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val phoneCard = buildDeviceCard(
            title = "Android phone",
            isLaptop = false,
            onRefs = { connDot, connText, pctText, pctSub, bar, charge, fresh ->
                phoneConnDot = connDot
                phoneConnText = connText
                phonePercentText = pctText
                phonePercentSub = pctSub
                phoneProgress = bar
                phoneChargeText = charge
                phoneFreshText = fresh
            },
        )
        val laptopCard = buildDeviceCard(
            title = "Windows laptop",
            isLaptop = true,
            onRefs = { connDot, connText, pctText, pctSub, bar, charge, fresh ->
                laptopConnDot = connDot
                laptopConnText = connText
                laptopPercentText = pctText
                laptopPercentSub = pctSub
                laptopProgress = bar
                laptopChargeText = charge
                laptopFreshText = fresh
            },
        )
        devicesRow.addView(phoneCard, params(0, WRAP_CONTENT, right = 8.dp).apply { weight = 1f })
        devicesRow.addView(laptopCard, params(0, WRAP_CONTENT).apply { weight = 1f })
        root.addView(devicesRow, params(MATCH_PARENT, WRAP_CONTENT, bottom = 14.dp))

        // Connection & background card
        val connCard = createSectionCard("Connection & background sync")
        addressInput = styledInput("Windows laptop IP address", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        pairingTokenInput = styledInput("Pairing token from Windows backend", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        connectionLabel = TextView(this).apply {
            text = "Disconnected"
            textSize = 13f
            setTextColor(COLOR_SLATE)
        }
        val connectBtn = styledButton("Connect", COLOR_MINT_DARK, COLOR_WHITE) { connectToBackend() }
        val disconnectBtn = styledButton("Disconnect", COLOR_CORAL_SOFT, COLOR_CORAL_DARK) { disconnectFromBackend() }
        val connBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(connectBtn, params(0, WRAP_CONTENT, right = 8.dp).apply { weight = 1f })
            addView(disconnectBtn, params(0, WRAP_CONTENT).apply { weight = 1f })
        }
        val sendUpdateBtn = styledButton("Send battery update now", COLOR_SURFACE_ALT, COLOR_INK, COLOR_BORDER) {
            service?.sendBatteryUpdate(showFeedback = true)
        }
        batteryOptHint = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_MUTED)
            visibility = View.GONE
        }
        batteryOptButton = styledButton("Open battery optimization settings", COLOR_SURFACE_ALT, COLOR_MINT_DARK, COLOR_BORDER) {
            openBatteryOptimizationSettings()
        }.apply { visibility = View.GONE }

        connCard.addView(addressInput, params(MATCH_PARENT, WRAP_CONTENT, bottom = 8.dp))
        connCard.addView(pairingTokenInput, params(MATCH_PARENT, WRAP_CONTENT, bottom = 10.dp))
        connCard.addView(connBtnRow, params(MATCH_PARENT, WRAP_CONTENT, bottom = 8.dp))
        connCard.addView(sendUpdateBtn, params(MATCH_PARENT, WRAP_CONTENT, bottom = 10.dp))
        connCard.addView(connectionLabel, params(MATCH_PARENT, WRAP_CONTENT))
        connCard.addView(batteryOptHint, params(MATCH_PARENT, WRAP_CONTENT, top = 8.dp))
        connCard.addView(batteryOptButton, params(MATCH_PARENT, WRAP_CONTENT, top = 6.dp))
        root.addView(connCard, params(MATCH_PARENT, WRAP_CONTENT, bottom = 14.dp))

        // Thresholds & notification preferences card
        val prefsCard = createSectionCard("Thresholds & notifications")
        val dirtyWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (!applyingSyncedSettings) settingsDirty = true
            }
        }
        lowThresholdInput = styledInput("Low % (20)", InputType.TYPE_CLASS_NUMBER).apply {
            addTextChangedListener(dirtyWatcher)
        }
        fullThresholdInput = styledInput("Full % (100)", InputType.TYPE_CLASS_NUMBER).apply {
            addTextChangedListener(dirtyWatcher)
        }

        val lowCol = labeledField("Low battery %", lowThresholdInput)
        val fullCol = labeledField("Fully charged %", fullThresholdInput)
        val thresholdRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(lowCol, params(0, WRAP_CONTENT, right = 8.dp).apply { weight = 1f })
            addView(fullCol, params(0, WRAP_CONTENT).apply { weight = 1f })
        }

        notificationsToggle = CheckBox(this).apply {
            text = "Notifications"
            textSize = 14f
            setTextColor(COLOR_INK)
            setOnCheckedChangeListener { _, checked ->
                if (applyingSyncedSettings) return@setOnCheckedChangeListener
                settingsDirty = true
                if (checked && !hasNotificationPermission()) {
                    requestNotificationPermission()
                }
            }
        }
        soundToggle = CheckBox(this).apply {
            text = "Sound & voice"
            textSize = 14f
            setTextColor(COLOR_INK)
            setOnCheckedChangeListener { _, _ ->
                if (!applyingSyncedSettings) settingsDirty = true
            }
        }
        val togglesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(notificationsToggle, params(0, WRAP_CONTENT).apply { weight = 1f })
            addView(soundToggle, params(0, WRAP_CONTENT).apply { weight = 1f })
        }

        intensityInput = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("quiet", "balanced", "playful"),
            )
            background = cardDrawable(COLOR_SURFACE_ALT, COLOR_BORDER, 10.dp)
            setPadding(8.dp, 4.dp, 8.dp, 4.dp)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (!spinnerInitialized) {
                        spinnerInitialized = true
                        return
                    }
                    if (programmaticSpinnerPosition == position) {
                        programmaticSpinnerPosition = null
                        return
                    }
                    programmaticSpinnerPosition = null
                    if (!applyingSyncedSettings) settingsDirty = true
                }

                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        val intensityLabel = TextView(this).apply {
            text = "Interaction style"
            textSize = 12f
            setTextColor(COLOR_MUTED)
        }
        val saveBtn = styledButton("Save shared preferences", COLOR_MINT_DARK, COLOR_WHITE) {
            savePluggySettings()
        }
        settingsStatusText = TextView(this).apply {
            textSize = 12f
            setTextColor(COLOR_SLATE)
            visibility = View.GONE
        }

        prefsCard.addView(thresholdRow, params(MATCH_PARENT, WRAP_CONTENT, bottom = 10.dp))
        prefsCard.addView(togglesRow, params(MATCH_PARENT, WRAP_CONTENT, bottom = 10.dp))
        prefsCard.addView(intensityLabel, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
        prefsCard.addView(intensityInput, params(MATCH_PARENT, WRAP_CONTENT, bottom = 12.dp))
        prefsCard.addView(saveBtn, params(MATCH_PARENT, WRAP_CONTENT))
        prefsCard.addView(settingsStatusText, params(MATCH_PARENT, WRAP_CONTENT, top = 8.dp))
        root.addView(prefsCard, params(MATCH_PARENT, WRAP_CONTENT, bottom = 14.dp))

        // Alert history card
        val historyCard = createSectionCard("Recent alerts")
        historyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        renderHistory(null)
        historyCard.addView(historyContainer, params(MATCH_PARENT, WRAP_CONTENT))
        root.addView(historyCard, params(MATCH_PARENT, WRAP_CONTENT))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(root, ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(scroll)
    }

    private fun buildDeviceCard(
        title: String,
        isLaptop: Boolean,
        onRefs: (View, TextView, TextView, TextView, ProgressBar, TextView, TextView) -> Unit,
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14.dp, 14.dp, 14.dp, 14.dp)
            background = cardDrawable(COLOR_WHITE, COLOR_BORDER, 18.dp)
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val connDot = View(this).apply {
            background = circleDrawable(0xFFC4C9D3.toInt())
        }
        val connText = TextView(this).apply {
            text = "Disconnected"
            textSize = 11f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_MUTED)
        }
        top.addView(connDot, params(7.dp, 7.dp, right = 5.dp))
        top.addView(connText, params(0, WRAP_CONTENT).apply { weight = 1f })

        val nameView = TextView(this).apply {
            text = title
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_INK)
        }
        val pctRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        val pctText = TextView(this).apply {
            text = "--"
            textSize = 28f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(COLOR_INK)
        }
        val pctSub = TextView(this).apply {
            text = "no reading"
            textSize = 11f
            setTextColor(COLOR_MUTED)
        }
        pctRow.addView(pctText, params(WRAP_CONTENT, WRAP_CONTENT, right = 5.dp))
        pctRow.addView(pctSub, params(WRAP_CONTENT, WRAP_CONTENT, bottom = 4.dp))

        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            progressTintList = android.content.res.ColorStateList.valueOf(
                if (isLaptop) COLOR_MINT else COLOR_CORAL,
            )
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFFE9EEEC.toInt())
        }
        val chargeText = TextView(this).apply {
            text = "· Status unavailable"
            textSize = 12f
            setTextColor(COLOR_SLATE)
        }
        val freshText = TextView(this).apply {
            text = "Waiting for reading"
            textSize = 11f
            setTextColor(COLOR_MUTED)
        }

        card.addView(top, params(MATCH_PARENT, WRAP_CONTENT, bottom = 8.dp))
        card.addView(nameView, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
        card.addView(pctRow, params(MATCH_PARENT, WRAP_CONTENT, bottom = 6.dp))
        card.addView(bar, params(MATCH_PARENT, 8.dp, bottom = 8.dp))
        card.addView(chargeText, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
        card.addView(freshText, params(MATCH_PARENT, WRAP_CONTENT))

        onRefs(connDot, connText, pctText, pctSub, bar, chargeText, freshText)
        return card
    }

    private fun createSectionCard(header: String): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16.dp, 16.dp, 16.dp, 16.dp)
            background = cardDrawable(COLOR_WHITE, COLOR_BORDER, 18.dp)
            val titleView = TextView(this@MainActivity).apply {
                text = header
                textSize = 15f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_INK)
            }
            addView(titleView, params(MATCH_PARENT, WRAP_CONTENT, bottom = 12.dp))
        }
    }

    private fun labeledField(label: String, input: EditText): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val tv = TextView(this@MainActivity).apply {
                text = label
                textSize = 12f
                setTextColor(COLOR_MUTED)
            }
            addView(tv, params(MATCH_PARENT, WRAP_CONTENT, bottom = 4.dp))
            addView(input, params(MATCH_PARENT, WRAP_CONTENT))
        }
    }

    private fun styledInput(hintText: String, type: Int): EditText {
        return EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            inputType = type
            textSize = 14f
            setTextColor(COLOR_INK)
            setHintTextColor(COLOR_MUTED)
            setPadding(12.dp, 10.dp, 12.dp, 10.dp)
            background = cardDrawable(COLOR_SURFACE_ALT, COLOR_BORDER, 10.dp)
        }
    }

    private fun styledButton(
        label: String,
        bgColor: Int,
        fgColor: Int,
        strokeColor: Int? = null,
        onClick: () -> Unit,
    ): Button {
        return Button(this).apply {
            text = label
            isAllCaps = false
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(fgColor)
            minHeight = 42.dp
            setPadding(12.dp, 8.dp, 12.dp, 8.dp)
            background = cardDrawable(bgColor, strokeColor, 12.dp)
            stateListAnimator = null
            setOnClickListener { onClick() }
        }
    }

    private fun cardDrawable(fill: Int, stroke: Int?, radiusPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fill)
            cornerRadius = radiusPx.toFloat()
            if (stroke != null) setStroke(1.dp, stroke)
        }
    }

    private fun circleDrawable(color: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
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
            connectionLabel.text = "Enter a valid laptop IP address"
            return
        }
        if (token.length < 32) {
            connectionLabel.text = "Enter the pairing token shown by the Windows backend"
            return
        }
        getPreferences(MODE_PRIVATE).edit()
            .putString("backend_host", host)
            .putString("pairing_token", token)
            .putBoolean("auto_connect", true)
            .apply()

        val intent = Intent(this, VoltBuddyService::class.java).apply {
            action = VoltBuddyService.ACTION_CONNECT
            putExtra(VoltBuddyService.EXTRA_HOST, host)
            putExtra(VoltBuddyService.EXTRA_TOKEN, token)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        if (!hasNotificationPermission() && !notificationPermissionRequestedThisSession) {
            notificationPermissionRequestedThisSession = true
            requestNotificationPermission()
        }
    }

    private fun disconnectFromBackend() {
        val activeService = service
        if (activeService != null) {
            activeService.disconnectAndStop()
        } else {
            val intent = Intent(this, VoltBuddyService::class.java).apply {
                action = VoltBuddyService.ACTION_DISCONNECT
            }
            startService(intent)
        }
    }

    private fun renderPluggyState(data: JSONObject) {
        val nowMs = System.currentTimeMillis()
        val androidObj = data.optJSONObject("android")
        val windowsObj = data.optJSONObject("windows")

        renderDeviceCard(
            obj = androidObj,
            isLaptop = false,
            nowMs = nowMs,
            connDot = phoneConnDot,
            connText = phoneConnText,
            pctText = phonePercentText,
            pctSub = phonePercentSub,
            bar = phoneProgress,
            chargeText = phoneChargeText,
            freshText = phoneFreshText,
        )
        renderDeviceCard(
            obj = windowsObj,
            isLaptop = true,
            nowMs = nowMs,
            connDot = laptopConnDot,
            connText = laptopConnText,
            pctText = laptopPercentText,
            pctSub = laptopPercentSub,
            bar = laptopProgress,
            chargeText = laptopChargeText,
            freshText = laptopFreshText,
        )

        val pluggy = data.optJSONObject("pluggy") ?: return
        val settings = pluggy.optJSONObject("settings") ?: return
        lastPluggySettings = settings
        val intensity = settings.optString("intensity", "balanced")
        if (!settingsDirty) {
            applyingSyncedSettings = true
            if (!lowThresholdInput.hasFocus()) {
                lowThresholdInput.setText(settings.optInt("low_threshold", 20).toString())
            }
            if (!fullThresholdInput.hasFocus()) {
                fullThresholdInput.setText(settings.optInt("full_threshold", 100).toString())
            }
            soundToggle.isChecked = settings.optBoolean("sound_enabled", true)
            val intensityPosition = listOf("quiet", "balanced", "playful").indexOf(intensity)
            if (intensityPosition >= 0 &&
                !intensityInput.hasFocus() &&
                intensityInput.selectedItemPosition != intensityPosition
            ) {
                programmaticSpinnerPosition = intensityPosition
                intensityInput.setSelection(intensityPosition)
                intensityInput.post {
                    if (programmaticSpinnerPosition == intensityPosition) {
                        programmaticSpinnerPosition = null
                    }
                }
            }
            applyingSyncedSettings = false
            refreshNotificationPermissionUi(settings)
        }
        if (settings.optBoolean("notifications_enabled", true) &&
            !hasNotificationPermission() &&
            !notificationPermissionRequestedThisSession
        ) {
            notificationPermissionRequestedThisSession = true
            requestNotificationPermission()
        }

        renderHistory(pluggy.optJSONArray("history"))

        val alerts = pluggy.optJSONArray("alerts")
        val alert = (0 until (alerts?.length() ?: 0))
            .mapNotNull { alerts?.optJSONObject(it) }
            .firstOrNull {
                val st = it.optString("status")
                st == "active" || st == "reminding" || st == "snoozed"
            }

        if (alert == null) {
            currentAlertId = null
            val androidLive = isConnected && heartbeatFresh(androidObj, nowMs)
            val windowsLive = isConnected && heartbeatFresh(windowsObj, nowMs)
            val anyCharging = (androidLive && androidObj?.optBoolean("charging") == true) ||
                (windowsLive && windowsObj?.optBoolean("charging") == true)
            currentAlertExpression = when {
                !isConnected || (!androidLive && !windowsLive) -> "disconnected"
                anyCharging -> "charging"
                else -> "idle"
            }
            if (!isSpeaking) {
                pluggyView.expression = currentAlertExpression
            }
            pluggyMessage.text = if (!isConnected) "Waiting to connect." else "I’ll keep an eye on things."
            pluggyHint.text = "Friendly reminders, only when a battery needs a hand."
            actionsRow.visibility = View.GONE
            return
        }

        currentAlertId = alert.optString("id")
        val alertStatus = alert.optString("status")
        val alertExpression = alert.optString("expression", "concerned")
        currentAlertExpression = if (alertStatus == "snoozed") "sleeping" else alertExpression
        if (!isSpeaking) {
            pluggyView.expression = currentAlertExpression
        }
        pluggyMessage.text = alert.optString("message")
        pluggyHint.text = when (alertStatus) {
            "snoozed" -> "Taking a tiny nap. I’ll check again in two minutes."
            "reminding" -> "A little nudge is set for two minutes from now."
            else -> "Here’s a gentle heads-up from Pluggy."
        }
        actionsRow.visibility = View.VISIBLE

        val speechKey = "${alert.optString("id")}:$alertStatus:${alert.optString("updated_at")}"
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

    private fun renderDeviceCard(
        obj: JSONObject?,
        isLaptop: Boolean,
        nowMs: Long,
        connDot: View,
        connText: TextView,
        pctText: TextView,
        pctSub: TextView,
        bar: ProgressBar,
        chargeText: TextView,
        freshText: TextView,
    ) {
        val connected = isConnected && obj?.optBoolean("connected", false) == true
        val fresh = connected && heartbeatFresh(obj, nowMs)
        val hasPercent = obj != null && !obj.isNull("percentage")
        val percent = if (hasPercent) obj!!.optInt("percentage") else 0
        val hasCharging = obj != null && !obj.isNull("charging")
        val charging = hasCharging && obj!!.optBoolean("charging")
        val readingAtMs = parseIsoMillis(obj?.optString("reading_at"))

        connDot.background = circleDrawable(
            when {
                fresh -> COLOR_MINT
                connected -> 0xFFE6AD3F.toInt()
                else -> 0xFFC4C9D3.toInt()
            },
        )
        connText.text = when {
            fresh -> "Connected"
            connected -> "No heartbeat"
            else -> "Disconnected"
        }
        connText.setTextColor(
            when {
                fresh -> COLOR_MINT_DARK
                connected -> 0xFF9C6D14.toInt()
                else -> COLOR_MUTED
            },
        )

        pctText.text = if (hasPercent) "$percent%" else "--"
        pctSub.text = when {
            !hasPercent -> "no reading"
            fresh -> "live"
            else -> "last reading"
        }
        bar.progress = if (hasPercent) percent.coerceIn(0, 100) else 0

        chargeText.text = when {
            !hasCharging -> "· Status unavailable"
            charging -> if (isLaptop) "⚡ Plugged in" else "⚡ Charging"
            else -> "◉ On battery"
        }

        val timeText = readingAtMs?.let { formatTime(it) }
        freshText.text = when {
            fresh && timeText != null -> "Live · $timeText"
            connected && !fresh && timeText != null -> "Stale · $timeText"
            !connected && timeText != null -> "Last seen $timeText"
            isLaptop && connected && !hasPercent -> "No battery sensor"
            else -> "Waiting for reading"
        }
    }

    private fun renderHistory(history: JSONArray?) {
        historyContainer.removeAllViews()
        if (history == null || history.length() == 0) {
            val empty = TextView(this).apply {
                text = "No alerts recorded yet."
                textSize = 13f
                setTextColor(COLOR_MUTED)
            }
            historyContainer.addView(empty)
            return
        }
        val count = minOf(history.length(), 5)
        for (i in 0 until count) {
            val item = history.optJSONObject(i) ?: continue
            val device = if (item.optString("device") == "android") "Phone" else "Laptop"
            val pct = item.optInt("percentage")
            val status = item.optString("status")
            val kind = if (item.optString("kind") == "low") "Low" else "Full"
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(10.dp, 8.dp, 10.dp, 8.dp)
                background = cardDrawable(COLOR_SURFACE_ALT, COLOR_BORDER, 10.dp)
            }
            val left = TextView(this).apply {
                text = "$device · $kind ($pct%)"
                textSize = 13f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(COLOR_INK)
            }
            val right = TextView(this).apply {
                text = status
                textSize = 11f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(
                    when (status) {
                        "active" -> COLOR_CORAL_DARK
                        "resolved" -> COLOR_MINT_DARK
                        else -> COLOR_SLATE
                    },
                )
            }
            row.addView(left, params(0, WRAP_CONTENT).apply { weight = 1f })
            row.addView(right, params(WRAP_CONTENT, WRAP_CONTENT))
            historyContainer.addView(row, params(MATCH_PARENT, WRAP_CONTENT, bottom = if (i < count - 1) 6.dp else 0))
        }
    }

    private fun heartbeatFresh(device: JSONObject?, nowMs: Long): Boolean {
        if (device == null || !device.optBoolean("connected", false)) return false
        val seenAtMs = parseIsoMillis(device.optString("seen_at")) ?: return false
        return nowMs - seenAtMs <= HEARTBEAT_STALE_MS
    }

    private fun parseIsoMillis(value: String?): Long? {
        if (value.isNullOrBlank() || value == "null") return null
        val cleaned = value
            .replace("Z", "+0000")
            .replace(Regex("([+-]\\d{2}):(\\d{2})$"), "$1$2")
            .replace(Regex("\\.\\d+(?=[+-]|$)")) { match ->
                val frac = match.value.substring(1).take(3).padEnd(3, '0')
                ".$frac"
            }
        for (pattern in listOf("yyyy-MM-dd'T'HH:mm:ss.SSSZ", "yyyy-MM-dd'T'HH:mm:ssZ")) {
            val sdf = SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val parsed = runCatching { sdf.parse(cleaned) }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return null
    }

    private fun formatTime(millis: Long): String {
        return SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(millis))
    }

    private fun sendPluggyAction(action: String) {
        val alertId = currentAlertId ?: return
        val activeService = service
        if (activeService == null) {
            connectionLabel.text = "Background service not ready yet"
            return
        }
        activeService.sendPluggyAction(action, alertId)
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
            showSettingsMessage("Enter the pairing token and valid thresholds (low 1–99, full 50–100, full > low).")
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
        val client = service?.getOkHttpClient() ?: okhttp3.OkHttpClient()
        client.newCall(request).enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, error: java.io.IOException) {
                runOnUiThread { showSettingsMessage("Could not save Pluggy settings.") }
            }

            override fun onResponse(call: okhttp3.Call, response: Response) {
                response.use {
                    runOnUiThread {
                        if (it.isSuccessful) {
                            settingsDirty = false
                            showSettingsMessage("Pluggy's shared settings saved.")
                        } else {
                            showSettingsMessage("Settings rejected — check the values.")
                        }
                    }
                }
            }
        })
    }

    private fun showSettingsMessage(message: String) {
        settingsStatusText.text = message
        settingsStatusText.visibility = View.VISIBLE
    }

    private fun refreshBatteryOptimizationNote() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        if (ignoring) {
            batteryOptHint.visibility = View.GONE
            batteryOptButton.visibility = View.GONE
        } else {
            batteryOptHint.text = "Battery optimization is enabled. Some phones may pause background sync when the screen is off."
            batteryOptHint.visibility = View.VISIBLE
            batteryOptButton.visibility = View.VISIBLE
        }
    }

    private fun openBatteryOptimizationSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        runCatching {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun hasNotificationPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        requestPermissions(
            arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
            NOTIFICATION_PERMISSION_REQUEST,
        )
    }

    private fun refreshNotificationPermissionUi(settings: JSONObject?) {
        val backendEnabled = settings?.optBoolean("notifications_enabled", true) ?: notificationsToggle.isChecked
        val osGranted = hasNotificationPermission()
        if (!settingsDirty) {
            applyingSyncedSettings = true
            notificationsToggle.isChecked = backendEnabled && osGranted
            applyingSyncedSettings = false
        }
        if (backendEnabled && !osGranted) {
            showSettingsMessage("Android notification permission is disabled. Enable it to receive alerts.")
        } else if (settingsStatusText.text == "Android notification permission is disabled. Enable it to receive alerts.") {
            settingsStatusText.visibility = View.GONE
        }
    }

    @Deprecated("Use the Activity Result API in a future Android UI refresh.")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == NOTIFICATION_PERMISSION_REQUEST) {
            val granted = grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
            if (granted) {
                if (!settingsDirty) {
                    refreshNotificationPermissionUi(lastPluggySettings)
                } else if (settingsStatusText.text == "Android notification permission is disabled. Enable it to receive alerts.") {
                    settingsStatusText.visibility = View.GONE
                }
            } else {
                if (!settingsDirty) {
                    applyingSyncedSettings = true
                    notificationsToggle.isChecked = false
                    applyingSyncedSettings = false
                }
                showSettingsMessage("Notification permission denied in Android settings.")
            }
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
            connectionLabel.text = "Voice input unavailable — use Pluggy's buttons"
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

    private fun finishSpeaking(expectedToken: Int) {
        if (expectedToken != speechToken) return
        speechFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
        speechFallbackRunnable = null
        isSpeaking = false
        pluggyView.expression = currentAlertExpression
    }

    private fun speak(message: String) {
        if (lastPluggySettings?.optBoolean("sound_enabled", true) != false &&
            lastPluggySettings?.optString("intensity", "balanced") != "quiet"
        ) {
            val token = ++speechToken
            speechFallbackRunnable?.let { uiHandler.removeCallbacks(it) }
            val estimatedMs = (message.length * 90L + 4_000L).coerceIn(8_000L, 60_000L)
            val fallback = Runnable { finishSpeaking(token) }
            speechFallbackRunnable = fallback
            uiHandler.postDelayed(fallback, estimatedMs)
            isSpeaking = true
            pluggyView.expression = "speaking"
            val result = textToSpeech?.speak(message, TextToSpeech.QUEUE_FLUSH, null, "pluggy-alert:$token")
            if (result != TextToSpeech.SUCCESS) {
                finishSpeaking(token)
            }
        }
    }

    companion object {
        private const val SPEECH_REQUEST = 4107
        private const val NOTIFICATION_PERMISSION_REQUEST = 4108
        private const val HEARTBEAT_STALE_MS = 90_000L
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT

        private const val COLOR_BG = 0xFFF4F7F6.toInt()
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_SURFACE_ALT = 0xFFF7FAF9.toInt()
        private const val COLOR_BORDER = 0xFFE2EAE7.toInt()
        private const val COLOR_INK = 0xFF1E2B2E.toInt()
        private const val COLOR_SLATE = 0xFF536468.toInt()
        private const val COLOR_MUTED = 0xFF7B8B8E.toInt()
        private const val COLOR_MINT = 0xFF4DA98F.toInt()
        private const val COLOR_MINT_DARK = 0xFF2E7D68.toInt()
        private const val COLOR_MINT_SOFT = 0xFFEFFBF7.toInt()
        private const val COLOR_MINT_BORDER = 0xFFCBECE1.toInt()
        private const val COLOR_CORAL = 0xFFFF766D.toInt()
        private const val COLOR_CORAL_DARK = 0xFFD9534B.toInt()
        private const val COLOR_CORAL_SOFT = 0xFFFFF1EF.toInt()
    }
}
