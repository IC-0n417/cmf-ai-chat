package tools.fmc.aichat

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/** Routes Android speech recognition through the watch's HFP/SCO microphone. */
class WatchVoiceInput(
    private val context: Context,
    private val onState: (Int) -> Unit,
    private val onResult: (String) -> Unit,
    private val onError: (String) -> Unit,
) {
    companion object {
        const val STARTING = 1
        const val LISTENING = 2
        const val RECOGNIZING = 3
        private const val SAMPLE_RATE = 16_000
    }

    private val handler = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val adapter = context.getSystemService(android.bluetooth.BluetoothManager::class.java).adapter
    private var recognizer: SpeechRecognizer? = null
    private var headset: BluetoothHeadset? = null
    private var headsetDevice: BluetoothDevice? = null
    private var profileRequested = false
    private var active = false
    private var lastPartial = ""
    private var recorder: AudioRecord? = null
    private var sourceRead: ParcelFileDescriptor? = null
    private var sourceWrite: ParcelFileDescriptor? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    @Volatile private var routeVerified = false

    fun start() {
        if (active) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("Allow microphone access in Android settings")
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            onError("No speech recognition service is available on this phone")
            return
        }
        active = true
        lastPartial = ""
        onState(STARTING)
        if (!routeToWatch()) requestHeadsetProfile()
        else handler.postDelayed(::startRecognizer, 500)
        handler.postDelayed({ if (active && recognizer == null) fail("Watch audio connection timed out") }, 8_000)
    }

    fun stop() {
        if (!active) return
        onState(RECOGNIZING)
        recognizer?.stopListening()
    }

    fun cancel() {
        if (!active && recognizer == null && headset == null) return
        recognizer?.cancel()
        cleanup()
    }

    private fun routeToWatch(): Boolean {
        val candidates = audio.availableCommunicationDevices.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        val watch = candidates.firstOrNull { it.productName.toString().contains("CMF", true) }
            ?: candidates.firstOrNull()
            ?: return false
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        return audio.setCommunicationDevice(watch)
    }

    private fun requestHeadsetProfile() {
        if (profileRequested) return
        profileRequested = true
        val ok = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                if (!active || profile != BluetoothProfile.HEADSET) return
                val hp = proxy as BluetoothHeadset
                headset = hp
                if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    fail("Bluetooth permission is required")
                    return
                }
                val watch = hp.connectedDevices.firstOrNull { it.name?.contains("CMF Watch", true) == true }
                if (watch == null) {
                    fail("Enable Phone calls for the watch in Bluetooth settings")
                    return
                }
                headsetDevice = watch
                runCatching { hp.startVoiceRecognition(watch) }
                handler.postDelayed({
                    if (!active) return@postDelayed
                    if (routeToWatch()) startRecognizer()
                    else fail("Could not open the watch's Bluetooth microphone")
                }, 1_200)
            }

            override fun onServiceDisconnected(profile: Int) {
                if (active) fail("Bluetooth headset profile disconnected")
            }
        }, BluetoothProfile.HEADSET)
        if (!ok) fail("Bluetooth headset profile unavailable")
    }

    private fun startRecognizer() {
        if (!active || recognizer != null) return
        routeVerified = true
        launchRecognizer(null)
    }

    private fun startPcmRecognizerForDiagnostics() {
        if (!active || recognizer != null || recorder != null) return
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Microphone permission is required")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            fail("Direct watch microphone capture requires Android 13 or later")
            return
        }
        val watchInput = findWatchInput()
        if (watchInput == null) {
            fail("The watch's Bluetooth audio input is unavailable")
            return
        }
        val minBuffer = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer <= 0) {
            fail("Could not initialize audio input")
            return
        }
        val record = runCatching {
            AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(minBuffer * 2, 8_192))
                .build()
        }.getOrElse {
            fail("Could not open the Bluetooth microphone")
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED || !record.setPreferredDevice(watchInput)) {
            record.release()
            fail("Android could not select the watch microphone")
            return
        }
        val pipe = runCatching { ParcelFileDescriptor.createPipe() }.getOrElse {
            record.release()
            fail("Could not create the speech stream")
            return
        }
        recorder = record
        sourceRead = pipe[0]
        sourceWrite = pipe[1]
        routeVerified = false
        capturing = true
        runCatching { record.startRecording() }.onFailure {
            fail("Could not start recording from the watch microphone")
            return
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            fail("The watch microphone did not start recording")
            return
        }
        captureThread = Thread({ captureFromWatch(record, watchInput) }, "cmf-watch-mic").also { it.start() }
    }

    private fun launchRecognizer(externalInput: ParcelFileDescriptor? = sourceRead) {
        if (!active || !routeVerified || recognizer != null) return
        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }
            .getOrElse { return fail("Could not open speech recognition") }
        recognizer = sr
        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { onState(LISTENING) }
            override fun onBeginningOfSpeech() { onState(LISTENING) }
            override fun onRmsChanged(rmsdB: Float) = Unit
            override fun onBufferReceived(buffer: ByteArray?) = Unit
            override fun onEndOfSpeech() { onState(RECOGNIZING) }
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle?) {
                lastPartial = firstResult(partialResults).orEmpty()
            }
            override fun onResults(results: Bundle?) {
                val text = firstResult(results).orEmpty().ifBlank { lastPartial }
                if (text.isBlank()) fail("Speech was not recognized")
                else {
                    cleanup()
                    onResult(text)
                }
            }
            override fun onError(error: Int) {
                if ((error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) && lastPartial.isNotBlank()) {
                    val text = lastPartial
                    cleanup()
                    onResult(text)
                } else fail(errorText(error))
            }
        })
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1_500L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && externalInput != null) {
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, externalInput)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            }
        }
        runCatching { sr.startListening(intent) }
            .onFailure { fail("Could not start speech recognition") }
        handler.postDelayed({ if (active) stop() }, 30_000)
    }

    private fun captureFromWatch(record: AudioRecord, requested: AudioDeviceInfo) {
        val deadline = System.currentTimeMillis() + 1_800
        var routed: AudioDeviceInfo? = null
        while (capturing && System.currentTimeMillis() < deadline) {
            routed = record.routedDevice
            if (routed?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) break
            try {
                Thread.sleep(100)
            } catch (_: InterruptedException) {
                return
            }
        }
        if (!capturing) return
        if (routed?.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO || !sameDevice(requested, routed)) {
            handler.post { if (active) fail("Android selected the phone microphone. Recording canceled.") }
            return
        }
        routeVerified = true
        handler.post {
            if (active) {
                onState(LISTENING)
                launchRecognizer()
            }
        }
        val output = sourceWrite?.let { ParcelFileDescriptor.AutoCloseOutputStream(it) } ?: return
        val buffer = ByteArray(2_048)
        try {
            while (capturing) {
                val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                if (count > 0) output.write(buffer, 0, count)
                else if (count < 0 && capturing) throw IllegalStateException("AudioRecord.read=$count")
            }
        } catch (_: Exception) {
            if (capturing) handler.post { if (active) fail("Bluetooth microphone stream error") }
        } finally {
            runCatching { output.close() }
        }
    }

    private fun findWatchInput(): AudioDeviceInfo? {
        val candidates = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        return candidates.firstOrNull { it.productName.toString().contains("CMF", true) }
            ?: candidates.firstOrNull()
    }

    private fun sameDevice(expected: AudioDeviceInfo, actual: AudioDeviceInfo): Boolean {
        if (actual.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return false
        if (expected.id == actual.id) return true
        val expectedAddress = expected.address
        val actualAddress = actual.address
        return expectedAddress.isNotBlank() && expectedAddress == actualAddress
    }

    private fun firstResult(bundle: Bundle?): String? =
        bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private fun errorText(code: Int) = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "Watch audio error"
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognition canceled"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission is required"
        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Could not reach the speech recognition service"
        SpeechRecognizer.ERROR_NO_MATCH -> "Speech was not recognized"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognition is busy"
        SpeechRecognizer.ERROR_SERVER, SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "Speech recognition service unavailable"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech detected"
        else -> "Speech recognition error ($code)"
    }

    private fun fail(message: String) {
        cleanup()
        onError(message)
    }

    private fun cleanup() {
        active = false
        handler.removeCallbacksAndMessages(null)
        stopCapture()
        recognizer?.destroy()
        recognizer = null
        runCatching { recorder?.release() }
        recorder = null
        runCatching { sourceRead?.close() }
        sourceRead = null
        runCatching { sourceWrite?.close() }
        sourceWrite = null
        captureThread = null
        routeVerified = false
        headsetDevice = null
        headset?.let { runCatching { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) } }
        headset = null
        profileRequested = false
        audio.clearCommunicationDevice()
        audio.mode = AudioManager.MODE_NORMAL
    }

    private fun stopCapture() {
        capturing = false
        runCatching { recorder?.stop() }
        runCatching { sourceWrite?.close() }
        sourceWrite = null
    }
}
