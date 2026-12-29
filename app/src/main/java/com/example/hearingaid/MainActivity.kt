package com.example.hearingaid

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.*
import android.os.Build
import android.os.Bundle
import android.widget.SeekBar
import android.widget.TextView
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

    private val PERMISSION_CODE = 1001

    private val headsetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_HEADSET_PLUG) {
                val state = intent.getIntExtra("state", -1)
                isWiredHeadsetConnected = (state == 1)
                updateHeadsetUI()
                if (isRunning) {
                    applyBuiltinMicRouting()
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

        updateMicCountLabel()

        seekGain.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                gainFactor = (progress + 2).toFloat()
                tvGainLabel.text = "ضریب تقویت صدا: ${gainFactor.toInt()}x"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        checkPermissionAndStart()
    }

    private fun updateMicCountLabel(extraStatus: String? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val mics = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            val base = "میکروفون داخلی: ${mics.size} عدد"
            tvMicInfo.text = if (extraStatus != null) "$base | $extraStatus" else base
        }
    }

    private fun applyBuiltinMicRouting(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false
        val record = audioRecord ?: return false

        val builtinMic = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }

        return if (builtinMic != null) {
            val ok = record.setPreferredDevice(builtinMic)
            runOnUiThread {
                updateMicCountLabel(
                    if (ok) "قفل روی بدنه فعال" else "گوشی قفل بدنه را رد کرد"
                )
            }
            ok
        } else {
            runOnUiThread {
                updateMicCountLabel("میکروفون داخلی یافت نشد")
            }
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
                PERMISSION_CODE
            )
        } else {
            startAudioEngine()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_CODE && grantResults.isNotEmpty() &&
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
                tvHeadsetStatus.text = "جک ۳.۵ متصل است — خروجی هدست، ورودی بدنه"
                tvHeadsetStatus.setTextColor(Color.parseColor("#00E676"))
            } else {
                tvHeadsetStatus.text = "جک ۳.۵ قطع است — خروجی صدا مسدود شد (جلوگیری از سوت)"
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
        applyBuiltinMicRouting()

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
                    val playOut = isWiredHeadsetConnected

                    for (i in 0 until read) {
                        val sample = buffer[i].toDouble()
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
        try { unregisterReceiver(headsetReceiver) } catch (_: Exception) {}
        stopAudioEngine()
    }
}
