package me.haroldmartin.todos.sync

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TextMergeTest {
    private fun merges(start: String, mine: String, theirs: String, expected: String?) {
        assertEquals(expected, mergeText(start, mine, theirs), "$start | $mine | $theirs")
        assertEquals(expected, mergeText(start, theirs, mine), "$start | $theirs | $mine")
    }

    @Test fun independentChangesCombine() {
        merges("Milk", "Milk and eggs", "Buy Milk", "Buy Milk and eggs")
        merges("Call dentist", "Phone dentist", "Call doctor", "Phone doctor")
        merges("Buy milk", "Buy oat milk", "Get milk", "Get oat milk")
        merges("Buy milk", "Buy oat milk", "Buy tea", "Buy oat tea")
        merges("Call mom", "Call mom about dinner", "Call dad", "Call dad about dinner")
        merges("one two three four", "one three four", "one two three five", "one three five")
        merges("Bring cash\nBring ID", "Bring cash\nBring ID and keys", "Bring card\nBring ID",
            "Bring card\nBring ID and keys")
        merges("", "", "Mac notes", "Mac notes")
    }

    @Test fun identicalChangesCountOnce() {
        merges("Milk", "Milk and eggs", "Milk and eggs", "Milk and eggs")
        merges("Milk", "Buy Milk and eggs", "Buy Milk", "Buy Milk and eggs")
        merges("Call dentist today", "Call doctor today", "Please Call doctor today", "Please Call doctor today")
        merges("Buy milk now", "Buy milk", "Buy milk", "Buy milk")
    }

    @Test fun changesToTheSameWordsNeedAPerson() {
        merges("Call dentist", "Call doctor", "Call surgeon", null)
        // A blend of characters would combine these into a word that nobody wrote.
        merges("Call dentist", "Call dentists", "Call Dentist", null)
        merges("Call dentist today", "Call today", "Call doctor today", null)
        merges("", "From the phone", "From the Mac", null)
    }

    @Test fun ambiguousPositionsNeedAPerson() {
        merges("Milk", "Milk and eggs", "Milk today", null)
        merges("Buy milk", "Buy oat milk", "Buy fresh milk", null)
        merges("Milk", "Milk and eggs", "Milk Milk", null)
        // Either “a” could be the one that was deleted.
        merges("a a b", "a b", "x a b", null)
        // The words that the addition belongs to are gone.
        merges("Bring cash", "Bring cash and ID", "", null)
        merges("Bring cash", "Bring cash and ID", "Bring", null)
    }

    @Test fun emojiAndCombiningMarksStayWhole() {
        val family = "👩‍👩‍👧"
        merges("$family trip", "$family trip 🎒", "Plan $family trip", "Plan $family trip 🎒")
        merges("$family trip", "👩‍👩‍👦 trip", "👨‍👩‍👧 trip", null)
        merges("Wave 👋", "Wave 👋🏽", "Wave 👋🏿", null)
        merges("Wave 👋", "Wave 👋🏽", "Please Wave 👋", "Please Wave 👋🏽")
        merges("🇺🇸 visa", "🇺🇦 visa", "🇺🇸 visa form", "🇺🇦 visa form")
        merges("Cafe\u0301 menu", "Cafe\u0301 menu 𝄞", "Cafe\u0302 menu", "Cafe\u0302 menu 𝄞")
        merges("don’t forget", "don’t forget 1️⃣", "do forget", "do forget 1️⃣")
    }

    @Test fun combinedTextKeepsEveryAdditionOnce() {
        val random = Random(7)
        fun edit(words: List<String>, tag: String): List<String> = words.flatMapIndexed { index, word ->
            when (random.nextInt(8)) {
                0 -> emptyList()
                1 -> listOf("$tag$index")
                2 -> listOf("$tag$index", word)
                else -> listOf(word)
            }
        }
        var combined = 0
        repeat(5_000) {
            // Repeated words make the positions ambiguous.
            val start = List(random.nextInt(1, 8)) { "abcdef"[random.nextInt(6)].toString() }
            val mine = edit(start, "m")
            val theirs = edit(start, "t")
            fun text(words: List<String>) = words.joinToString(" ")
            val merged = mergeText(text(start), text(mine), text(theirs))
            assertEquals(merged, mergeText(text(start), text(theirs), text(mine)))
            if (merged == null) return@repeat
            combined++
            val added = (mine + theirs).filter { it.length > 1 }.sorted()
            assertEquals(added, merged.split(" ").filter { it.length > 1 }.sorted(),
                "${text(start)} | ${text(mine)} | ${text(theirs)}")
        }
        check(combined > 500) { "Only $combined samples combined" }
    }

    @Test fun veryLongRewritesStillCompareAsOneChange() {
        val start = List(3_000) { "s$it" }.joinToString(" ")
        val mine = List(3_000) { "m$it" }.joinToString(" ")
        assertNull(mergeText(start, mine, start.replace("s1500 ", "")))
        assertEquals("Mac: $mine", mergeText(start, mine, "Mac: $start"))
    }

    @Test fun sharedEdgesCannotClaimTheSameWordTwice() {
        merges("Milk", "Buy fresh Milk fresh bread", "Buy fresh bread", null)
        merges("Milk", "Buy Milk today", "Buy bread today", "Buy bread today")
    }

    @Test fun sentenceEndingsFollowAnExpandedPhrase() {
        merges("Pack lunch", "Pack lunch.", "Pack a sandwich", "Pack a sandwich.")
        merges("Pack lunch", "Pack lunch.", "Pack a sandwich.", "Pack a sandwich.")
        merges("Pack lunch", "Pack lunch.", "Pack a sandwich?", null)
    }

    @Test fun replacementsCanContainTheSameAdditionOrACompetingOne() {
        merges("Buy milk", "Buy milk today", "Buy bread today", "Buy bread today")
        merges("Milk", "Buy Milk", "Buy bread", "Buy bread")
        merges("Buy milk", "Buy oat milk", "Buy oat bread", "Buy oat bread")
        merges("Milk", "Get bread", "Buy Milk", null)
        merges("Call Mom", "Call Mom tomorrow", "Call Dad today", null)
        merges("Pay rent", "Pay rent on Friday", "Pay bills on Monday", null)
        merges("Call Mom", "Call Mom 👩‍👧", "Call Dad 👩‍👧", "Call Dad 👩‍👧")
        merges("Call Mom", "Call Mom now", "Call Dad", "Call Dad now")
        val random = Random(41)
        repeat(250) {
            val suffix = List(random.nextInt(1, 5)) { listOf("now", "then", "later").random(random) }.joinToString(" ")
            merges("Milk", "Milk $suffix", "Bread $suffix", "Bread $suffix")
            merges("Milk", "$suffix Milk", "$suffix Bread", "$suffix Bread")
        }
    }
}
