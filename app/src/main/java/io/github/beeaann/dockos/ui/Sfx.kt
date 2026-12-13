package io.github.beeaann.dockos.ui

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.os.SystemClock
import android.util.Log
import io.github.beeaann.dockos.settings.ConsoleSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Console interface sounds. Everything is synthesised at first start (short sine/triangle
 * blips with soft envelopes), written to the cache as WAVs and played through a [SoundPool],
 * so there are no audio assets to ship and playback latency stays low.
 *
 * Sounds play on the game/media stream, so the TV's volume controls them.
 *
 * While DockOS is on screen a silent sound loops underneath ([setForeground]). Without it the
 * audio output (HDMI audio especially) goes to standby after a few quiet seconds, and the first
 * sound after that is swallowed while the output wakes up.
 */
object Sfx {
    enum class Sound {
        /** Focus moved to another tile, button or row. */
        MOVE,
        /** Pressed A on something. */
        SELECT,
        /** Went back (B). */
        BACK,
        /** Started or resumed a game. */
        LAUNCH,
        /** Closed a game. */
        CLOSE,
        /** A menu or dialog opened. */
        POPUP,
        /** Switched filter / tab with L1/R1. */
        TAB,
        /** One step of a calibration adjustment. */
        TICK,
        /** Something didn't work. */
        ERROR,
    }

    private const val TAG = "DockOS/Sfx"
    private const val RATE = 44100
    /** Bump when the synthesis changes, so cached WAVs are regenerated. */
    private const val VERSION = 2
    /**
     * Samples are rendered this much louder than the original design so the levels could be
     * raised 50% (SoundPool can't play above full scale); [play] divides it back out.
     */
    private const val BOOST = 1.5f
    /** Focus changes count as user navigation only this soon after a d-pad press or tap. */
    private const val NAV_WINDOW_MS = 400L

    private var pool: SoundPool? = null
    private val ids = IntArray(Sound.entries.size)
    /** Sample ids SoundPool finished loading (the callback can arrive before load() has returned the id). */
    private val loadedIds: MutableSet<Int> = java.util.Collections.synchronizedSet(mutableSetOf())
    private val lastPlayed = LongArray(Sound.entries.size)
    private var lastNavigation = 0L
    private var silenceId = 0
    private var silenceStream = 0
    /** DockOS is on screen: keep the audio output awake. */
    @Volatile private var foreground = false

    fun init(context: Context) {
        if (pool != null) return
        val p = SoundPool.Builder()
            .setMaxStreams(8)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .build()
        p.setOnLoadCompleteListener { _, sampleId, status ->
            if (status != 0) return@setOnLoadCompleteListener
            loadedIds += sampleId
            if (foreground) startSilence()
        }
        pool = p
        val dir = File(context.cacheDir, "sfx")
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching {
                dir.mkdirs()
                for (s in Sound.entries) {
                    val f = File(dir, "${s.name.lowercase()}_v$VERSION.wav")
                    if (!f.exists()) f.writeBytes(wav(synth(s)))
                    ids[s.ordinal] = p.load(f.path, 1)
                }
                val silence = File(dir, "silence_v$VERSION.wav")
                if (!silence.exists()) silence.writeBytes(wav(FloatArray(RATE / 2)))
                silenceId = p.load(silence.path, 1)
                if (foreground) android.os.Handler(android.os.Looper.getMainLooper()).post { startSilence() }
                dir.listFiles()?.filterNot { it.name.endsWith("_v$VERSION.wav") }?.forEach { it.delete() }
            }.onFailure { Log.w(TAG, "sound setup failed", it) }
        }
    }

    /** DockOS came on screen (true) or left it (false): keeps the audio output awake while visible. */
    fun setForeground(visible: Boolean) {
        foreground = visible
        if (visible) startSilence() else stopSilence()
    }

    private fun startSilence() {
        val p = pool ?: return
        if (silenceId == 0 || silenceId !in loadedIds || silenceStream != 0 || ConsoleSettings.uiSounds.value.volume <= 0f) return
        // Looping digital silence at full volume: the output stays active, nothing is heard.
        silenceStream = p.play(silenceId, 1f, 1f, 0, -1, 1f)
    }

    private fun stopSilence() {
        if (silenceStream != 0) pool?.stop(silenceStream)
        silenceStream = 0
    }

    /** Call on any d-pad/stick press or tap: the focus change it causes then plays [Sound.MOVE]. */
    fun noteNavigation() {
        lastNavigation = SystemClock.uptimeMillis()
    }

    /** [Sound.MOVE], but only for focus changes the user caused (not screens focusing their first item). */
    fun focusMoved() {
        if (SystemClock.uptimeMillis() - lastNavigation <= NAV_WINDOW_MS) play(Sound.MOVE)
    }

    fun play(sound: Sound) {
        val volume = ConsoleSettings.uiSounds.value.volume
        if (volume <= 0f) return
        val p = pool ?: return
        // Sounds were off and just got turned on (Settings → UI sounds): wake the output keeper too.
        if (foreground && silenceStream == 0) startSilence()
        val i = sound.ordinal
        if (ids[i] == 0 || ids[i] !in loadedIds) return
        // Holding the d-pad repeats fast; keep the ticks from turning into a buzz.
        val now = SystemClock.uptimeMillis()
        val gap = if (sound == Sound.MOVE || sound == Sound.TICK) 45 else 20
        if (now - lastPlayed[i] < gap) return
        lastPlayed[i] = now
        val gain = (volume / BOOST * when (sound) {
            Sound.MOVE, Sound.TICK -> 0.55f
            Sound.LAUNCH -> 0.9f
            else -> 0.75f
        }).coerceIn(0f, 1f)
        p.play(ids[i], gain, gain, 1, 0, 1f)
    }

    // ------------------------------------------------------------------ synthesis

    private class Note(val start: Double, val dur: Double, val f0: Double, val f1: Double = f0, val amp: Double = 1.0, val tri: Boolean = false)

    private fun synth(s: Sound): FloatArray = when (s) {
        Sound.MOVE -> render(0.05, Note(0.0, 0.045, 1900.0, 1700.0, 0.5))
        Sound.SELECT -> render(0.12, Note(0.0, 0.05, 880.0, 900.0, 0.6, tri = true), Note(0.045, 0.07, 1320.0, 1340.0, 0.6, tri = true))
        Sound.BACK -> render(0.14, Note(0.0, 0.05, 990.0, 960.0, 0.6, tri = true), Note(0.045, 0.09, 587.0, 523.0, 0.6, tri = true))
        Sound.LAUNCH -> render(
            0.6,
            Note(0.0, 0.12, 523.25, amp = 0.55, tri = true),
            Note(0.07, 0.12, 659.25, amp = 0.55, tri = true),
            Note(0.14, 0.12, 783.99, amp = 0.55, tri = true),
            Note(0.21, 0.38, 1046.5, amp = 0.6, tri = true),
            Note(0.21, 0.38, 2093.0, amp = 0.12),
        )
        Sound.CLOSE -> render(0.25, Note(0.0, 0.09, 784.0, 760.0, 0.5, tri = true), Note(0.08, 0.16, 523.0, 480.0, 0.5, tri = true))
        Sound.POPUP -> render(0.09, Note(0.0, 0.08, 620.0, 980.0, 0.55, tri = true))
        Sound.TAB -> render(0.07, Note(0.0, 0.06, 1250.0, 1400.0, 0.5, tri = true))
        Sound.TICK -> render(0.025, Note(0.0, 0.02, 2600.0, 2400.0, 0.35))
        Sound.ERROR -> render(0.24, Note(0.0, 0.09, 233.0, amp = 0.5, tri = true), Note(0.12, 0.11, 220.0, amp = 0.5, tri = true))
    }

    private fun render(length: Double, vararg notes: Note): FloatArray {
        val out = FloatArray((length * RATE).toInt())
        for (n in notes) {
            val start = (n.start * RATE).toInt()
            val count = min((n.dur * RATE).toInt(), out.size - start)
            var phase = 0.0
            for (k in 0 until count) {
                val t = k.toDouble() / RATE
                val progress = k.toDouble() / count
                val freq = n.f0 + (n.f1 - n.f0) * progress
                phase += 2 * PI * freq / RATE
                val wave = if (n.tri) triangle(phase) else sin(phase)
                // 3 ms attack, exponential decay to silence at the end of the note.
                val attack = min(1.0, t / 0.003)
                val decay = exp(-5.0 * progress) * (1 - progress)
                out[start + k] += (wave * n.amp * attack * decay).toFloat()
            }
        }
        return out
    }

    /** Soft triangle: the fundamental plus a little third harmonic (warmer than a sine, never harsh). */
    private fun triangle(phase: Double) = sin(phase) - sin(3 * phase) / 9

    /** Linear up to 0.8, then rounds off smoothly towards 1 instead of clipping hard. */
    private fun softClip(x: Float): Float {
        val a = kotlin.math.abs(x)
        if (a <= 0.8f) return x
        val y = 0.8f + 0.2f * kotlin.math.tanh((a - 0.8f) / 0.2f)
        return if (x < 0) -y else y
    }

    private fun wav(samples: FloatArray): ByteArray {
        val data = samples.size * 2
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(data)
        for (s in samples) b.putShort((softClip(s * BOOST) * 32000).toInt().toShort())
        return b.array()
    }
}
