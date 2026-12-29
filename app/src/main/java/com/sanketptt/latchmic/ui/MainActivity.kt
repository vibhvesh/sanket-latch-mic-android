package com.sanketptt.latchmic.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.sanketptt.latchmic.R
import com.sanketptt.latchmic.databinding.ActivityMainBinding
import com.sanketptt.latchmic.protocol.LatchState
import com.sanketptt.latchmic.protocol.TransmitMode
import com.sanketptt.latchmic.service.LatchForegroundService
import com.sanketptt.latchmic.service.ServiceUiState
import com.sanketptt.latchmic.storage.AuthStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var store: AuthStore
    private val transcriptAdapter = TranscriptAdapter()

    private var service: LatchForegroundService? = null
    private var bound = false
    private var pendingModeAfterPerm: TransmitMode? = null
    private var lastRoomIds: List<String> = emptyList()
    private var suppressSpinnerEvent = false

    private val timeoutOptions = listOf(
        5 to "5 min",
        10 to "10 min",
        30 to "30 min",
        60 to "60 min",
        0 to "No limit"
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val micGranted = grants[Manifest.permission.RECORD_AUDIO] == true || hasMicPermission()
        val pending = pendingModeAfterPerm
        pendingModeAfterPerm = null
        if (micGranted && pending != null) {
            if (pending == TransmitMode.LATCH) service?.toggleLatch()
            else service?.startTransmit(TransmitMode.PTT)
        } else if (!micGranted) {
            binding.tvStatus.text = "Microphone permission is required."
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as LatchForegroundService.LocalBinder).getService()
            service = s
            bound = true
            observeService(s)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        store = AuthStore(this)

        setupLoginUi()
        setupChannelUi()

        val svcIntent = Intent(this, LatchForegroundService::class.java)
        startService(svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)

        // 1-second UI timer for elapsed latch clock
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (isActive) {
                    service?.uiState?.value?.let(::updateElapsedLabel)
                    delay(1000L)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateBatteryBanner()
    }

    override fun onDestroy() {
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    private fun setupLoginUi() {
        binding.btnLogin.setOnClickListener {
            val email = binding.etEmail.text?.toString()?.trim().orEmpty()
            val password = binding.etPassword.text?.toString().orEmpty()
            if (email.isEmpty() || password.isEmpty()) {
                binding.tvLoginError.visibility = View.VISIBLE
                binding.tvLoginError.text = "Enter your relay email and password."
                return@setOnClickListener
            }
            binding.btnLogin.isEnabled = false
            binding.tvLoginError.visibility = View.GONE
            lifecycleScope.launch {
                val res = service?.login(email, password)
                binding.btnLogin.isEnabled = true
                if (res == null) {
                    binding.tvLoginError.visibility = View.VISIBLE
                    binding.tvLoginError.text = "Service not ready, try again."
                } else if (res.isFailure) {
                    binding.tvLoginError.visibility = View.VISIBLE
                    binding.tvLoginError.text = res.exceptionOrNull()?.message ?: "Login failed."
                } else {
                    binding.etPassword.setText("")
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupChannelUi() {
        binding.rvTranscripts.layoutManager = LinearLayoutManager(this)
        binding.rvTranscripts.adapter = transcriptAdapter

        binding.btnLogout.setOnClickListener {
            service?.logout()
        }

        binding.btnBatteryFix.setOnClickListener {
            requestBatteryOptimizationExemption()
        }

        // Big Hold-to-Talk PTT button
        binding.btnPtt.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    if (!hasMicPermission()) {
                        pendingModeAfterPerm = TransmitMode.PTT
                        requestNeededPermissions()
                    } else {
                        service?.startTransmit(TransmitMode.PTT)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val snap = service?.uiState?.value?.latch
                    if (snap?.mode == TransmitMode.PTT) {
                        service?.stopTransmit()
                    }
                    true
                }
                else -> false
            }
        }

        // Small Latch Mic toggle button beside PTT
        binding.btnLatch.setOnClickListener {
            if (!hasMicPermission()) {
                pendingModeAfterPerm = TransmitMode.LATCH
                requestNeededPermissions()
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPermission()) {
                pendingModeAfterPerm = TransmitMode.LATCH
                requestNeededPermissions()
                return@setOnClickListener
            }
            service?.toggleLatch()
        }

        // Channel spinner
        binding.spChannel.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (suppressSpinnerEvent) return
                val rooms = service?.uiState?.value?.rooms.orEmpty()
                val chosen = rooms.getOrNull(pos) ?: return
                if (chosen.roomId != service?.uiState?.value?.currentRoom?.roomId) {
                    service?.selectChannel(chosen.roomName)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        // Auto-release timeout spinner
        val timeoutAdapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            timeoutOptions.map { it.second }
        )
        binding.spTimeout.adapter = timeoutAdapter
        val savedIdx = timeoutOptions.indexOfFirst { it.first == store.maxLatchMinutes }.takeIf { it >= 0 } ?: 1
        binding.spTimeout.setSelection(savedIdx)
        binding.spTimeout.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                val mins = timeoutOptions.getOrNull(pos)?.first ?: 10
                service?.updateSettings(mins, binding.swPlainMic.isChecked, binding.swVoiceGate.isChecked)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.swPlainMic.isChecked = store.plainMicInLatch
        binding.swVoiceGate.isChecked = store.voiceGateEnabled
        binding.swPlainMic.setOnCheckedChangeListener { _, checked ->
            val mins = timeoutOptions.getOrNull(binding.spTimeout.selectedItemPosition)?.first ?: 10
            service?.updateSettings(mins, checked, binding.swVoiceGate.isChecked)
        }
        binding.swVoiceGate.setOnCheckedChangeListener { _, checked ->
            val mins = timeoutOptions.getOrNull(binding.spTimeout.selectedItemPosition)?.first ?: 10
            service?.updateSettings(mins, binding.swPlainMic.isChecked, checked)
        }

        binding.tvLogToggle.setOnClickListener {
            val showing = binding.tvDebugLog.visibility == View.VISIBLE
            binding.tvDebugLog.visibility = if (showing) View.GONE else View.VISIBLE
            binding.tvLogToggle.text = if (showing) "Show debug log ▾" else "Hide debug log ▴"
        }
    }

    private fun observeService(s: LatchForegroundService) {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                s.uiState.collect(::renderState)
            }
        }
    }

    private fun renderState(st: ServiceUiState) {
        binding.loginContainer.visibility = if (st.loggedIn) View.GONE else View.VISIBLE
        binding.channelContainer.visibility = if (st.loggedIn) View.VISIBLE else View.GONE
        if (!st.loggedIn) return

        binding.tvUser.text = st.user?.username ?: ""
        binding.tvConnPill.text = st.connectionLabel
        binding.tvConnPill.setBackgroundResource(
            when {
                st.joined -> R.drawable.bg_pill_ok
                st.connected -> R.drawable.bg_pill_warn
                else -> R.drawable.bg_pill_bad
            }
        )

        // Update channel dropdown only when room list changes
        val roomIds = st.rooms.map { it.roomId }
        if (roomIds != lastRoomIds && st.rooms.isNotEmpty()) {
            lastRoomIds = roomIds
            suppressSpinnerEvent = true
            val adapter = ArrayAdapter(
                this,
                android.R.layout.simple_spinner_dropdown_item,
                st.rooms.map { it.roomName }
            )
            binding.spChannel.adapter = adapter
            val idx = st.rooms.indexOfFirst { it.roomId == st.currentRoom?.roomId }.takeIf { it >= 0 } ?: 0
            binding.spChannel.setSelection(idx)
            binding.spChannel.post { suppressSpinnerEvent = false }
        }

        val snap = st.latch
        val canTx = st.joined
        binding.btnPtt.isEnabled = canTx && !(snap.latched && snap.mode == TransmitMode.LATCH)
        binding.btnLatch.isEnabled = canTx && !(snap.latched && snap.mode == TransmitMode.PTT)

        val isLatched = snap.latched && snap.mode == TransmitMode.LATCH
        val isPtt = snap.latched && snap.mode == TransmitMode.PTT

        binding.btnPtt.text = if (isPtt) "TRANSMITTING…" else "HOLD TO TALK"
        binding.btnPtt.setBackgroundResource(
            if (isPtt) R.drawable.bg_btn_tx_active else R.drawable.bg_btn_ptt
        )

        binding.btnLatch.text = if (isLatched) "STOP LATCH" else "LATCH MIC"
        binding.btnLatch.setBackgroundResource(
            if (isLatched) R.drawable.bg_btn_latch_on else R.drawable.bg_btn_latch_off
        )

        binding.tvStatus.text = snap.message
        binding.tvCounters.text = "Segments: ${snap.segments} · Clips saved: ${snap.clipsSaved}" +
            if (snap.clipsFailed > 0) " · Failed: ${snap.clipsFailed}" else ""

        binding.tvSpeaker.text = if (st.speaker != null) {
            "Speaker: ${st.speaker.username}"
        } else {
            "Channel free"
        }

        binding.pbMeter.progress = (st.vuLevel * 100).toInt().coerceIn(0, 100)
        updateElapsedLabel(st)

        transcriptAdapter.submitList(st.clips)
        binding.tvTxEmpty.visibility = if (st.clips.isEmpty()) View.VISIBLE else View.GONE
        binding.tvTxEmpty.text = st.transcriptError ?: "No transmissions yet."

        if (binding.tvDebugLog.visibility == View.VISIBLE) {
            binding.tvDebugLog.text = st.logs.takeLast(80).joinToString("\n")
        }
    }

    private fun updateElapsedLabel(st: ServiceUiState) {
        val snap = st.latch
        if (snap.latched && snap.latchedAtMs > 0L) {
            val secs = maxOf(0L, (System.currentTimeMillis() - snap.latchedAtMs) / 1000L)
            val stateTag = if (snap.state == LatchState.LISTENING) "ON AIR" else snap.state.name
            binding.tvElapsed.text = String.format(Locale.US, "%s · %02d:%02d", stateTag, secs / 60, secs % 60)
            binding.tvElapsed.visibility = View.VISIBLE
        } else {
            binding.tvElapsed.visibility = View.INVISIBLE
        }
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun requestNeededPermissions() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionLauncher.launch(perms.toTypedArray())
    }

    private fun updateBatteryBanner() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        binding.batteryBanner.visibility = if (ignoring) View.GONE else View.VISIBLE
    }

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }
}
