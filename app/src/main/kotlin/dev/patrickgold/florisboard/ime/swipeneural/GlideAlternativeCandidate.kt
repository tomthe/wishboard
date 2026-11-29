/*
 * Part of the swipe decoder prototype, not of upstream FlorisBoard.
 */

package dev.patrickgold.florisboard.ime.swipeneural

import androidx.compose.ui.graphics.vector.ImageVector
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider

/**
 * Another word the swipe decoder considered. Tapping it replaces [replaces], the word that is
 * currently in the text for this swipe. [all] is every word of that swipe, so the previous
 * choice can be offered again after a swap. [swipeId] is the usage-log record of that swipe (-1: none).
 */
data class GlideAlternativeCandidate(
    override val text: CharSequence,
    val replaces: String,
    val all: List<String>,
    val swipeId: Long = -1L,
) : SuggestionCandidate {
    override val secondaryText: CharSequence? = null
    override val confidence: Double = 1.0
    override val isEligibleForAutoCommit: Boolean = false
    override val isEligibleForUserRemoval: Boolean = false
    override val icon: ImageVector? = null
    override val sourceProvider: SuggestionProvider? = null

    companion object {
        fun listFor(inText: String, all: List<String>, swipeId: Long = -1L): List<GlideAlternativeCandidate> {
            return all.filter { it != inText }.map { GlideAlternativeCandidate(it, inText, all, swipeId) }
        }
    }
}
