/*
 * Swipe decoder prototype, Android side: loads the models from the app's assets in the background,
 * keeps the raw touch points of the current gesture (with per-point timestamps, which FlorisBoard's own
 * glide detector does not keep), and decodes a finished glide.
 */

package dev.patrickgold.florisboard.ime.swipeneural

import ai.onnxruntime.OrtEnvironment
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.widget.Toast
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.dictionary.DictionaryManager
import dev.patrickgold.florisboard.ime.dictionary.FlorisUserDictionaryDatabase
import dev.patrickgold.florisboard.ime.dictionary.UserDictionaryEntry
import dev.patrickgold.florisboard.ime.swipecollect.UsageLog
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyboard
import dev.patrickgold.florisboard.lib.FlorisLocale
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.CRC32

object NeuralGlide {
    private const val ASSET_DIR = "swipe_neural"
    /** Upper end of the thread sliders in the settings. */
    const val MAX_THREADS = 8

    private val prefs by FlorisPreferenceStore

    /** Thread settings of the two ONNX sessions, from Settings > Swipe typing & gestures. */
    private data class ThreadSettings(val encoder: Int, val lm: Int, val spinning: Boolean)

    private fun threadSettings() = ThreadSettings(
        prefs.glide.neuralEncoderThreads.get().coerceIn(1, MAX_THREADS),
        prefs.glide.neuralLmThreads.get().coerceIn(1, MAX_THREADS),
        prefs.glide.neuralThreadSpinning.get(),
    )

    @Volatile
    private var appliedThreads: ThreadSettings? = null

    @Volatile
    private var ortEncoder: OrtEncoder? = null

    @Volatile
    private var ortLm: OrtLanguageModel? = null

    private val threadSettingsLock = Any()

    /** Offer the joined form of two swiped words when the language model prefers it by at least this (log). */
    private const val JOIN_MIN_GAIN = 0.0

    /** How often the user words are re-read from the user dictionaries (they can be edited in the settings). */
    private const val USER_WORDS_REFRESH_MS = 60_000L

    /** User-dictionary strength of a word picked once from the bar, and the step per further pick (max 255). */
    private const val PICK_FREQ_FIRST = 128
    private const val PICK_FREQ_STEP = 16

    /**
     * Raw touch samples and letter-key rectangles of one finished gesture; [layout] (full key geometry)
     * only while the usage log records.
     */
    class Gesture(
        val points: List<TouchPoint>,
        val keys: List<KeyRect>,
        val maxPointers: Int = 1,
        val layout: UsageLog.Layout? = null,
    )

    /** CRC32 of the model files, so logged swipes can be matched to the model that decoded them. */
    @Volatile
    var modelId: String = ""
        private set

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var decoder: SwipeDecoder? = null

    @Volatile
    private var loadStarted = false

    @Volatile
    var loadError: String? = null
        private set

    @Volatile
    private var logFile: File? = null

    val isReady: Boolean get() = decoder != null

    /** Starts loading the models on a background thread; returns at once. Safe to call repeatedly. */
    fun ensureLoaded(context: Context) {
        if (loadStarted) return
        synchronized(this) {
            if (loadStarted) return
            loadStarted = true
        }
        val app = context.applicationContext
        appContext = app
        Thread({
            val t0 = System.currentTimeMillis()
            try {
                val crc = CRC32()
                fun asset(name: String): ByteArray =
                    app.assets.open("$ASSET_DIR/$name").use { it.readBytes() }.also { crc.update(it) }
                val env = OrtEnvironment.getEnvironment()
                // no telemetry (the manifest also removes ONNX Runtime's telemetry starter)
                runCatching { env.setTelemetry(false) }
                val ts = threadSettings()
                val enc = OrtEncoder(env, asset("encoder.onnx"), ts.encoder, ts.spinning)
                val lm = OrtLanguageModel(env, asset("lm.onnx"), ts.lm, ts.spinning)
                val d = SwipeDecoder(
                    enc,
                    lm,
                    LexiconTrie.load(asset("lexicon.bin")),
                    BpeTokenizer.load(String(asset("tokenizer.txt"), Charsets.UTF_8)),
                )
                modelId = java.lang.Long.toHexString(crc.value)
                val dir = File(app.getExternalFilesDir(null) ?: app.filesDir, "swipe-neural")
                dir.mkdirs()
                logFile = File(dir, "timing.log")
                loadUserWords(d)
                ortEncoder = enc
                ortLm = lm
                appliedThreads = ts
                decoder = d
                val ms = System.currentTimeMillis() - t0
                log("loaded in $ms ms (threads: encoder ${ts.encoder}, lm ${ts.lm}, spinning ${ts.spinning})")
                try {
                    // swiping works already; prepare word completion and next-word prediction
                    val t1 = System.currentTimeMillis()
                    d.warmUp()
                    log("warm-up ${System.currentTimeMillis() - t1} ms")
                } catch (e: Throwable) {
                    log("warm-up failed: $e")
                }
                applyThreadSettings() // in case they were changed while the models loaded
            } catch (e: Throwable) {
                loadError = e.toString()
                toast(app, "Swipe model failed to load: $e")
            }
        }, "swipe-neural-load").start()
    }

    /**
     * Rebuilds the two ONNX sessions if the thread settings differ from the ones in use. The word list
     * and everything else stay loaded; a swipe made meanwhile waits for the new session. Does nothing
     * before the models are loaded (loading reads the settings itself). Returns at once.
     */
    fun onThreadSettingsChanged() {
        if (decoder == null || appliedThreads == threadSettings()) return
        Thread({ applyThreadSettings() }, "swipe-neural-threads").start()
    }

    private fun applyThreadSettings() {
        synchronized(threadSettingsLock) {
            val app = appContext ?: return
            val enc = ortEncoder ?: return
            val lm = ortLm ?: return
            val ts = threadSettings()
            val old = appliedThreads
            if (ts == old) return
            try {
                val t0 = System.currentTimeMillis()
                fun asset(name: String): ByteArray = app.assets.open("$ASSET_DIR/$name").use { it.readBytes() }
                if (old == null || ts.encoder != old.encoder || ts.spinning != old.spinning) {
                    enc.rebuild(asset("encoder.onnx"), ts.encoder, ts.spinning)
                }
                if (old == null || ts.lm != old.lm || ts.spinning != old.spinning) {
                    lm.rebuild(asset("lm.onnx"), ts.lm, ts.spinning)
                }
                appliedThreads = ts
                log("threads: encoder ${ts.encoder}, lm ${ts.lm}, spinning ${ts.spinning} (rebuilt in ${System.currentTimeMillis() - t0} ms)")
            } catch (e: Throwable) {
                log("thread settings failed: $e")
            }
        }
    }

    private fun toast(context: Context, text: String) {
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    Toast.makeText(context, text, Toast.LENGTH_LONG).show()
                } catch (e: Throwable) {
                    // not essential
                }
            }
        } catch (e: Throwable) {
            // not essential
        }
    }

    /** Timings only, never text: this file is meant to be shared for debugging. */
    private fun log(line: String) {
        if (logFile == null) return
        val due = synchronized(logBuffer) {
            logBuffer.append(System.currentTimeMillis()).append(' ').append(line).append('\n')
            logBuffer.length >= LOG_FLUSH_CHARS || System.currentTimeMillis() - logFlushed >= LOG_FLUSH_MS
        }
        if (due) flushLog()
    }

    // Lines wait in memory and reach the file in batches, not with a file write per swipe and keystroke.
    private const val LOG_FLUSH_CHARS = 8 * 1024
    private const val LOG_FLUSH_MS = 60_000L
    private val logBuffer = StringBuilder()

    @Volatile
    private var logFlushed = System.currentTimeMillis()

    /**
     * Writes the waiting timing lines to the file. Called when enough have gathered and when the keyboard
     * closes, so the file is complete whenever it is looked at. Lines still waiting are lost if the
     * process is killed.
     */
    fun flushLog() {
        val f = logFile ?: return
        val text = synchronized(logBuffer) {
            logFlushed = System.currentTimeMillis()
            if (logBuffer.isEmpty()) return
            logBuffer.toString().also { logBuffer.setLength(0) }
        }
        try {
            if (f.length() > 512 * 1024) f.delete()
            FileOutputStream(f, true).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (e: Throwable) {
            // not essential
        }
    }

    // ------------------------------------------------------------------ touch capture (keyboard's touch thread)

    private var capPointerId = -1
    private var capEnded = false
    private val capPoints = ArrayList<TouchPoint>()
    private var capKeys: List<KeyRect> = emptyList()
    private var capMaxPointers = 0
    private var capLayout: UsageLog.Layout? = null

    /**
     * Must see every touch event of the text keyboard before FlorisBoard's own handling. Coordinates are in
     * the keyboard layout's own pixel space, the same space as the key bounds.
     */
    fun onKeyboardTouchEvent(event: MotionEvent, keyboard: TextKeyboard, kbWidth: Float, kbHeight: Float) {
        if (decoder == null) return
        if (event.pointerCount > capMaxPointers) capMaxPointers = event.pointerCount
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN || capEnded) {
                    resetCapture()
                    capMaxPointers = event.pointerCount
                }
                if (capPointerId != -1) return
                val idx = event.actionIndex
                capPointerId = event.getPointerId(idx)
                capKeys = snapshotLetterKeys(keyboard)
                capLayout = if (UsageLog.isRecording) UsageLog.snapshotLayout(keyboard, kbWidth, kbHeight) else null
                capPoints.add(TouchPoint(event.getX(idx), event.getY(idx), event.eventTime))
            }
            MotionEvent.ACTION_MOVE -> {
                if (capPointerId == -1 || capEnded) return
                val idx = event.findPointerIndex(capPointerId)
                if (idx < 0) return
                for (h in 0 until event.historySize) {
                    capPoints.add(TouchPoint(event.getHistoricalX(idx, h), event.getHistoricalY(idx, h), event.getHistoricalEventTime(h)))
                }
                capPoints.add(TouchPoint(event.getX(idx), event.getY(idx), event.eventTime))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (capPointerId == -1 || capEnded) return
                val idx = event.actionIndex
                if (event.getPointerId(idx) != capPointerId) return
                capPoints.add(TouchPoint(event.getX(idx), event.getY(idx), event.eventTime))
                capEnded = true
            }
            MotionEvent.ACTION_CANCEL -> resetCapture()
        }
    }

    private fun resetCapture() {
        capPointerId = -1
        capEnded = false
        capPoints.clear()
        capKeys = emptyList()
        capLayout = null
    }

    private fun snapshotLetterKeys(keyboard: TextKeyboard): List<KeyRect> {
        val out = ArrayList<KeyRect>(32)
        for (key in keyboard.keys()) {
            if (!key.isVisible) continue
            val label = key.computedData.label.lowercase(Locale.ROOT)
            if (label.length != 1 || !label[0].isLetter()) continue
            val vb = key.visibleBounds
            out.add(KeyRect(label, vb.left, vb.top, vb.width, vb.height))
        }
        return out
    }

    /**
     * The gesture captured so far, if the decoder is loaded and the keyboard is a layout it supports.
     * Null means: use FlorisBoard's own glide typing for this gesture.
     */
    fun takeGestureIfUsable(): Gesture? {
        if (decoder == null || capPoints.size < 2) {
            resetCapture()
            return null
        }
        val keys = capKeys
        val geometry = KeyGeometry.from(keys)
        if (geometry == null || geometry.layout != "qwertz") {
            resetCapture()
            return null
        }
        val g = Gesture(ArrayList(capPoints), keys, capMaxPointers, capLayout)
        resetCapture()
        return g
    }

    // ------------------------------------------------------------------ word completion

    /** Counts completion and prediction requests and swipes: whatever came later makes the earlier ones stale. */
    private val suggestionRequest = java.util.concurrent.atomic.AtomicLong(0)

    /**
     * Completions for the word being typed ([typed], the composing text), best first. Runs the language
     * model: call off the main thread. A request overtaken by a newer one skips the model (its result is
     * discarded anyway). Empty when the decoder is not loaded or on any failure.
     */
    fun complete(typed: String, textBeforeWord: String, max: Int): List<String> {
        val d = decoder ?: return emptyList()
        val ticket = suggestionRequest.incrementAndGet()
        return try {
            refreshUserWordsIfStale(d)
            val t0 = System.nanoTime()
            val out = d.complete(typed, textBeforeWord.takeLast(300), max, isStale = { suggestionRequest.get() != ticket })
            if (out.isNotEmpty()) {
                // scored: words the language model had to score (0: all known from earlier keystrokes of this word)
                log(String.format(Locale.ROOT, "complete len=%d scored=%d ms=%.1f", typed.length, d.lastCompletionScored, (System.nanoTime() - t0) / 1e6))
            }
            out
        } catch (e: Throwable) {
            log("complete failed: $e")
            emptyList()
        }
    }

    /**
     * Whether [word] is in the bundled word list, as typed or with its first letter or all letters in
     * lower case (sentence starts, shift). User words do not count: tapping one makes it stronger.
     */
    fun isListedWord(word: String): Boolean {
        val lex = decoder?.lexicon ?: return true
        if (word.isEmpty() || lex.containsWord(word)) return true
        val decap = word.substring(0, 1).lowercase(Locale.GERMAN) + word.substring(1)
        return lex.containsWord(decap) || lex.containsWord(word.lowercase(Locale.GERMAN))
    }

    // ------------------------------------------------------------------ next-word prediction

    /** The last prediction, so that repeated requests for the same text do not run the model again. */
    @Volatile
    private var lastPrediction: Pair<String, List<String>>? = null

    /**
     * The most likely next words after [textBefore], best first. Runs the language model: call off the
     * main thread. Empty when the decoder is not loaded, the model bundle has no next-token output, the
     * request was overtaken by a newer one or a swipe, or on any failure.
     */
    fun predictNext(textBefore: String, max: Int): List<String> {
        val d = decoder ?: return emptyList()
        val text = textBefore.takeLast(300)
        lastPrediction?.let { if (it.first == text) return it.second.take(max) }
        val ticket = suggestionRequest.incrementAndGet()
        return try {
            refreshUserWordsIfStale(d)
            val t0 = System.nanoTime()
            val out = d.predictNext(text, max, isStale = { suggestionRequest.get() != ticket })
            if (out.isNotEmpty()) {
                lastPrediction = text to out
                log(String.format(Locale.ROOT, "predict ms=%.1f", (System.nanoTime() - t0) / 1e6))
            }
            out
        } catch (e: Throwable) {
            log("predict failed: $e")
            emptyList()
        }
    }

    // ------------------------------------------------------------------ user words

    @Volatile
    private var userWordsLoaded = 0L

    @Volatile
    private var userWordsDirty = false

    /** Reads the enabled user dictionaries (German or no locale) into the decoder. Call off the main thread. */
    private fun loadUserWords(d: SwipeDecoder) {
        userWordsLoaded = System.currentTimeMillis()
        userWordsDirty = false
        try {
            val dm = DictionaryManager.default()
            dm.loadUserDictionariesIfNecessary()
            val entries = ArrayList<Pair<String, Int>>()
            for (dao in listOfNotNull(dm.florisUserDictionaryDao(), dm.systemUserDictionaryDao())) {
                for (e in dao.queryAll()) {
                    val loc = e.locale
                    if (loc == null || loc.lowercase(Locale.ROOT).startsWith("de")) entries.add(e.word to e.freq)
                }
            }
            d.userWords = d.buildUserWords(entries)
            log("user words: ${entries.size}")
        } catch (e: Throwable) {
            log("user words failed: $e")
        }
    }

    private val userWordsReloading = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Re-reads the user words on a background thread if a word was learned or the last read is older than
     * [USER_WORDS_REFRESH_MS] (they can be edited in the settings). Returns at once: the request that
     * triggers it still uses the words read before, so the database is never read during a swipe.
     */
    private fun refreshUserWordsIfStale(d: SwipeDecoder) {
        if (!userWordsDirty && System.currentTimeMillis() - userWordsLoaded <= USER_WORDS_REFRESH_MS) return
        if (!userWordsReloading.compareAndSet(false, true)) return
        Thread({
            try {
                loadUserWords(d)
            } finally {
                userWordsReloading.set(false)
            }
        }, "swipe-neural-user-words").start()
    }

    /**
     * The user picked [word] from the suggestion bar: add it to FlorisBoard's user dictionary (or make an
     * existing entry stronger), so the decoder prefers it from now on. The user can remove it again in
     * Settings > Dictionary. Runs on a background thread; returns at once.
     */
    fun learnPickedWord(word: String, locale: FlorisLocale) {
        val trimmed = word.trim()
        if (trimmed.length < 2 || trimmed.contains(' ') || !trimmed.any { it.isLetter() }) return
        Thread({
            try {
                val d = decoder
                val w = normalizePicked(trimmed, d?.lexicon) ?: return@Thread
                val dm = DictionaryManager.default()
                dm.loadUserDictionariesIfNecessary()
                val dao = dm.florisUserDictionaryDao() ?: return@Thread
                val existing = dao.queryExact(w, locale).firstOrNull() ?: dao.queryExact(w, null).firstOrNull()
                if (existing == null) {
                    val loc = FlorisUserDictionaryDatabase.Converters().localeToString(locale)
                    dao.insert(UserDictionaryEntry(0, w, PICK_FREQ_FIRST, loc, null))
                } else if (existing.freq < 255) {
                    dao.update(existing.copy(freq = (existing.freq + PICK_FREQ_STEP).coerceAtMost(255)))
                }
                userWordsDirty = true
                // read them again now, so the next swipe already knows the word
                if (d != null) refreshUserWordsIfStale(d)
            } catch (e: Throwable) {
                log("learn failed: $e")
            }
        }, "swipe-neural-learn").start()
    }

    /**
     * The form to store: sentence-initial or shifted capitals are undone when the word list knows the
     * word in lower case ("Der" -> "der", "HAUS" -> "Haus"); null for words in all caps that cannot be resolved.
     */
    private fun normalizePicked(w: String, lex: LexiconTrie?): String? {
        if (lex == null) return w
        if (lex.containsWord(w)) return w
        val lower = w.lowercase(Locale.GERMAN)
        val cap = lower.substring(0, 1).uppercase(Locale.GERMAN) + lower.substring(1)
        val decap = w.substring(0, 1).lowercase(Locale.GERMAN) + w.substring(1)
        for (c in listOf(decap, lower, cap)) if (lex.containsWord(c)) return c
        val allCaps = w.length > 1 && w == w.uppercase(Locale.GERMAN)
        return if (allCaps) null else w
    }

    /**
     * If the word before the cursor and the newly swiped [word] look like one compound swiped in two goes,
     * the word before the cursor and the joined form ("Flaschen" to "Flaschenpfand"). Runs the language
     * model: call off the main thread.
     */
    fun joinedForm(textBeforeCursor: String, word: String, wordLm: Double? = null): Pair<String, String>? {
        val d = decoder ?: return null
        return try {
            d.joinedForm(textBeforeCursor, word, JOIN_MIN_GAIN, wordLm)
        } catch (e: Throwable) {
            log("join failed: $e")
            null
        }
    }

    /**
     * Ranked candidates for a gesture, best first, with their scores. Runs the models: call off the main
     * thread. Null on any failure.
     */
    fun decode(gesture: Gesture, textBeforeCursor: String, maxWords: Int): List<Candidate>? {
        val d = decoder ?: return null
        suggestionRequest.incrementAndGet() // a pending completion or prediction must not compete with the swipe
        try {
            refreshUserWordsIfStale(d)
        } catch (e: Throwable) {
            // decode without them
        }
        return try {
            val res = d.decode(gesture.points, gesture.keys, textBeforeCursor) ?: return null
            log(
                String.format(
                    Locale.ROOT, "decode points=%d frames=%d shortlist=%d encoder_ms=%.1f search_ms=%.1f lm_ms=%.1f",
                    gesture.points.size, res.frames, res.shortlist, res.encoderMs, res.searchMs, res.lmMs,
                )
            )
            val cands = res.candidates.take(maxWords)
            if (cands.isEmpty()) null else cands
        } catch (e: Throwable) {
            log("decode failed: $e")
            null
        }
    }
}
