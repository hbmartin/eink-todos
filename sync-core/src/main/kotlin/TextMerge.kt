package me.haroldmartin.todos.sync

// A word keeps its marks and joiners. Everything else goes by grapheme, so no edit can split an emoji.
private val units = Regex("""[\p{L}\p{M}\p{N}\u200C\u200D]+(?:['’][\p{L}\p{M}\p{N}]+)*|\X""")

private val sentenceEndings = setOf(".", "!", "?", "。", "！", "？")

// Beyond this many comparisons, treat the whole changed passage as one edit.
private const val MAX_COMPARISONS = 1_000_000L

/**
 * Combine two edits of [start], or return null when a person has to choose. The unit of change is a
 * word, so two different rewrites of one word never blend into a third.
 */
fun mergeText(start: String, mine: String, theirs: String): String? {
    if (mine == theirs || theirs == start) return mine
    if (mine == start) return theirs
    fun words(text: String) = units.findAll(text).map { it.value }.toList()
    val base = words(start)
    val local = changes(base, words(mine))
    val remote = changes(base, words(theirs)) - local.toSet()
    val edges = SharedEdges()
    for (left in local) for (right in remote) {
        if (!left.isIndependentOf(right)) return null
        if (!edges.check(left, right) || !edges.check(right, left)) return null
    }
    var copied = 0
    return buildString {
        for (change in (local + remote - edges.included).sortedWith(compareBy({ it.from }, { it.end }))) {
            base.subList(copied, change.from).forEach(::append)
            change.text.forEach(::append)
            copied = change.end
        }
        base.subList(copied, base.size).forEach(::append)
    }
}

private class SharedEdges {
    val included = mutableSetOf<TextChange>()
    private val claimed = mutableMapOf<TextChange, Int>()

    // "milk" -> "bread today" is one replacement. A concurrent " today"
    // is already there. A different suffix has no agreed order. An ordinary
    // one-word substitution ("milk" -> "bread") still combines with additions.
    fun check(insertion: TextChange, replacement: TextChange): Boolean = with(insertion) {
        if (!isInsertion || replacement.isInsertion || replacement.text.size <= replacement.removed) return true
        val matches = when {
            from == replacement.end -> {
                // A sentence ending still belongs after a phrase that replaced one word.
                // Competing punctuation needs a choice, just like competing words.
                if (text.singleOrNull() in sentenceEndings &&
                    replacement.text.last().last().isLetterOrDigit()
                ) return true
                replacement.text.takeLast(text.size) == text
            }
            from + slack == replacement.from -> {
                // An insertion normalized across a space must be compared in
                // the orientation it has at the rightmost equivalent position.
                val rotation = slack % text.size
                replacement.text.take(text.size) == text.drop(rotation) + text.take(rotation)
            }
            else -> return true
        }
        // A prefix and suffix cannot both claim the same word. Leave at
        // least one token for the replacement itself or ask for a choice.
        val total = (claimed[replacement] ?: 0) + text.size
        if (!matches || total >= replacement.text.size) return false
        claimed[replacement] = total
        included.add(insertion)
        true
    }
}

/**
 * Replaces [removed] words with [text]. Adding “oat ” before “milk” or “ oat” after “Buy” gives the
 * same result, so the change can start anywhere in [from]..[from] + [slack].
 */
private data class TextChange(val from: Int, val removed: Int, val text: List<String>, val slack: Int) {
    val end get() = from + removed
    val isInsertion get() = removed == 0

    fun isIndependentOf(other: TextChange) = isBefore(other) || other.isBefore(this)

    private fun isBefore(other: TextChange): Boolean {
        // Two insertions at one point have no natural order.
        val gap = other.from - (end + slack)
        if (gap < 0 || (gap == 0 && isInsertion && other.isInsertion)) return false
        // An addition loses its place when the words it touches are deleted.
        val isAttached = other.from + other.slack == end
        val isDetached = (isInsertion && other.text.isEmpty()) || (other.isInsertion && text.isEmpty())
        return !(isAttached && isDetached)
    }
}

private fun changes(base: List<String>, next: List<String>): List<TextChange> {
    val limit = minOf(base.size, next.size)
    val prefix = (0 until limit).firstOrNull { base[it] != next[it] } ?: limit
    val suffix = (0 until limit - prefix).firstOrNull { base[base.lastIndex - it] != next[next.lastIndex - it] }
        ?: (limit - prefix)
    val rows = base.size - prefix - suffix
    val columns = next.size - prefix - suffix
    if (rows.toLong() * columns > MAX_COMPARISONS) {
        return listOf(TextChange(prefix, rows, next.subList(prefix, prefix + columns), 0))
    }
    // The longest common subsequence of the words that follow each position.
    val common = Array(rows + 1) { IntArray(columns + 1) }
    for (row in rows - 1 downTo 0) for (column in columns - 1 downTo 0) {
        common[row][column] = if (base[prefix + row] == next[prefix + column]) common[row + 1][column + 1] + 1
        else maxOf(common[row + 1][column], common[row][column + 1])
    }
    val found = mutableListOf<TextChange>()
    var row = 0
    var column = 0
    while (row < rows || column < columns) {
        val from = row
        val added = column
        while (row < rows || column < columns) {
            if (row < rows && column < columns && base[prefix + row] == next[prefix + column]) break
            if (column == columns || (row < rows && common[row + 1][column] >= common[row][column + 1])) row++ else column++
        }
        if (row > from || column > added) {
            found.add(TextChange(prefix + from, row - from, next.subList(prefix + added, prefix + column), 0))
        } else {
            row++
            column++
        }
    }
    return found.mapIndexed { index, change ->
        val earliest = found.getOrNull(index - 1)?.end ?: 0
        val latest = found.getOrNull(index + 1)?.from ?: base.size
        change.slide(base, earliest, latest)
    }
}

// Move a pure insertion or deletion to its first equivalent position and record how far it can go.
private fun TextChange.slide(base: List<String>, earliest: Int, latest: Int): TextChange {
    val moving = when {
        removed == 0 -> text
        text.isEmpty() -> base.subList(from, end)
        else -> return this
    }
    // Repeating the moved words back or forth over the base must reproduce the base.
    var back = 0
    while (from - back > earliest && base[from - back - 1] == moving[(moving.size - 1 - back).mod(moving.size)]) back++
    var ahead = 0
    while (end + ahead < latest && base[end + ahead] == moving[ahead.mod(moving.size)]) ahead++
    val turned = List(moving.size) { moving[(it - back).mod(moving.size)] }
    return copy(from = from - back, text = if (removed == 0) turned else text, slack = back + ahead)
}
