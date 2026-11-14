package com.example.touchgrass.features.reading.quiz

import kotlin.random.Random

/**
 * Offline fill-in-the-blank quiz built straight from OCR'd page text: blank a
 * meaningful word in a sentence, mix it with words from elsewhere on the page.
 * Instant and needs no network — the fallback when the AI is slow or unreachable.
 */
object LocalQuizGenerator {
    const val BLANK = "_____"

    private const val OPTION_COUNT = 4
    private const val MIN_WORD_LEN = 5
    private const val MIN_SENTENCE_LEN = 30
    private const val MAX_SENTENCE_LEN = 240
    private const val MAX_LEN_DIFF = 3

    private val SENTENCE_SPLIT = Regex("(?<=[.!?])\\s+")
    private val WORD = Regex("[A-Za-z][A-Za-z'-]*[A-Za-z]")
    private val STOPWORDS = setOf(
        "about", "above", "after", "again", "against", "among", "because", "before", "being",
        "below", "between", "could", "during", "every", "first", "might", "never", "other",
        "should", "since", "their", "there", "these", "those", "through", "under", "until",
        "where", "which", "while", "would", "always", "around", "later", "often", "still"
    )

    /** @throws QuizGenerationException when the text is too thin for [count] questions. */
    fun generate(text: String, count: Int, random: Random = Random.Default): List<QuizQuestion> {
        val clean = text.replace(Regex("\\s+"), " ").trim()
        val sentences = clean.split(SENTENCE_SPLIT)
            .filter { it.length in MIN_SENTENCE_LEN..MAX_SENTENCE_LEN }
        val names = properNouns(clean)
        val pool = WORD.findAll(clean).map { it.value }.filter(::isKeyword)
            .distinctBy { it.lowercase() }.toList()
        val used = mutableSetOf<String>() // wrong options already shown in this quiz

        val questions = sentences.shuffled(random)
            .asSequence()
            .mapNotNull { question(it, pool, names, used, random) }
            .take(count)
            .toList()
        if (questions.size < count) {
            throw QuizGenerationException("Not enough readable text on these pages for a quiz.")
        }
        return questions
    }

    // "flower-they" / "dead-an": OCR joins words across a line break — never a real option.
    private fun isKeyword(word: String) =
        word.length >= MIN_WORD_LEN && word.lowercase() !in STOPWORDS && '-' !in word && '\'' !in word

    private fun question(
        sentence: String,
        pool: List<String>,
        names: Set<String>,
        used: MutableSet<String>,
        random: Random
    ): QuizQuestion? {
        val inSentence = WORD.findAll(sentence).map { it.value }.filter(::isKeyword).toList()
        if (inSentence.isEmpty()) return null
        val sentenceWords = inSentence.map { it.lowercase() }.toSet()
        // Longer words carry more meaning; common words before names (a name blank is
        // trivia, and names make poor wrong options for everything else).
        val candidates = inSentence
            .sortedWith(compareBy<String> { it.lowercase() in names }.thenByDescending { it.length })
            .take(4)
            .shuffled(random)
        for (answer in candidates) {
            val distractors = distractorsFor(answer, pool, sentenceWords, names, used, random) ?: continue
            used += distractors.map { it.lowercase() }
            val options = (distractors + answer).shuffled(random)
            val blanked = sentence.replaceFirst(Regex("\\b${Regex.escape(answer)}\\b"), BLANK)
            return QuizQuestion(
                question = "Fill in the blank: \"$blanked\"",
                options = options,
                correctIndex = options.indexOf(answer)
            )
        }
        return null
    }

    /**
     * Three wrong options that could plausibly fill the blank: same kind of word (a name
     * for a name, never for a common word), same word form ("-ness" for "-ness", "-ed" for
     * "-ed") whenever the answer has one, similar length, not used earlier in the quiz.
     * Null when the page can't supply that — the caller tries another word.
     */
    private fun distractorsFor(
        answer: String,
        pool: List<String>,
        sentenceWords: Set<String>,
        names: Set<String>,
        used: Set<String>,
        random: Random
    ): List<String>? {
        val isName = answer.lowercase() in names
        val form = wordForm(answer)
        val eligible = pool.filter {
            val w = it.lowercase()
            w !in sentenceWords && w !in used && (w in names) == isName &&
                kotlin.math.abs(it.length - answer.length) <= MAX_LEN_DIFF
        }
        val sameForm = eligible.filter { wordForm(it) == form }
        // A recognisable form must be matched; plain words may fall back to any form.
        val source = if (form != null || sameForm.size >= OPTION_COUNT - 1) sameForm else eligible
        val picked = source
            .map { it to kotlin.math.abs(it.length - answer.length) + random.nextDouble() } // keys drawn once
            .sortedBy { it.second }
            .map { matchCase(it.first, answer) }
            .distinctBy { it.lowercase() }
            .take(OPTION_COUNT - 1)
        return picked.takeIf { it.size == OPTION_COUNT - 1 }
    }

    private val FORMS = listOf("tion", "sion", "ness", "ment", "ity", "ous", "ful", "less", "able", "ible", "ing", "ed", "ly")

    /** The word's grammatical ending, or null for a plain word. */
    private fun wordForm(word: String): String? = FORMS.firstOrNull { word.lowercase().endsWith(it) }

    /** Words that only ever appear capitalized, at least once mid-sentence: names and places. */
    private fun properNouns(text: String): Set<String> {
        val capitalizedMid = mutableSetOf<String>()
        val seenLower = mutableSetOf<String>()
        WORD.findAll(text).forEach { m ->
            val w = m.value
            if (w.first().isLowerCase()) {
                seenLower += w.lowercase()
            } else {
                val before = text.substring(0, m.range.first).trimEnd()
                if (before.isNotEmpty() && before.last() !in ".!?\"") capitalizedMid += w.lowercase()
            }
        }
        return capitalizedMid - seenLower
    }

    /** Give distractors the answer's capitalization so case doesn't give it away. */
    private fun matchCase(word: String, like: String): String =
        if (like.first().isUpperCase()) word.replaceFirstChar { it.uppercase() }
        else word.lowercase()
}
