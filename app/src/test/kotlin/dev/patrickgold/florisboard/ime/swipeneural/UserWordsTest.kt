package dev.patrickgold.florisboard.ime.swipeneural

import java.io.File
import kotlin.math.ln
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** User words (user dictionary, words picked from the bar): extra trie and score bonus. No models needed. */
class UserWordsTest {
    private val tokenizer: BpeTokenizer by lazy {
        BpeTokenizer.load(File("src/german/assets/swipe_neural/tokenizer.txt").readText(Charsets.UTF_8))
    }

    /** An "encoder" that is sure about one key sequence, 3 frames per key. */
    private class FakeEncoder(var seq: IntArray) : EncoderModel {
        override fun run(xy: FloatArray, frames: Int, aspect: Float): FloatArray {
            val out = FloatArray(frames * 27) { ln(0.1 / 26).toFloat() }
            for (t in 0 until frames) out[t * 27 + seq[minOf(t / 3, seq.size - 1)]] = ln(0.9).toFloat()
            return out
        }
    }

    private class FlatLm : LanguageModel {
        override val maxTokens = 64
        override fun scoreWords(context: IntArray, words: List<IntArray>) = DoubleArray(words.size) { -3.0 }
    }

    private fun decode(d: SwipeDecoder, word: String): List<Candidate> {
        val seq = KeyFold.keySequence(word, "qwertz")!!
        val frames = seq.size * 3
        enc.seq = seq
        return d.decode(FloatArray(frames * 2), 2f, intArrayOf(0)).candidates
    }

    private val enc = FakeEncoder(intArrayOf(1))

    private fun make(lex: LexiconTrie) =
        SwipeDecoder(enc, FlatLm(), lex, tokenizer)

    @Test
    fun smallTrieFindsItsWords() {
        val trie = LexiconTrie.fromWords(listOf("Haus" to -8f, "Hand" to -9f, "schön" to -7f))
        assertNotNull(trie)
        assertTrue(trie.containsWord("Haus"))
        assertTrue(trie.containsWord("schön"))
        assertTrue(!trie.containsWord("schon"))
        assertNull(LexiconTrie.fromWords(listOf("123" to 0f)))
    }

    @Test
    fun userWordMissingFromTheListIsFound() {
        if (!modelFilesPresent()) return
        val lex = LexiconTrie.fromWords(listOf("Haus" to -8f, "Boot" to -9f))!!
        val d = make(lex)
        assertTrue(decode(d, "Hausboot").none { it.word == "Hausboot" })
        d.userWords = d.buildUserWords(listOf("Hausboot" to 128))
        assertEquals("Hausboot", decode(d, "Hausboot").first().word)
    }

    @Test
    fun completionFindsFrequentWordsAndUmlauts() {
        if (!modelFilesPresent()) return
        val lex = LexiconTrie.fromWords(
            listOf("schon" to -5f, "schön" to -7f, "Schule" to -6f, "Schiff" to -9f, "Schifffahrt" to -11f, "Haus" to -4f)
        )!!
        val d = make(lex)
        val byFreq = d.complete("sch", "", 3, useLm = false)
        assertEquals(listOf("schon", "Schule", "schön"), byFreq)
        assertEquals(listOf("schön"), d.complete("schö", "", 5, useLm = false))     // typed umlaut must match
        assertTrue("schön" in d.complete("scho", "", 5, useLm = false))            // untyped umlaut is offered
        assertEquals(listOf("Schiff", "Schifffahrt"), d.complete("schiff", "", 5, useLm = false))
        assertEquals(listOf("Schon", "Schule", "Schön"), d.complete("Sch", "", 3, useLm = false))
        assertEquals(listOf("HAUS"), d.complete("HA", "", 3, useLm = false))
        assertTrue(d.complete("xq", "", 3).isEmpty())
        assertTrue(d.complete("sch", "Ich gehe zur", 3).size == 3)                 // with the (flat) language model
    }

    @Test
    fun completionOffersUserWords() {
        if (!modelFilesPresent()) return
        val lex = LexiconTrie.fromWords(listOf("Haus" to -4f, "Hausaufgabe" to -8f))!!
        val d = make(lex)
        d.userWords = d.buildUserWords(listOf("Hausboot" to 255))
        assertTrue("Hausboot" in d.complete("hausb", "", 3, useLm = false))
    }

    @Test
    fun bonusBreaksATieBetweenWordsOnTheSameKeys() {
        if (!modelFilesPresent()) return
        val lex = LexiconTrie.fromWords(listOf("schon" to -5f, "schön" to -7f))!!
        val d = make(lex)
        val plain = decode(d, "schon")
        val a = plain.first { it.word == "schon" }
        val b = plain.first { it.word == "schön" }
        assertEquals(a.score, b.score, 1e-9)
        d.userWords = d.buildUserWords(listOf("schön" to 255))
        assertEquals("schön", decode(d, "schon").first().word)
    }
}
