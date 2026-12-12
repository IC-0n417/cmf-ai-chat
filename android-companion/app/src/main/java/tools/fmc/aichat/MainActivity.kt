package tools.fmc.aichat

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*

class MainActivity : Activity() {
    private var startAfterPermission = false
    private lateinit var statusView: TextView
    private val statusUpdater = object : Runnable {
        override fun run() {
            if (!::statusView.isInitialized) return
            statusView.text = if (BridgeService.running) BridgeService.state else "Bridge stopped"
            statusView.postDelayed(this, 900)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(40), dp(24), dp(24)); setBackgroundColor(Color.BLACK)
        }
        fun label(text: String, size: Float, color: Int = Color.WHITE) = TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color); setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(label("CMF AI Chat", 30f))
        root.addView(label("Connects your watch to the DeepSeek API", 16f, Color.LTGRAY))
        statusView = label(if (BridgeService.running) BridgeService.state else "Bridge stopped", 15f, Color.rgb(34, 211, 238))
        root.addView(statusView)

        val key = EditText(this).apply {
            hint = if (SecureConfig.apiKey(this@MainActivity) == null) "DeepSeek API key" else "API key saved. Enter a new key to replace it."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY); minHeight = dp(56)
        }
        root.addView(key, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(label("Model", 14f, Color.LTGRAY))
        val models = arrayOf("deepseek-flash", "deepseek-v4-pro")
        val model = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, models)
            setSelection(models.indexOf(SecureConfig.model(this@MainActivity)).coerceAtLeast(0))
            minimumHeight = dp(56)
        }
        root.addView(model, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(label("Watch connection", 14f, Color.LTGRAY))
        val modes = arrayOf("K channel (default)", "Full handshake (experimental)")
        val connectionMode = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, modes)
            setSelection(SecureConfig.connectionMode(this@MainActivity))
            minimumHeight = dp(56)
        }
        root.addView(connectionMode, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(label("Full handshake can interfere with Nothing X.", 13f, Color.rgb(255, 190, 100)))

        fun button(text: String, action: () -> Unit) = Button(this).apply {
            this.text = text; minHeight = dp(52); setOnClickListener { action() }
        }
        root.addView(button("Save and start") {
            val selected = model.selectedItem.toString()
            if (!SecureConfig.validModel(selected)) return@button
            if (key.text.isNotBlank()) SecureConfig.saveApiKey(this, key.text.toString())
            SecureConfig.setModel(this, selected)
            SecureConfig.setConnectionMode(this, connectionMode.selectedItemPosition)
            if (hasNeededPermissions()) {
                startBridge()
                statusView.text = "Connecting to the watch…"
            } else {
                startAfterPermission = true
                requestNeededPermissions()
                statusView.text = "Allow Bluetooth access…"
            }
        }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(button("Stop bridge") {
            stopService(Intent(this, BridgeService::class.java)); statusView.text = "Bridge stopped"
        }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(button("Forget full handshake key") {
            android.app.AlertDialog.Builder(this)
                .setTitle("Forget the full handshake key?")
                .setMessage("This removes the key stored by CMF AI Chat on this phone. The next full handshake will request the pairing secret again.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Forget key") { _, _ ->
                    SecureConfig.clearWatchAuthKey(this)
                    Toast.makeText(this, "Handshake key removed", Toast.LENGTH_SHORT).show()
                }.show()
        }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(button("Clear chat history") {
            getSharedPreferences("cmf_ai_chat", MODE_PRIVATE).edit().remove("history").apply()
            Toast.makeText(this, "Chat history cleared", Toast.LENGTH_SHORT).show()
        }, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(label("The bridge keeps running in the background. Android shows a notification while it is active.", 14f, Color.GRAY))
        setContentView(ScrollView(this).apply { addView(root) })
        requestNeededPermissions()
    }

    private fun requestNeededPermissions() {
        val p = mutableListOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) p.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = p.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 7)
    }

    private fun hasNeededPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startBridge() {
        startForegroundService(Intent(this, BridgeService::class.java).putExtra(BridgeService.EXTRA_RECONNECT, true))
    }

    override fun onResume() {
        super.onResume()
        if (::statusView.isInitialized) {
            statusView.removeCallbacks(statusUpdater)
            statusView.post(statusUpdater)
        }
    }

    override fun onPause() {
        if (::statusView.isInitialized) statusView.removeCallbacks(statusUpdater)
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && startAfterPermission) {
            startAfterPermission = false
            if (hasNeededPermissions()) startBridge()
            else Toast.makeText(this, "Allow Bluetooth and microphone access to start the bridge", Toast.LENGTH_LONG).show()
        }
    }
}
