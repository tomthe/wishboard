/*
 * Swipe data collection for training a new glide typing decoder.
 * Not part of upstream FlorisBoard.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.swipecollect

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.view.MotionEvent
import dev.patrickgold.florisboard.BuildConfig
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyboard
import dev.patrickgold.florisboard.subtypeManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

/**
 * Records raw glide gestures together with the word the user was asked to swipe.
 *
 * The keyboard (IME service) and [SwipeCollectActivity] live in the same process and share this
 * object. While [isActive] is true the keyboard feeds every touch event of the text keyboard into
 * [onKeyboardTouchEvent]. When the finger lifts, the gesture is stored if it is a swipe (it started
 * on a letter key and travelled further than a tap would). This does not depend on FlorisBoard's
 * own glide detector or classifier, which only draw the trail and are kept from committing text.
 *
 * Output: one JSON object per line, appended to `swipes-<session>.jsonl` (see [dataFile]).
 */
object SwipeCollector {
    const val SCHEMA_VERSION = 1
    const val PROMPTS_ID = "tatoeba_de_v1"

    private const val PREFS_NAME = "swipe_collect"
    private const val KEY_SESSION = "session"
    private const val KEY_SEQ = "seq"
    private const val KEY_SWIPE_COUNT = "swipe_count"

    /** Called after a write attempt. May be called from a background thread. */
    interface Listener {
        fun onSwipeRecorded(seq: Long, nPoints: Int, durationMs: Long, error: String?)
    }

    class Prompt(val sentenceId: Int, val sentence: String, val wordIdx: Int, val target: String)

    class KeyGeom(
        val code: Int, val label: String,
        val vx: Float, val vy: Float, val vw: Float, val vh: Float,
        val tx: Float, val ty: Float, val tw: Float, val th: Float,
    )

    /** An immutable snapshot of one finished gesture. */
    class Gesture(
        val prompt: Prompt?,
        val xs: FloatArray, val ys: FloatArray, val ts: LongArray,
        val downTime: Long, val maxPointers: Int,
        val keys: List<KeyGeom>, val kbWidth: Float, val kbHeight: Float, val mode: String,
    )

    private val lock = Any()
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null
    private var file: File? = null
    private var lastLayoutId: String? = null

    @Volatile
    var isActive: Boolean = false
        private set

    @Volatile
    var listener: Listener? = null

    @Volatile
    private var prompt: Prompt? = null

    var session: String = ""
        private set

    // --- capture state, only touched on the keyboard's touch thread (main thread) ---
    private var capPointerId = -1
    private var capEnded = false
    private var capDownTime = 0L
    private var capMaxPointers = 0
    private val capXs = ArrayList<Float>()
    private val capYs = ArrayList<Float>()
    private val capTs = ArrayList<Long>()
    private var capKeys: List<KeyGeom> = emptyList()
    private var capKbWidth = 0f
    private var capKbHeight = 0f
    private var capMode = ""

    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            val ctx = context.applicationContext
            val p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            var s = p.getString(KEY_SESSION, null)
            if (s == null) {
                s = UUID.randomUUID().toString()
                p.edit().putString(KEY_SESSION, s).apply()
            }
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dir = File(base, "swipe-collect")
            dir.mkdirs()
            session = s
            prefs = p
            file = File(dir, "swipes-$s.jsonl")
            appContext = ctx
        }
    }

    fun setActive(active: Boolean) {
        isActive = active && appContext != null
    }

    fun setPrompt(p: Prompt?) {
        prompt = p
    }

    fun dataFile(): File? = file

    fun totalSwipeCount(): Long = prefs?.getLong(KEY_SWIPE_COUNT, 0L) ?: 0L

    /** Strips punctuation glued to the edges of a sentence token ("Hause," -> "Hause"). */
    fun stripEdges(token: String): String = token.trim { !it.isLetterOrDigit() }

    /** The letters a finger has to visit on a 26-key layout: ä->a, ö->o, ü->u, ß->s. Null if not swipeable. */
    fun foldToKeys(word: String): String? {
        val sb = StringBuilder()
        for (ch in word.lowercase(Locale.GERMAN)) {
            when {
                ch in 'a'..'z' -> sb.append(ch)
                ch == 'ä' -> sb.append('a')
                ch == 'ö' -> sb.append('o')
                ch == 'ü' -> sb.append('u')
                ch == 'ß' -> sb.append('s')
                ch.isLetterOrDigit() -> return null
                else -> { /* apostrophes, hyphens: no key */ }
            }
        }
        return sb.toString()
    }

    /** A word needs at least two different keys to be a swipe at all. */
    fun isSwipeable(word: String): Boolean {
        val folded = foldToKeys(word) ?: return false
        return folded.toSet().size >= 2
    }

    // ------------------------------------------------------------------ touch capture

    /**
     * Must be called for every touch event of the text keyboard, before FlorisBoard's own handling.
     * Coordinates are in the keyboard layout's own pixel space, the same space as the key bounds.
     */
    fun onKeyboardTouchEvent(event: MotionEvent, keyboard: TextKeyboard, kbWidth: Float, kbHeight: Float) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN || capEnded) {
                    resetCapture()
                }
                if (event.pointerCount > capMaxPointers) capMaxPointers = event.pointerCount
                if (capPointerId != -1) return
                val idx = event.actionIndex
                capPointerId = event.getPointerId(idx)
                capDownTime = event.eventTime
                capKbWidth = kbWidth
                capKbHeight = kbHeight
                capMode = keyboard.mode.toString()
                capKeys = snapshotKeys(keyboard)
                addPoint(event.getX(idx), event.getY(idx), event.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                if (capPointerId == -1 || capEnded) return
                val idx = event.findPointerIndex(capPointerId)
                if (idx < 0) return
                if (event.pointerCount > capMaxPointers) capMaxPointers = event.pointerCount
                for (h in 0 until event.historySize) {
                    addPoint(event.getHistoricalX(idx, h), event.getHistoricalY(idx, h), event.getHistoricalEventTime(h))
                }
                addPoint(event.getX(idx), event.getY(idx), event.eventTime)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (capPointerId == -1 || capEnded) return
                val idx = event.actionIndex
                if (event.getPointerId(idx) != capPointerId) return
                addPoint(event.getX(idx), event.getY(idx), event.eventTime)
                capEnded = true
                finishCapture()
            }
            MotionEvent.ACTION_CANCEL -> resetCapture()
        }
    }

    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Stores the finished gesture if it is a swipe: on the letter keyboard, begun on a letter key, longer than a tap. */
    private fun finishCapture() {
        val n = capXs.size
        if (n < 3 || !capMode.equals("CHARACTERS", ignoreCase = true)) return
        val letters = capKeys.filter { it.code > 0 && Character.isLetter(it.code) }
        if (letters.isEmpty()) return
        val widths = letters.map { it.vw }.sorted()
        val keyWidth = widths[widths.size / 2]
        val x0 = capXs[0]
        val y0 = capYs[0]
        val startsOnLetter = letters.any { x0 >= it.tx && x0 <= it.tx + it.tw && y0 >= it.ty && y0 <= it.ty + it.th }
        var length = 0f
        for (i in 1 until n) {
            val dx = capXs[i] - capXs[i - 1]
            val dy = capYs[i] - capYs[i - 1]
            length += kotlin.math.sqrt(dx * dx + dy * dy)
        }
        if (!startsOnLetter || length < 0.6f * keyWidth) return
        val ctx = appContext ?: return
        val gesture = takeGesture() ?: return
        var locale = ""
        var layoutName = ""
        try {
            val subtype = ctx.subtypeManager().value.activeSubtype
            locale = subtype.primaryLocale.languageTag()
            layoutName = subtype.layoutMap.characters.toString()
        } catch (e: Throwable) {
            // geometry is logged anyway
        }
        writer.execute { recordSwipe(gesture, null, locale, layoutName) }
    }

    /** Hands out the gesture captured so far (with the prompt shown at this moment) and clears the buffer. */
    fun takeGesture(): Gesture? {
        val n = capXs.size
        if (n == 0) {
            resetCapture()
            return null
        }
        val xs = FloatArray(n)
        val ys = FloatArray(n)
        val ts = LongArray(n)
        for (i in 0 until n) {
            xs[i] = capXs[i]
            ys[i] = capYs[i]
            ts[i] = capTs[i]
        }
        val g = Gesture(prompt, xs, ys, ts, capDownTime, capMaxPointers, capKeys, capKbWidth, capKbHeight, capMode)
        resetCapture()
        return g
    }

    private fun resetCapture() {
        capPointerId = -1
        capEnded = false
        capDownTime = 0L
        capMaxPointers = 0
        capXs.clear()
        capYs.clear()
        capTs.clear()
        capKeys = emptyList()
    }

    private fun addPoint(x: Float, y: Float, t: Long) {
        capXs.add(x)
        capYs.add(y)
        capTs.add(t)
    }

    private fun snapshotKeys(keyboard: TextKeyboard): List<KeyGeom> {
        val out = ArrayList<KeyGeom>()
        for (key in keyboard.keys()) {
            if (!key.isVisible) continue
            val data = key.computedData
            val vb = key.visibleBounds
            val tb = key.touchBounds
            out.add(
                KeyGeom(
                    data.code, data.label,
                    vb.left, vb.top, vb.width, vb.height,
                    tb.left, tb.top, tb.width, tb.height,
                )
            )
        }
        return out
    }

    // ------------------------------------------------------------------ writing

    /**
     * Writes one "swipe" line (and a "layout" line first if the key geometry changed). Safe to call
     * from a background thread.
     */
    fun recordSwipe(gesture: Gesture?, classifierTop: String?, locale: String, layoutName: String) {
        val l = listener
        val p = gesture?.prompt
        if (gesture == null || p == null || appContext == null) {
            l?.onSwipeRecorded(-1L, 0, 0L, "no gesture or no prompt")
            return
        }
        val n = gesture.xs.size
        val duration = if (n > 0) gesture.ts[n - 1] - gesture.downTime else 0L
        try {
            val seq: Long = synchronized(lock) {
                val layoutId = writeLayoutIfChanged(gesture, locale, layoutName)
                val s = nextSeq()
                val o = baseRecord("swipe", s, p)
                o.put("layout_id", layoutId)
                o.put("t0_uptime_ms", gesture.downTime)
                o.put("n_points", n)
                o.put("max_pointers", gesture.maxPointers)
                val pts = JSONArray()
                for (i in 0 until n) {
                    val pt = JSONArray()
                    pt.put(r2(gesture.xs[i]))
                    pt.put(r2(gesture.ys[i]))
                    pt.put(gesture.ts[i] - gesture.downTime)
                    pts.put(pt)
                }
                o.put("points", pts)
                if (classifierTop != null) {
                    o.put("classifier_top", classifierTop)
                }
                o.put("app", BuildConfig.VERSION_NAME + " " + BuildConfig.BUILD_COMMIT_HASH)
                appendLine(o.toString())
                val pr = prefs
                if (pr != null) {
                    pr.edit().putLong(KEY_SWIPE_COUNT, pr.getLong(KEY_SWIPE_COUNT, 0L) + 1L).apply()
                }
                s
            }
            l?.onSwipeRecorded(seq, n, duration, null)
        } catch (e: Throwable) {
            l?.onSwipeRecorded(-1L, n, duration, e.toString())
        }
    }

    /** Marks the word currently prompted as skipped by the user. Returns false if writing failed. */
    fun recordSkip(): Boolean {
        val p = prompt ?: return false
        return try {
            synchronized(lock) {
                appendLine(baseRecord("skip", nextSeq(), p).toString())
            }
            true
        } catch (e: Throwable) {
            false
        }
    }

    /** Marks an earlier swipe record as superseded; the file itself is never edited. */
    fun recordRedo(redoOfSeq: Long): Boolean {
        return try {
            synchronized(lock) {
                val o = JSONObject()
                o.put("v", SCHEMA_VERSION)
                o.put("type", "redo")
                o.put("seq", nextSeq())
                o.put("ts", System.currentTimeMillis())
                o.put("session", session)
                o.put("redo_of_seq", redoOfSeq)
                appendLine(o.toString())
                val pr = prefs
                if (pr != null) {
                    val c = pr.getLong(KEY_SWIPE_COUNT, 0L)
                    pr.edit().putLong(KEY_SWIPE_COUNT, if (c > 0L) c - 1L else 0L).apply()
                }
            }
            true
        } catch (e: Throwable) {
            false
        }
    }

    private fun baseRecord(type: String, seq: Long, p: Prompt): JSONObject {
        val o = JSONObject()
        o.put("v", SCHEMA_VERSION)
        o.put("type", type)
        o.put("seq", seq)
        o.put("ts", System.currentTimeMillis())
        o.put("session", session)
        o.put("prompts", PROMPTS_ID)
        o.put("sentence_id", p.sentenceId)
        o.put("sentence", p.sentence)
        o.put("word_idx", p.wordIdx)
        o.put("target", p.target)
        return o
    }

    private fun writeLayoutIfChanged(g: Gesture, locale: String, layoutName: String): String {
        val ctx = appContext!!
        val dm = ctx.resources.displayMetrics
        val body = JSONObject()
        body.put("kb_width", r2(g.kbWidth))
        body.put("kb_height", r2(g.kbHeight))
        body.put("mode", g.mode)
        body.put("locale", locale)
        body.put("layout_name", layoutName)
        body.put("density", dm.density.toDouble())
        body.put("density_dpi", dm.densityDpi)
        body.put("xdpi", r2(dm.xdpi))
        body.put("ydpi", r2(dm.ydpi))
        body.put("screen_w", dm.widthPixels)
        body.put("screen_h", dm.heightPixels)
        body.put(
            "orientation",
            if (ctx.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait"
        )
        body.put("device", Build.MANUFACTURER + " " + Build.MODEL)
        body.put("android", Build.VERSION.RELEASE)
        body.put("sdk", Build.VERSION.SDK_INT)
        val keys = JSONArray()
        for (k in g.keys) {
            // Letter keys are logged in lower case so that the shift state does not create a new layout.
            val code = if (k.code > 0 && Character.isLetter(k.code)) Character.toLowerCase(k.code) else k.code
            val ko = JSONObject()
            ko.put("code", code)
            ko.put("label", k.label.lowercase(Locale.ROOT))
            ko.put("vx", r2(k.vx))
            ko.put("vy", r2(k.vy))
            ko.put("vw", r2(k.vw))
            ko.put("vh", r2(k.vh))
            ko.put("tx", r2(k.tx))
            ko.put("ty", r2(k.ty))
            ko.put("tw", r2(k.tw))
            ko.put("th", r2(k.th))
            keys.put(ko)
        }
        body.put("keys", keys)
        val id = Integer.toHexString(body.toString().hashCode())
        if (id != lastLayoutId) {
            body.put("v", SCHEMA_VERSION)
            body.put("type", "layout")
            body.put("layout_id", id)
            body.put("ts", System.currentTimeMillis())
            body.put("session", session)
            appendLine(body.toString())
            lastLayoutId = id
        }
        return id
    }

    private fun nextSeq(): Long {
        val pr = prefs ?: return -1L
        val seq = pr.getLong(KEY_SEQ, 0L) + 1L
        pr.edit().putLong(KEY_SEQ, seq).apply()
        return seq
    }

    private fun appendLine(line: String) {
        val f = file ?: throw IllegalStateException("SwipeCollector not initialised")
        FileOutputStream(f, true).use { out ->
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
        }
    }

    /** Rounds to 1/100 px and keeps JSON free of NaN/Infinity. */
    private fun r2(v: Float): Double {
        if (v.isNaN() || v.isInfinite()) return 0.0
        return Math.round(v * 100.0) / 100.0
    }
}
