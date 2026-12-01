package dev.patrickgold.florisboard.ime.swipeneural

import java.io.File

/**
 * The model files are not in git (they come from a release, see tools/install_assets.sh in the research
 * repository). Tests that need them pass without checking anything when they are missing, and say so.
 */
internal fun modelFilesPresent(): Boolean {
    val needed = listOf(
        "src/german/assets/swipe_neural/encoder.onnx",
        "src/german/assets/swipe_neural/lm.onnx",
        "src/german/assets/swipe_neural/lexicon.bin",
        "src/german/assets/swipe_neural/tokenizer.txt",
        "src/test/resources/swipe_neural/golden.json",
    )
    val missing = needed.filter { !File(it).exists() }
    if (missing.isNotEmpty()) println("SKIPPED: model files missing ($missing); install them first")
    return missing.isEmpty()
}
