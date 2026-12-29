package com.example.hearingaid

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import kotlin.math.log10
import kotlin.math.sqrt

class MainActivity : AppCompatActivity() {

    private lateinit var gaugeView: GaugeView
    private lateinit var tvDbValue: TextView
    private lateinit var tvHeadsetStatus: TextView
    private lateinit var tvMicInfo: TextView
    private lateinit var tvGainLabel: TextView
    private lateinit var seekGain: SeekBar

    private lateinit var audioManager: AudioManager
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var recordingThread: Thread? = null

    @Volatile private var isRunning = false
    @Volatile private var isWiredHeadsetConnected = false
    @Volatile private var gainFactor = 2f

    private var candidateMics: List<AudioDeviceInfo> = emptyList()
    private var selectedMicId: Int? = null
    private var micMutedByUser = false
    private lateinit var btnSelectMic: Button
    private lateinit var btnToggleMic: Button

    private val permissionCode = 1001

    private val headsetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_HEADSET_PLUG) {
                val state = intent.getIntExtra("state", -1)
                isWiredHeadsetConnected = (state == 1)
                updateHeadsetUI()
                if (isRunning) {
                    applySelectedMicRouting()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        gaugeView = findViewById(R.id.gaugeView)
        tvDbValue = findViewById(R.id.tvDbValue)
        tvHeadsetStatus = findViewById(R.id.tvHeadsetStatus)
        tvMicInfo = findViewById(R.id.tvMicInfo)
        tvGainLabel = findViewById(R.id.tvGainLabel)
        seekGain = findViewById(R.id.seekGain)

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager

        addMicControlsToLayout()
        refreshCandidateMics()

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                gainFactor = (progress + 2).toFloat()
                tvGainLabel.text = "Gain: ${gainFactor.toInt()}x"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        checkPermissionAndStart()
    }

    private fun addMicControlsToLayout() {
        val root = tvMicInfo.parent as? LinearLayout ?: return
        val index = root.indexOfChild(tvMicInfo)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = 16 }
        }

        btnSelectMic = Button(this).apply {
            text = "Select Mic"
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#263238"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = 8
            }
            setOnClickListener { showMicPickerDialog() }
        }

        btnToggleMic = Button(this).apply {
            text = "Mute Mic"
            setTextColor(Color.BLACK)
            setBackgroundColor(Color.parseColor("#00E676"))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = 8
            }
            setOnClickListener {
                micMutedByUser = !micMutedByUser
                btnToggleMic.text = if (micMutedByUser) "Unmute Mic" else "Mute Mic"
                btnToggleMic.setBackgroundColor(
                    if (micMutedByUser) Color.parseColor("#FF5252") else Color.parseColor("#00E676")
                )
                updateMicCountLabel(if (micMutedByUser) "MUTED" else "ACTIVE")
            }
        }

        row.addView(btnSelectMic)
        row.addView(btnToggleMic)
        root.addView(row, (index + 1).coerceAtMost(root.childCount))
    }

    private fun micTypeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_MIC"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        else -> "MIC_$type"
    }

    private fun refreshCandidateMics() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            candidateMics = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type != AudioDeviceInfo.TYPE_WIRED_HEADSET }
            if (selectedMicId == null || candidateMics.none { it.id == selectedMicId }) {
                selectedMicId = candidateMics.firstOrNull()?.id
            }
            val current = candidateMics.firstOrNull { it.id == selectedMicId }
            val label = current?.let { "${micTypeName(it.type)} #${it.id}" } ?: "NONE"
            tvMicInfo.text = "Body mics: ${candidateMics.size} | Active: $label"
        }
    }

    private fun showMicPickerDialog() {
        refreshCandidateMics()
        if (candidateMics.isEmpty()) return

        val items = candidateMics.map { mic ->
            val mark = if (mic.id == selectedMicId) " [ACTIVE]" else ""
            val addr = if (mic.address.isEmpty()) "-" else mic.address
            "${micTypeName(mic.type)} (ID: ${mic.id}, addr: $addr)$mark"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Select Body Mic (No Headset)")
            .setItems(items) { _, which ->
                val chosen = candidateMics[which]
                selectedMicId = chosen.id
                micMutedByUser = false
                btnToggleMic.text = "Mute Mic"
                btnToggleMic.setBackgroundColor(Color.parseColor("#00E676"))
                applySelectedMicRouting()
            }
            .show()
    }

    private fun updateMicCountLabel(extraStatus: String? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val current = candidateMics.firstOrNull { it.id == selectedMicId }
            val name = current?.let { "${micTypeName(it.type)} #${it.id}" } ?: "UNKNOWN"
            val base = "Mics: ${candidateMics.size} | $name"
            tvMicInfo.text = if (extraStatus != null) "$base | $extraStatus" else base
        }
    }

    private fun applySelectedMicRouting(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        refreshCandidateMics()
        val record = audioRecord ?: return false

        val targetMic = candidateMics.firstOrNull { it.id == selectedMicId }
            ?: candidateMics.firstOrNull()

        return if (targetMic != null) {
            selectedMicId = targetMic.id
            val ok = record.setPreferredDevice(targetMic)
            runOnUiThread {
                updateMicCountLabel(if (ok) "LOCKED" else "REJECTED")
            }
            ok
        } else {
            runOnUiThread { updateMicCountLabel("NOT_FOUND") }
            false
        }
    }

    private fun checkPermissionAndStart() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.RECORD_AUDIO),
                permissionCode
            )
        } else {
            startAudioEngine()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == permissionCode && grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startAudioEngine()
        }
    }

    private fun checkInitialHeadsetState() {
        isWiredHeadsetConnected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            devices.any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isWiredHeadsetOn
        }
        updateHeadsetUI()
    }

    private fun updateHeadsetUI() {
        runOnUiThread {
            if (isWiredHeadsetConnected) {
                tvHeadsetStatus.text = "3.5mm connected - Output: Headset, Input: Body"
                tvHeadsetStatus.setTextColor(Color.parseColor("#00E676"))
            } else {
                tvHeadsetStatus.text = "3.5mm disconnected - Output muted"
                tvHeadsetStatus.setTextColor(Color.parseColor("#FF5252"))
            }
        }
    }

    private fun startAudioEngine() {
        if (isRunning) return
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) return

        val sampleRate = 44100
        val channelIn = AudioFormat.CHANNEL_IN_MONO
        val channelOut = AudioFormat.CHANNEL_OUT_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT

        val minRecBuf = AudioRecord.getMinBufferSize(sampleRate, channelIn, encoding)
        val minTrackBuf = AudioTrack.getMinBufferSize(sampleRate, channelOut, encoding)
        val bufferSize = maxOf(minRecBuf, minTrackBuf, 1024)

        audioRecord = AudioRecord(
            MediaRecorder.AudioSource.MIC,
            sampleRate, channelIn, encoding, bufferSize
        )
        applySelectedMicRouting()

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(encoding)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelOut)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioRecord?.startRecording()
        audioTrack?.play()
        isRunning = true

        recordingThread = Thread {
            val buffer = ShortArray(bufferSize / 2)
            val outputBuffer = ShortArray(bufferSize / 2)

            while (isRunning) {
                val read = audioRecord?.read(buffer, 0, buffer.size) ?: 0
                if (read > 0) {
                    var sum = 0.0
                    val currentGain = gainFactor
                    val playOut = isWiredHeadsetConnected && !micMutedByUser

                    for (i in 0 until read) {
                        val sample = if (micMutedByUser) 0.0 else buffer[i].toDouble()
                        sum += sample * sample

                        if (playOut) {
                            var amplified = (sample * currentGain).toInt()
                            if (amplified > Short.MAX_VALUE) amplified = Short.MAX_VALUE.toInt()
                            if (amplified < Short.MIN_VALUE) amplified = Short.MIN_VALUE.toInt()
                            outputBuffer[i] = amplified.toShort()
                        } else {
                            outputBuffer[i] = 0
                        }
                    }

                    if (playOut) {
                        audioTrack?.write(outputBuffer, 0, read)
                    }

                    val rms = sqrt(sum / read)
                    val db = if (rms > 1.0) {
                        (20.0 * log10(rms)).toFloat().coerceIn(0f, 100f)
                    } else 0f

                    runOnUiThread {
                        gaugeView.setDecibels(db)
                        tvDbValue.text = "${db.toInt()} dB"
                        tvDbValue.setTextColor(
                            when {
                                db < 35 -> Color.parseColor("#00E676")
                                db < 65 -> Color.parseColor("#FFEA00")
                                db < 80 -> Color.parseColor("#FF9100")
                                else -> Color.parseColor("#FF1744")
                            }
                        )
                    }
                }
            }
        }
        recordingThread?.start()
    }

    private fun stopAudioEngine() {
        isRunning = false
        try {
            recordingThread?.join(500)
        } catch (_: InterruptedException) {}
        audioRecord?.stop()
        audioRecord?.release()
        audioRecord = null
        audioTrack?.stop()
        audioTrack?.release()
        audioTrack = null
    }

    override fun onResume() {
        super.onResume()
        registerReceiver(headsetReceiver, IntentFilter(AudioManager.ACTION_HEADSET_PLUG))
        checkInitialHeadsetState()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            == PackageManager.PERMISSION_GRANTED
        ) {
            startAudioEngine()
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(headsetReceiver)
        } catch (_: Exception) {}
        stopAudioEngine()
    }
}
