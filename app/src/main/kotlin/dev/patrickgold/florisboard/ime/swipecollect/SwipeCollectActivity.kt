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

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.lib.FlorisLocale
import dev.patrickgold.florisboard.lib.util.InputMethodUtils
import dev.patrickgold.florisboard.subtypeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections
import java.util.Random
import java.util.UUID

/**
 * Shows German sentences word by word; every glide made on the keyboard while this screen is in the
 * foreground is stored by [SwipeCollector] with the highlighted word as its label. Nothing is typed.
 *
 * Plain Views on purpose: no Compose and no FlorisBoard settings DSL, so there is little to break.
 */
@Suppress("DEPRECATION")
class SwipeCollectActivity : Activity(), SwipeCollector.Listener {
    companion object {
        private const val ASSET_SENTENCES = "swipe_collect/sentences_de.txt"
        private const val PREFS_NAME = "swipe_collect_ui"
        private const val KEY_SENT_POS = "sent_pos"
        private const val KEY_WORD_IDX = "word_idx"
    }

    private lateinit var uiPrefs: SharedPreferences
    private var sentences: List<String> = emptyList()
    private var order: List<Int> = emptyList()
    private var sentPos = 0
    private var wordIdx = 0
    private var tokens: List<String> = emptyList()
    private var tokenStarts: List<Int> = emptyList()
    private var runCount = 0
    private var lastSeq = -1L
    private var lastSentPos = 0
    private var lastWordIdx = 0

    private val uiScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var glideOn = false

    private lateinit var statusView: TextView
    private lateinit var sentenceView: TextView
    private lateinit var targetView: TextView
    private lateinit var hintView: TextView
    private lateinit var inputView: EditText
    private lateinit var pathView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        SwipeCollector.init(applicationContext)
        uiPrefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        sentences = loadSentences()
        order = buildOrder(sentences.size, SwipeCollector.session)
        sentPos = uiPrefs.getInt(KEY_SENT_POS, 0)
        wordIdx = uiPrefs.getInt(KEY_WORD_IDX, 0)
        window.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
        )
        setContentView(buildUi())
        showCurrent()
    }

    override fun onResume() {
        super.onResume()
        SwipeCollector.listener = this
        SwipeCollector.setActive(true)
        inputView.requestFocus()
        ensureGlideTypingOn()
        updateStatus()
    }

    override fun onPause() {
        SwipeCollector.setActive(false)
        SwipeCollector.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) updateStatus()   // e.g. after the keyboard picker closes
    }

    /** Glide typing draws the trail and keeps a swipe from typing letters; switch it on for the user. */
    private fun ensureGlideTypingOn() {
        uiScope.launch {
            try {
                val prefs by FlorisPreferenceStore
                if (!prefs.glide.enabled.get()) {
                    prefs.glide.enabled.set(true)
                }
                glideOn = prefs.glide.enabled.get()
            } catch (e: Throwable) {
                glideOn = false
            }
            updateStatus()
        }
    }

    private fun germanQwertzSubtype() = subtypeManager().value.subtypes.firstOrNull {
        it.primaryLocale.language == "de" && it.layoutMap.characters.toString().endsWith(":qwertz")
    }

    private fun onUseGermanQwertz() {
        try {
            val manager = subtypeManager().value
            val existing = germanQwertzSubtype()
            if (existing != null) {
                manager.switchToSubtypeById(existing.id)
            } else {
                val preset = manager.getSubtypePresetForLocale(FlorisLocale.from("de", "DE"))
                if (preset == null || !preset.preferred.characters.toString().endsWith(":qwertz")) {
                    hintView.text = "German QWERTZ preset not found. Add it by hand: FlorisBoard settings > Languages & Layouts > German (Germany)."
                    return
                }
                manager.addSubtype(preset.toSubtype())
                // the new subtype is stored asynchronously; switch to it once it exists
                statusView.postDelayed({
                    try {
                        germanQwertzSubtype()?.let { manager.switchToSubtypeById(it.id) }
                    } catch (e: Throwable) {
                        hintView.text = "Could not switch the layout: $e"
                    }
                    statusView.postDelayed({ updateStatus() }, 500)
                }, 700)
            }
            statusView.postDelayed({ updateStatus() }, 500)
        } catch (e: Throwable) {
            hintView.text = "Could not set the layout: $e"
        }
    }

    private fun onEnableKeyboard() {
        try {
            InputMethodUtils.showImeEnablerActivity(this)
        } catch (e: Throwable) {
            hintView.text = "Could not open the Android keyboard settings: $e"
        }
    }

    // ------------------------------------------------------------------ prompts

    private fun loadSentences(): List<String> {
        return try {
            // No filtering: the line number is the sentence id.
            assets.open(ASSET_SENTENCES).bufferedReader(Charsets.UTF_8).use { reader ->
                reader.readLines()
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Sentence order is shuffled once per install (seeded by the session id) and then kept. */
    private fun buildOrder(n: Int, session: String): List<Int> {
        val idx = ArrayList<Int>(n)
        for (i in 0 until n) {
            idx.add(i)
        }
        val seed = try {
            UUID.fromString(session).mostSignificantBits
        } catch (e: Exception) {
            session.hashCode().toLong()
        }
        Collections.shuffle(idx, Random(seed))
        return idx
    }

    private fun tokenize(sentence: String) {
        val toks = ArrayList<String>()
        val starts = ArrayList<Int>()
        var i = 0
        val n = sentence.length
        while (i < n) {
            while (i < n && sentence[i] == ' ') i++
            if (i >= n) break
            val start = i
            while (i < n && sentence[i] != ' ') i++
            toks.add(sentence.substring(start, i))
            starts.add(start)
        }
        tokens = toks
        tokenStarts = starts
    }

    /** Moves to the next swipeable word (possibly in a later sentence) and shows it. */
    private fun showCurrent() {
        if (order.isEmpty()) {
            tokens = emptyList()
            SwipeCollector.setPrompt(null)
            sentenceView.text = "Could not load $ASSET_SENTENCES from the app assets."
            targetView.text = ""
            return
        }
        if (sentPos < 0 || sentPos >= order.size) {
            sentPos = 0
            wordIdx = 0
        }
        var guard = 0
        while (true) {
            tokenize(sentences[order[sentPos]])
            if (wordIdx < 0) wordIdx = 0
            while (wordIdx < tokens.size && !SwipeCollector.isSwipeable(SwipeCollector.stripEdges(tokens[wordIdx]))) {
                wordIdx++
            }
            if (wordIdx < tokens.size) break
            sentPos = (sentPos + 1) % order.size
            wordIdx = 0
            guard++
            if (guard > order.size) {
                tokens = emptyList()
                SwipeCollector.setPrompt(null)
                sentenceView.text = "No swipeable words found."
                targetView.text = ""
                return
            }
        }
        uiPrefs.edit().putInt(KEY_SENT_POS, sentPos).putInt(KEY_WORD_IDX, wordIdx).apply()

        val sentenceId = order[sentPos]
        val sentence = sentences[sentenceId]
        val target = SwipeCollector.stripEdges(tokens[wordIdx])
        SwipeCollector.setPrompt(SwipeCollector.Prompt(sentenceId, sentence, wordIdx, target))

        val span = SpannableString(sentence)
        val start = tokenStarts[wordIdx]
        val end = start + tokens[wordIdx].length
        span.setSpan(BackgroundColorSpan(Color.rgb(255, 224, 130)), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        span.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        sentenceView.text = span
        targetView.text = target
        inputView.setText("")
        updateStatus()
    }

    // ------------------------------------------------------------------ collector callback

    override fun onSwipeRecorded(seq: Long, nPoints: Int, durationMs: Long, error: String?) {
        runOnUiThread {
            if (error != null || seq < 0L) {
                hintView.text = "NOT saved: $error"
            } else {
                runCount++
                lastSeq = seq
                lastSentPos = sentPos
                lastWordIdx = wordIdx
                hintView.text = "Saved ($nPoints points, $durationMs ms)"
                wordIdx++
                showCurrent()
            }
        }
    }

    // ------------------------------------------------------------------ buttons

    private fun onSkipWord() {
        if (tokens.isEmpty()) return
        hintView.text = if (SwipeCollector.recordSkip()) "Skipped" else "Skipped (could not write the skip record)"
        wordIdx++
        showCurrent()
    }

    private fun onRedoLast() {
        if (lastSeq < 0L) {
            hintView.text = "Nothing to redo"
            return
        }
        if (SwipeCollector.recordRedo(lastSeq)) {
            if (runCount > 0) runCount--
            sentPos = lastSentPos
            wordIdx = lastWordIdx
            lastSeq = -1L
            hintView.text = "Previous swipe marked as discarded, swipe the word again"
            showCurrent()
        } else {
            hintView.text = "Could not write the redo record"
        }
    }

    private fun onNextSentence() {
        if (order.isEmpty()) return
        sentPos = (sentPos + 1) % order.size
        wordIdx = 0
        hintView.text = ""
        showCurrent()
    }

    private fun onShare() {
        val src = SwipeCollector.dataFile()
        if (src == null || !src.exists()) {
            hintView.text = "No data file yet"
            return
        }
        try {
            // The app's FileProvider only exposes cache/backup-and-restore, so share a copy from there.
            val dir = File(cacheDir, "backup-and-restore")
            dir.mkdirs()
            val copy = File(dir, src.name)
            src.copyTo(copy, true)
            val uri = FileProvider.getUriForFile(this, "$packageName.provider.file", copy)
            val send = Intent(Intent.ACTION_SEND)
            send.type = "text/plain"
            send.putExtra(Intent.EXTRA_STREAM, uri)
            send.putExtra(Intent.EXTRA_SUBJECT, src.name)
            send.clipData = ClipData.newRawUri(src.name, uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(Intent.createChooser(send, "Share swipe data"))
        } catch (e: Throwable) {
            hintView.text = "Sharing failed ($e). Copy the file by USB from: ${src.absolutePath}"
        }
    }

    private fun onSwitchKeyboard() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        } catch (e: Throwable) {
            hintView.text = "Could not open the keyboard picker: $e"
        }
    }

    // ------------------------------------------------------------------ ui

    private fun updateStatus() {
        var enabled = false
        var selected = false
        var layoutOk = false
        var layout = "?"
        try {
            enabled = InputMethodUtils.isFlorisboardEnabled(this)
            selected = InputMethodUtils.isFlorisboardSelected(this)
        } catch (e: Throwable) {
            // shown as not done
        }
        try {
            layout = subtypeManager().value.activeSubtype.layoutMap.characters.toString()
            layoutOk = layout.endsWith(":qwertz")
        } catch (e: Throwable) {
            // shown as not done
        }
        val sb = StringBuilder()
        if (enabled && selected && layoutOk && glideOn) {
            sb.append("Ready. Put your finger on the first letter of the highlighted word and glide from ")
            sb.append("letter to letter on the keyboard below without lifting. Lift at the last letter.")
        } else {
            sb.append("SETUP (tap the buttons below, top to bottom)\n")
            sb.append(if (enabled) "[done] " else "[TO DO] ").append("1. Enable this keyboard in Android\n")
            sb.append(if (selected) "[done] " else "[TO DO] ").append("2. Select this keyboard\n")
            sb.append(if (layoutOk) "[done] " else "[TO DO] ").append("3. German QWERTZ layout")
            if (!layoutOk) sb.append(" (now: ").append(layout.substringAfterLast(':')).append(")")
            sb.append("\n")
            sb.append(if (glideOn) "[done] " else "[TO DO] ").append("4. Glide typing switched on (automatic)")
        }
        sb.append("\nSentence ").append(sentPos + 1).append(" of ").append(order.size)
        sb.append("   |   this run: ").append(runCount)
        sb.append("   |   in file: ").append(SwipeCollector.totalSwipeCount())
        statusView.text = sb.toString()
        val f = SwipeCollector.dataFile()
        pathView.text = if (f != null) "Data file: ${f.absolutePath}" else ""
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun label(sizeSp: Float, color: Int): TextView {
        val t = TextView(this)
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        t.setTextColor(color)
        return t
    }

    private fun button(text: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.setAllCaps(false)
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        b.text = text
        b.setOnClickListener { onClick() }
        return b
    }

    private fun row(vararg views: View): LinearLayout {
        val r = LinearLayout(this)
        r.orientation = LinearLayout.HORIZONTAL
        for (v in views) {
            r.addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        return r
    }

    private fun buildUi(): View {
        val pad = dp(16)
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL

        statusView = label(13f, Color.DKGRAY)
        sentenceView = label(20f, Color.BLACK)
        sentenceView.setPadding(0, dp(14), 0, dp(6))
        targetView = label(34f, Color.rgb(13, 71, 161))
        targetView.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        targetView.gravity = Gravity.CENTER_HORIZONTAL
        targetView.setPadding(0, dp(6), 0, dp(6))
        hintView = label(13f, Color.rgb(183, 28, 28))
        pathView = label(11f, Color.GRAY)
        pathView.setTextIsSelectable(true)

        inputView = EditText(this)
        inputView.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        inputView.hint = "Swipe the word on the keyboard below"
        inputView.setTextColor(Color.BLACK)
        inputView.setHintTextColor(Color.GRAY)
        inputView.setSingleLine(true)

        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
        column.addView(statusView, LinearLayout.LayoutParams(match, wrap))
        column.addView(sentenceView, LinearLayout.LayoutParams(match, wrap))
        column.addView(targetView, LinearLayout.LayoutParams(match, wrap))
        column.addView(inputView, LinearLayout.LayoutParams(match, wrap))
        column.addView(hintView, LinearLayout.LayoutParams(match, wrap))
        column.addView(
            row(
                button("Skip word") { onSkipWord() },
                button("Redo last") { onRedoLast() },
                button("Next sentence") { onNextSentence() },
            ),
            LinearLayout.LayoutParams(match, wrap)
        )
        column.addView(
            row(
                button("1. Enable keyboard") { onEnableKeyboard() },
                button("2. Select keyboard") { onSwitchKeyboard() },
                button("3. German QWERTZ") { onUseGermanQwertz() },
            ),
            LinearLayout.LayoutParams(match, wrap)
        )
        column.addView(row(button("Share data file") { onShare() }), LinearLayout.LayoutParams(match, wrap))
        column.addView(pathView, LinearLayout.LayoutParams(match, wrap))

        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.WHITE)
        scroll.isFillViewport = true
        scroll.setPadding(pad, pad, pad, pad)
        scroll.addView(column, ViewGroup.LayoutParams(match, wrap))
        // Android 15+ draws apps edge to edge: keep the content clear of the system bars and the keyboard.
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(pad + i.left, pad + i.top, pad + i.right, pad + i.bottom)
            } else {
                v.setPadding(
                    pad + insets.systemWindowInsetLeft, pad + insets.systemWindowInsetTop,
                    pad + insets.systemWindowInsetRight, pad + insets.systemWindowInsetBottom,
                )
            }
            insets
        }
        return scroll
    }
}
