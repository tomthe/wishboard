/*
 * Opt-in usage log for improving the swipe decoder. Not part of upstream FlorisBoard.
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
import android.os.Handler
import android.os.Looper
import dev.patrickgold.florisboard.BuildConfig
import dev.patrickgold.florisboard.ime.swipeneural.Candidate
import dev.patrickgold.florisboard.ime.swipeneural.TouchPoint
import dev.patrickgold.florisboard.ime.text.keyboard.TextKeyboard
import dev.patrickgold.florisboard.subtypeManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.GZIPOutputStream

/**
 * Records, during normal typing, what is needed to learn from real use: every swipe the neural decoder
 * handled (raw touch points, key geometry, the text before the cursor, the ranked candidates, the word
 * committed), every word the user then picked from the suggestion bar instead, and snapshots of the text
 * in the field, which show what the user finally kept (also after deleting and retyping a word).
 *
 * Off by default. Nothing is recorded in password fields, number/phone fields, raw input editors,
 * incognito mode, or while the Swipe Collector is running. The file stays on the phone until the user
 * shares it (the app has no internet permission).
 *
 * Output: one JSON object per line in `usage-log/usage-<session>.jsonl`; record types are described in
 * the project README ("Usage log"). Layout records use the same fields as the Swipe Collector's.
 */
object UsageLog {
    const val SCHEMA_VERSION = 1

    private const val PREFS_NAME = "usage_log"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_SESSION = "session"
    private const val KEY_SEQ = "seq"
    private const val KEY_SWIPES = "swipes"
    private const val KEY_PICKS = "picks"
    private const val KEY_FIELD = "field"

    private const val CONTEXT_CHARS = 300
    private const val MAX_CANDIDATES = 10
    private const val IDLE_SNAPSHOT_MS = 2000L
    private const val SAMPLE_DELAY_MS = 150L

    /** A text shrinking by more than this many characters at once (sent, cleared) is snapshotted first. */
    private const val DROP_CHARS = 15

    /** Key geometry of one keyboard, as a Swipe Collector "layout" record body. */
    class Layout(val id: String, val body: JSONObject)

    private val lock = Any()
    private val writer = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var appContext: Context? = null
    private var prefs: SharedPreferences? = null
    private var file: File? = null
    private var seq = 0L
    private val writtenLayouts = HashSet<String>()

    var session: String = ""
        private set

    @Volatile
    var isEnabled: Boolean = false
        private set

    // --- field state, main thread only ---
    private var fieldId = 0L
    private var fieldAllowed = false
    private var lastSeen: Pair<String, String>? = null
    private var lastWritten: Pair<String, String>? = null
    private var contentProvider: (() -> Pair<String, String>)? = null

    // --- layout cache, main thread only ---
    private var cacheKey: Triple<Int, Float, Float>? = null
    private var cacheLayout: Layout? = null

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
            prefs = p
            session = s
            seq = p.getLong(KEY_SEQ, 0L)
            fieldId = p.getLong(KEY_FIELD, 0L)
            file = File(dir(ctx), "usage-$s.jsonl")
            isEnabled = p.getBoolean(KEY_ENABLED, false)
            appContext = ctx
        }
    }

    private fun dir(ctx: Context): File {
        val d = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "usage-log")
        d.mkdirs()
        return d
    }

    fun setEnabled(enabled: Boolean) {
        val p = prefs ?: return
        isEnabled = enabled
        p.edit().putBoolean(KEY_ENABLED, enabled).apply()
        if (!enabled) main.post { lastSeen = null }
    }

    /** True while a swipe in the current field may be recorded. Main thread. */
    val isRecording: Boolean
        get() = isEnabled && fieldAllowed && !SwipeCollector.isActive && appContext != null

    // ------------------------------------------------------------------ editor events (main thread)

    /**
     * A text field got the keyboard. [allowed] is false for fields that must never be recorded
     * (passwords, numbers, raw editors, incognito); the caller decides.
     */
    fun onFieldStart(allowed: Boolean, packageName: String?, provider: () -> Pair<String, String>) {
        flushIdle()
        fieldAllowed = allowed
        lastSeen = null
        lastWritten = null
        contentProvider = provider
        if (!isRecording) return
        fieldId++
        prefs?.edit()?.putLong(KEY_FIELD, fieldId)?.apply()
        val o = record("field_start")
        o.put("field", fieldId)
        o.put("package", packageName ?: "")
        write(o)
    }

    /** The field's text or cursor changed; the content is read a moment later, when the editor has caught up. */
    fun onEditorChanged() {
        if (!isRecording) return
        main.removeCallbacks(sample)
        main.postDelayed(sample, SAMPLE_DELAY_MS)
    }

    fun onFieldEnd() {
        main.removeCallbacks(sample)
        if (isRecording) {
            sample.run()
            flushIdle()
            val o = record("field_end")
            o.put("field", fieldId)
            write(o)
        }
        fieldAllowed = false
        contentProvider = null
        lastSeen = null
        lastWritten = null
    }

    private val sample = Runnable {
        if (!isRecording) return@Runnable
        val cur = try {
            contentProvider?.invoke()
        } catch (e: Throwable) {
            null
        } ?: return@Runnable
        val last = lastSeen
        if (last != null && cur.first.length + cur.second.length < last.first.length + last.second.length - DROP_CHARS) {
            writeText(last, "before_drop")
        }
        lastSeen = cur
        main.removeCallbacks(idle)
        main.postDelayed(idle, IDLE_SNAPSHOT_MS)
    }

    private val idle = Runnable { flushIdle() }

    private fun flushIdle() {
        main.removeCallbacks(idle)
        val cur = lastSeen ?: return
        if (isRecording) writeText(cur, "idle")
    }

    private fun writeText(content: Pair<String, String>, reason: String) {
        if (content == lastWritten) return
        lastWritten = content
        val o = record("text")
        o.put("field", fieldId)
        o.put("reason", reason)
        o.put("before", content.first)
        o.put("after", content.second)
        write(o)
    }

    // ------------------------------------------------------------------ swipes and picks

    /** Key geometry of [keyboard]; cached while the keyboard and its size stay the same. Main thread. */
    fun snapshotLayout(keyboard: TextKeyboard, kbWidth: Float, kbHeight: Float): Layout? {
        val ctx = appContext ?: return null
        val key = Triple(System.identityHashCode(keyboard), kbWidth, kbHeight)
        if (key == cacheKey) cacheLayout?.let { return it }
        return try {
            val dm = ctx.resources.displayMetrics
            val body = JSONObject()
            body.put("kb_width", r2(kbWidth))
            body.put("kb_height", r2(kbHeight))
            body.put("mode", keyboard.mode.toString())
            try {
                val subtype = ctx.subtypeManager().value.activeSubtype
                body.put("locale", subtype.primaryLocale.languageTag())
                body.put("layout_name", subtype.layoutMap.characters.toString())
            } catch (e: Throwable) {
                // geometry is logged anyway
            }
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
            for (k in keyboard.keys()) {
                if (!k.isVisible) continue
                val data = k.computedData
                val vb = k.visibleBounds
                val tb = k.touchBounds
                val code = if (data.code > 0 && Character.isLetter(data.code)) Character.toLowerCase(data.code) else data.code
                val ko = JSONObject()
                ko.put("code", code)
                ko.put("label", data.label.lowercase(Locale.ROOT))
                ko.put("vx", r2(vb.left)); ko.put("vy", r2(vb.top)); ko.put("vw", r2(vb.width)); ko.put("vh", r2(vb.height))
                ko.put("tx", r2(tb.left)); ko.put("ty", r2(tb.top)); ko.put("tw", r2(tb.width)); ko.put("th", r2(tb.height))
                keys.put(ko)
            }
            body.put("keys", keys)
            val layout = Layout(Integer.toHexString(body.toString().hashCode()), body)
            cacheKey = key
            cacheLayout = layout
            layout
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * One swipe the neural decoder handled. [candidates] null: decoding failed and FlorisBoard's own
     * classifier took over. Returns the record id, which later "pick" records refer to, or -1.
     */
    fun recordSwipe(
        points: List<TouchPoint>,
        maxPointers: Int,
        layout: Layout?,
        textBefore: String,
        candidates: List<Candidate>?,
        committed: String?,
        joined: Pair<String, String>?,
        modelId: String,
    ): Long {
        if (!isRecording || points.isEmpty()) return -1L
        val o = record("swipe")
        val id = o.getLong("seq")
        val t0 = points[0].t
        o.put("field", fieldId)
        o.put("layout_id", layout?.id ?: "")
        o.put("t0_uptime_ms", t0)
        o.put("n_points", points.size)
        o.put("max_pointers", maxPointers)
        val pts = JSONArray()
        for (p in points) {
            val pt = JSONArray()
            pt.put(r2(p.x)); pt.put(r2(p.y)); pt.put(p.t - t0)
            pts.put(pt)
        }
        o.put("points", pts)
        o.put("context", textBefore.takeLast(CONTEXT_CHARS))
        o.put("model", modelId)
        if (candidates == null) {
            o.put("decoder", "failed")
        } else {
            o.put("decoder", "neural")
            val cs = JSONArray()
            for (c in candidates.take(MAX_CANDIDATES)) {
                val a = JSONArray()
                a.put(c.word); a.put(r3(c.ctc)); a.put(r3(c.lm)); a.put(r3(c.score))
                cs.put(a)
            }
            o.put("candidates", cs)
        }
        if (committed != null) o.put("committed", committed)
        if (joined != null) o.put("joined", JSONArray().put(joined.first).put(joined.second))
        val lay = layout
        writer.execute {
            synchronized(lock) {
                try {
                    if (lay != null && writtenLayouts.add(lay.id)) {
                        val l = JSONObject(lay.body.toString())
                        l.put("v", SCHEMA_VERSION)
                        l.put("type", "layout")
                        l.put("layout_id", lay.id)
                        l.put("ts", System.currentTimeMillis())
                        l.put("session", session)
                        appendLine(l.toString())
                    }
                    appendLine(o.toString())
                    bump(KEY_SWIPES)
                } catch (e: Throwable) {
                    // the log must never disturb typing
                }
            }
        }
        return id
    }

    /** The user tapped [chosen] in the bar to replace [replaced], the word swipe [swipeId] had put in the text. */
    fun recordPick(swipeId: Long, replaced: String, chosen: String, replacedOk: Boolean) {
        if (!isRecording) return
        val o = record("pick")
        o.put("field", fieldId)
        o.put("swipe", swipeId)
        o.put("replaced", replaced)
        o.put("chosen", chosen)
        o.put("ok", replacedOk)
        write(o) { bump(KEY_PICKS) }
    }

    /** An ordinary suggestion (not a swipe alternative) was committed: tapped in the bar, or [auto] on space. */
    fun recordSuggestionPick(text: String, textBefore: String, auto: Boolean) {
        if (!isRecording) return
        val o = record("suggestion_pick")
        o.put("field", fieldId)
        o.put("text", text)
        o.put("auto", auto)
        o.put("context", textBefore.takeLast(CONTEXT_CHARS))
        write(o) { if (!auto) bump(KEY_PICKS) }
    }

    // ------------------------------------------------------------------ file

    fun dataFile(): File? = file

    fun swipeCount(): Long = prefs?.getLong(KEY_SWIPES, 0L) ?: 0L

    fun pickCount(): Long = prefs?.getLong(KEY_PICKS, 0L) ?: 0L

    /** Gzipped copy of the log in [outDir], named with session and date, or null if there is no log yet. */
    fun exportCopy(outDir: File): File? {
        val src = file ?: return null
        synchronized(lock) {
            if (!src.exists() || src.length() == 0L) return null
            outDir.mkdirs()
            val date = SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date())
            val out = File(outDir, "usage-${session.take(8)}-$date.jsonl.gz")
            src.inputStream().use { inp ->
                GZIPOutputStream(FileOutputStream(out)).use { gz -> inp.copyTo(gz) }
            }
            return out
        }
    }

    /** Deletes the log and starts a new session id, so later files cannot be confused with the deleted one. */
    fun deleteAll(): Boolean {
        val ctx = appContext ?: return false
        val p = prefs ?: return false
        synchronized(lock) {
            var ok = true
            dir(ctx).listFiles()?.forEach { if (!it.delete()) ok = false }
            val s = UUID.randomUUID().toString()
            session = s
            seq = 0L
            writtenLayouts.clear()
            file = File(dir(ctx), "usage-$s.jsonl")
            p.edit().putString(KEY_SESSION, s).putLong(KEY_SEQ, 0L).putLong(KEY_SWIPES, 0L).putLong(KEY_PICKS, 0L).apply()
            return ok
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun record(type: String): JSONObject {
        val o = JSONObject()
        o.put("v", SCHEMA_VERSION)
        o.put("type", type)
        o.put("seq", nextSeq())
        o.put("ts", System.currentTimeMillis())
        o.put("session", session)
        return o
    }

    private fun nextSeq(): Long {
        synchronized(lock) {
            seq++
            prefs?.edit()?.putLong(KEY_SEQ, seq)?.apply()
            return seq
        }
    }

    private fun write(o: JSONObject, after: (() -> Unit)? = null) {
        writer.execute {
            synchronized(lock) {
                try {
                    appendLine(o.toString())
                    after?.invoke()
                } catch (e: Throwable) {
                    // the log must never disturb typing
                }
            }
        }
    }

    private fun bump(key: String) {
        val p = prefs ?: return
        p.edit().putLong(key, p.getLong(key, 0L) + 1L).apply()
    }

    private fun appendLine(line: String) {
        val f = file ?: return
        f.parentFile?.mkdirs()
        FileOutputStream(f, true).use { it.write((line + "\n").toByteArray(Charsets.UTF_8)) }
    }

    private fun r2(v: Float): Double {
        if (v.isNaN() || v.isInfinite()) return 0.0
        return Math.round(v * 100.0) / 100.0
    }

    private fun r3(v: Double): Double {
        if (v.isNaN() || v.isInfinite()) return -1e9
        return Math.round(v * 1000.0) / 1000.0
    }
}
