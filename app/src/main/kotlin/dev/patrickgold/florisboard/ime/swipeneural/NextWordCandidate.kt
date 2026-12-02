/*
 * Part of the swipe decoder prototype, not of upstream FlorisBoard.
 */

package dev.patrickgold.florisboard.ime.swipeneural

import androidx.compose.ui.graphics.vector.ImageVector
import dev.patrickgold.florisboard.ime.nlp.SuggestionCandidate
import dev.patrickgold.florisboard.ime.nlp.SuggestionProvider

/**
 * A word the language model expects next, offered while no word is being typed. A class of its own
 * because tapping it must not teach the user dictionary: the model proposed the word, the user did not
 * correct anything, and common words would collect a bonus that distorts swipe decoding.
 */
data class NextWordCandidate(
    override val text: CharSequence,
    override val sourceProvider: SuggestionProvider? = null,
) : SuggestionCandidate {
    override val secondaryText: CharSequence? = null
    override val confidence: Double = 0.5
    override val isEligibleForAutoCommit: Boolean = false
    override val isEligibleForUserRemoval: Boolean = false
    override val icon: ImageVector? = null
}
