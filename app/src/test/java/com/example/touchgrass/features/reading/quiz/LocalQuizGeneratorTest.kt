package com.example.touchgrass.features.reading.quiz

import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class LocalQuizGeneratorTest {

    private val page = """
        The lighthouse keeper climbed the spiral staircase every evening before sunset.
        His daughter Margaret polished the enormous brass lantern until it gleamed brightly.
        During the winter storms, fishermen depended on the beacon to avoid the jagged rocks.
        One night the generator failed, and Margaret lit seventeen candles around the lens.
        By morning the harbor master arrived with a replacement engine from the mainland.
        The villagers later named their schooner after the brave young woman.
    """.trimIndent()

    @Test
    fun `builds the requested number of questions from page text`() {
        val quiz = LocalQuizGenerator.generate(page, 3, Random(1))
        assertEquals(3, quiz.size)
    }

    @Test
    fun `each question blanks a word from the text and offers it among four options`() {
        LocalQuizGenerator.generate(page, 3, Random(2)).forEach { q ->
            assertTrue(q.question.contains(LocalQuizGenerator.BLANK))
            assertEquals(4, q.options.size)
            assertEquals(4, q.options.toSet().size)
            val answer = q.options[q.correctIndex]
            val filled = q.question.substringAfter("\"").substringBeforeLast("\"")
                .replace(LocalQuizGenerator.BLANK, answer)
            assertTrue("'$filled' should appear in the page", page.replace("\n", " ").contains(filled))
        }
    }

    @Test
    fun `questions come from different sentences`() {
        val quiz = LocalQuizGenerator.generate(page, 3, Random(3))
        assertEquals(3, quiz.map { it.question }.toSet().size)
    }

    @Test
    fun `correct answer position varies`() {
        val positions = (1..20).flatMap { seed ->
            LocalQuizGenerator.generate(page, 3, Random(seed)).map { it.correctIndex }
        }.toSet()
        assertTrue(positions.size > 1)
    }

    @Test
    fun `distractors are never the answer itself in another case`() {
        LocalQuizGenerator.generate(page, 3, Random(4)).forEach { q ->
            val answer = q.options[q.correctIndex].lowercase()
            q.options.filterIndexed { i, _ -> i != q.correctIndex }
                .forEach { assertNotEquals(answer, it.lowercase()) }
        }
    }

    /** Text like a real book page: names, OCR line-break joins ("flower-they"), mixed word forms. */
    private val bookPage = """
        Joseph Duveen once controlled the art market of London and Paris with remarkable shrewdness.
        To prevent this you need to starve the other person of your presence, and it will work.
        Buyers wanted paintings, and the dealers wanted buyers, but Joseph wanted control over both.
        During the tulipomania everyone traded bulbs, flower-they called it madness, with real eagerness.
        People admired his patience, his boldness and his calmness when rivals panicked and complained.
        The collectors hesitated, wondered, and finally purchased whatever the master recommended to them.
        His absence created mystery, and that mystery increased the respect people showed toward him.
    """.trimIndent()

    @Test
    fun `distractors are never names or OCR line-break joins for a common-word blank`() {
        val names = setOf("joseph", "duveen", "london", "paris")
        (1..40).forEach { seed ->
            LocalQuizGenerator.generate(bookPage, 3, Random(seed)).forEach { q ->
                val answer = q.options[q.correctIndex]
                q.options.forEach { assertFalse("hyphen join '$it' (seed $seed)", '-' in it) }
                if (answer.first().isLowerCase()) {
                    q.options.forEach { assertFalse("name '$it' for '$answer' (seed $seed)", it.lowercase() in names) }
                }
            }
        }
    }

    @Test
    fun `a wrong option is never reused across questions in one quiz`() {
        (1..40).forEach { seed ->
            val wrong = LocalQuizGenerator.generate(bookPage, 3, Random(seed))
                .flatMap { q -> q.options.filterIndexed { i, _ -> i != q.correctIndex }.map { it.lowercase() } }
            assertEquals("seed $seed reused $wrong", wrong.size, wrong.toSet().size)
        }
    }

    @Test
    fun `wrong options share the answer's word form when the page has enough of them`() {
        // -ness nouns and -ed verbs are plentiful here: a "-ness" blank shouldn't offer verbs.
        (1..40).forEach { seed ->
            LocalQuizGenerator.generate(bookPage, 3, Random(seed)).forEach { q ->
                val answer = q.options[q.correctIndex].lowercase()
                if (answer.endsWith("ness") || answer.endsWith("ed")) {
                    val suffix = if (answer.endsWith("ness")) "ness" else "ed"
                    q.options.forEach { assertTrue("'$it' vs '$answer' (seed $seed)", it.lowercase().endsWith(suffix)) }
                }
            }
        }
    }

    @Test(expected = QuizGenerationException::class)
    fun `too little text throws`() {
        LocalQuizGenerator.generate("Short page. Nothing here.", 3, Random(5))
    }
}
