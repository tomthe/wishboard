/*
 * Copyright (C) 2025 The FlorisBoard Contributors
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

package dev.patrickgold.florisboard.ime.text.gestures

import android.content.Context
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.ime.swipecollect.SwipeCollector
import dev.patrickgold.florisboard.ime.swipecollect.UsageLog
import dev.patrickgold.florisboard.ime.swipeneural.Candidate
import dev.patrickgold.florisboard.ime.swipeneural.GlideAlternativeCandidate
import dev.patrickgold.florisboard.ime.swipeneural.NeuralGlide
import dev.patrickgold.florisboard.ime.text.keyboard.TextKey
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.florisboard.subtypeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.florisboard.lib.kotlin.collectLatestIn
import kotlin.math.min

/**
 * Handles the [GlideTypingClassifier]. Basically responsible for linking [GlideTypingGesture.Detector]
 * with [GlideTypingClassifier].
 */
class GlideTypingManager(context: Context) : GlideTypingGesture.Listener {
    companion object {
        private const val MAX_SUGGESTION_COUNT = 8
        private const val LOGGED_CANDIDATES = 10
    }

    private val prefs by FlorisPreferenceStore
    private val keyboardManager by context.keyboardManager()
    private val nlpManager by context.nlpManager()
    private val subtypeManager by context.subtypeManager()
    private val editorInstance by context.editorInstance()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var glideTypingClassifier = StatisticalGlideTypingClassifier(context)
    private var lastTime = System.currentTimeMillis()

    // [swipe-neural] one decode at a time, in the order the glides were made, so words are committed in order
    private val neuralDispatcher = Dispatchers.Default.limitedParallelism(1)

    init {
        NeuralGlide.ensureLoaded(context)
        UsageLog.init(context)
        // [swipe-neural] thread settings changed in the settings: rebuild the model sessions
        prefs.glide.neuralLmThreads.asFlow().collectLatestIn(scope) { NeuralGlide.onThreadSettingsChanged() }
        prefs.glide.neuralEncoderThreads.asFlow().collectLatestIn(scope) { NeuralGlide.onThreadSettingsChanged() }
        prefs.glide.neuralThreadSpinning.asFlow().collectLatestIn(scope) { NeuralGlide.onThreadSettingsChanged() }
    }

    override fun onGlideComplete(data: GlideTypingGesture.Detector.PointerData) {
        if (SwipeCollector.isActive) {
            // [swipe-collect] the collector stores the gesture itself from the raw touch events; commit nothing
            glideTypingClassifier.clear()
            return
        }
        val neuralGesture = NeuralGlide.takeGestureIfUsable()
        if (neuralGesture != null) {
            // [swipe-neural] decode with our model; if that fails for any reason, FlorisBoard's own classifier takes over
            scope.launch(neuralDispatcher) {
                val textBefore = try {
                    withContext(Dispatchers.Main) { editorInstance.activeContent.textBeforeSelection.takeLast(300) }
                } catch (e: Throwable) {
                    ""
                }
                // [swipe-collect] decode a few more than the bar shows, for the usage log
                val cands = NeuralGlide.decode(neuralGesture, textBefore, LOGGED_CANDIDATES)
                val words = cands?.take(MAX_SUGGESTION_COUNT)?.map { it.word }
                // a compound swiped in two goes: offer the joined form ("Flaschen" + "pfand")
                // (the decoder already scored the swiped word after this text: reuse that score)
                val join = cands?.let { NeuralGlide.joinedForm(textBefore, it.first().word, it.first().lm) }
                withContext(Dispatchers.Main) {
                    if (words == null) {
                        logSwipe(neuralGesture, textBefore, null, null, null)
                        updateSuggestionsAsync(MAX_SUGGESTION_COUNT, true) {
                            glideTypingClassifier.clear()
                        }
                    } else {
                        try {
                            // commitGesture only changes case when shift or caps lock is active, so our capitalisation survives
                            val inText = keyboardManager.fixCase(words.first())
                            nlpManager.noteGlideCommit(inText) // [swipe-neural] no word completion for it
                            keyboardManager.commitGesture(words.first())
                            val swipeId = logSwipe(neuralGesture, textBefore, cands, inText, join)
                            // the other candidates go to the bar above the keys; tapping one replaces the word
                            val all = (listOf(inText) + words.drop(1)).distinct()
                            if (join != null) {
                                // the alternatives then cover both words, so the joined form can replace them,
                                // and tapping "Flaschen pfand" afterwards splits the word again. If the text does
                                // not end in exactly these two words, replacing fails safely and the bar drops them.
                                val prev = join.first
                                val span = "$prev $inText"
                                val joined = join.second
                                val spanAll = (listOf(span, joined) + all.drop(1).map { "$prev $it" }).distinct()
                                nlpManager.suggestGlideAlternatives(span, GlideAlternativeCandidate.listFor(span, spanAll, swipeId))
                            } else {
                                nlpManager.suggestGlideAlternatives(inText, GlideAlternativeCandidate.listFor(inText, all, swipeId))
                            }
                        } catch (e: Throwable) {
                            // never take the keyboard down because of the prototype
                        }
                        glideTypingClassifier.clear()
                    }
                }
            }
            return
        }
        updateSuggestionsAsync(MAX_SUGGESTION_COUNT, true) {
            glideTypingClassifier.clear()
        }
    }

    /** [swipe-collect] Usage log entry for a decoded swipe (no-op unless the user enabled the log). Main thread. */
    private fun logSwipe(
        gesture: NeuralGlide.Gesture,
        textBefore: String,
        cands: List<Candidate>?,
        committed: String?,
        join: Pair<String, String>?,
    ): Long {
        return try {
            UsageLog.recordSwipe(
                gesture.points, gesture.maxPointers, gesture.layout, textBefore, cands, committed, join, NeuralGlide.modelId,
            )
        } catch (e: Throwable) {
            -1L
        }
    }

    override fun onGlideCancelled() {
        glideTypingClassifier.clear()
    }

    override fun onGlideAddPoint(point: GlideTypingGesture.Detector.Position) {
        val normalized = GlideTypingGesture.Detector.Position(point.x, point.y)

        this.glideTypingClassifier.addGesturePoint(normalized)

        if (SwipeCollector.isActive) {
            // [swipe-collect] no word preview while recording, it would influence how the user swipes
            return
        }

        if (NeuralGlide.isReady) {
            // [swipe-neural] the stock classifier's preview would show different words than we commit
            return
        }

        val time = System.currentTimeMillis()
        if (prefs.glide.showPreview.get() && time - lastTime > prefs.glide.previewRefreshDelay.get()) {
            updateSuggestionsAsync(1, false) {}
            lastTime = time
        }
    }

    /**
     * Change the layout of the internal gesture classifier
     */
    fun setLayout(keys: List<TextKey>) {
        if (keys.isNotEmpty()) {
            glideTypingClassifier.setLayout(keys, subtypeManager.activeSubtype)
        }
    }

    /**
     * Asks gesture classifier for suggestions and then passes that on to the smartbar.
     * Also commits the most confident suggestion if [commit] is set. All happens on an async executor.
     * NB: only fetches [MAX_SUGGESTION_COUNT] suggestions.
     *
     * @param callback Called when this function completes. Takes a boolean, which indicates if suggestions
     * were successfully set.
     */
    private fun updateSuggestionsAsync(maxSuggestionsToShow: Int, commit: Boolean, callback: (Boolean) -> Unit) {
        if (!glideTypingClassifier.ready) {
            callback.invoke(false)
            return
        }

        scope.launch(Dispatchers.Default) {
            val suggestions = glideTypingClassifier.getSuggestions(MAX_SUGGESTION_COUNT, true)

            withContext(Dispatchers.Main) {
                val suggestionList = buildList {
                    suggestions.subList(
                        1.coerceAtMost(min(commit.compareTo(false), suggestions.size)),
                        maxSuggestionsToShow.coerceAtMost(suggestions.size)
                    ).map { keyboardManager.fixCase(it) }.forEach {
                        add(WordSuggestionCandidate(it, confidence = 1.0))
                    }
                }

                nlpManager.suggestDirectly(suggestionList)
                if (commit && suggestions.isNotEmpty()) {
                    keyboardManager.commitGesture(suggestions.first())
                }
                callback.invoke(true)
            }
        }
    }
}
