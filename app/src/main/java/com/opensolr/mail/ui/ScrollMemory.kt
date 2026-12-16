package com.opensolr.mail.ui

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import com.opensolr.mail.data.AppPrefs
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce

/**
 * A list that comes back exactly where it was left, across screens and app restarts. The saved
 * position is applied once the rows are there ([ready]); nothing is written back before that, so
 * an empty first frame can never overwrite it with the top.
 */
@Composable
fun rememberListMemory(prefs: AppPrefs, key: String, ready: Boolean): LazyListState =
    rememberListMemory(key, ready, { prefs.scrollOf(key) }, { i, o -> prefs.saveScroll(key, i, o) })

/**
 * [rememberListMemory] that comes back to the rows that were on screen, wherever they are now: mail that came or left
 * meanwhile does not move the reader. [indexes] is the place of every row of the list by its key; with none of the
 * rows left, the row number stands.
 */
@Composable
fun rememberListMemory(prefs: AppPrefs, key: String, ready: Boolean, indexes: () -> Map<String, Int>): LazyListState {
    // Left at its very top, a list opens at its top again, with whatever is new there in sight.
    val seen = remember(key) { prefs.scrollOf(key).takeIf { it != 0 to 0 }?.let { RowsSeen.of(it.first, prefs.rowsOf(key)) } }
    return rememberListMemory(key, ready, { prefs.scrollOf(key) }, { seen?.placeIn(indexes()) }, { s ->
        prefs.saveScroll(key, s.firstVisibleItemIndex, s.firstVisibleItemScrollOffset, RowsSeen.write(s.layoutInfo.visibleItemsInfo.map { (it.key as? String).orEmpty() to it.offset }))
    })
}

/** The rows a list was left on: their keys and how far each stood from the top, the first of them at row [first]. */
internal class RowsSeen(private val first: Int, private val rows: List<Pair<String, Int>>) {

    /**
     * The row to come back to and its offset, given where each row is [now]: the first one still there. A conversation
     * answered meanwhile went to the top of the list, further up than most of the rows went, so it is not followed.
     */
    fun placeIn(now: Map<String, Int>): Pair<Int, Int>? {
        val moves = rows.mapIndexedNotNull { i, (key, _) -> now[key]?.let { it - (first + i) } }.sorted()
        if (moves.isEmpty()) return null
        val usual = moves[moves.size / 2]
        val at = rows.indices.first { i -> now[rows[i].first]?.let { it - (first + i) >= usual } == true }
        // Where every row above it is gone (archived from here), it takes their place, as it does on screen.
        val offset = if (rows.take(at).all { it.first !in now }) rows[0].second else rows[at].second
        return now.getValue(rows[at].first) to -offset
    }

    companion object {
        private const val MAX = 9

        fun write(rows: List<Pair<String, Int>>): String = rows.take(MAX).joinToString("\n") { (key, offset) -> "$offset $key" }

        fun of(first: Int, text: String): RowsSeen? = text.takeIf { it.isNotEmpty() }?.let { t ->
            RowsSeen(first, t.split('\n').map { it.substringAfter(' ', "") to (it.substringBefore(' ').toIntOrNull() ?: 0) })
        }
    }
}

/** [rememberListMemory] with the position kept wherever [load] and [save] keep it. */
@Composable
fun rememberListMemory(key: String, ready: Boolean, load: () -> Pair<Int, Int>, save: (Int, Int) -> Unit): LazyListState =
    rememberListMemory(key, ready, load, { null }, { save(it.firstVisibleItemIndex, it.firstVisibleItemScrollOffset) })

/** [find] says, once the rows are there, where the saved place is now; null leaves it where [load] said. */
@OptIn(FlowPreview::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun rememberListMemory(key: String, ready: Boolean, load: () -> Pair<Int, Int>, find: () -> Pair<Int, Int>?, save: (LazyListState) -> Unit): LazyListState {
    val saved = remember(key) { load() }
    val ahead = rememberRowAhead(key)
    val state = remember(key) { LazyListState(saved.first, saved.second, ahead) }
    // Restored once the rows are there, top included: a list that fills in later otherwise stays on
    // the row it showed while empty and opens half way down.
    var restored by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, ready) {
        if (ready && !restored) {
            val (at, offset) = find() ?: saved
            state.scrollToItem(at, offset)
            restored = true
        }
    }
    LaunchedEffect(key, restored) {
        if (!restored) return@LaunchedEffect
        snapshotFlow { state.firstVisibleItemIndex to state.firstVisibleItemScrollOffset }
            .debounce(400)
            .collect { save(state) }
    }
    // Leaving the screen saves where it stands at once: a tap right after a scroll must not lose it to the debounce.
    val latestSave by androidx.compose.runtime.rememberUpdatedState(save)
    androidx.compose.runtime.DisposableEffect(key) {
        onDispose { if (restored) latestSave(state) }
    }
    return state
}

/** The same for a scrolling column: restored once its content is tall enough to hold the saved offset. */
@Composable
fun rememberScrollMemory(prefs: AppPrefs, key: String): ScrollState =
    rememberScrollMemory(key, { prefs.scrollOf(key).first }, { v -> prefs.saveScroll(key, v, 0) })

@OptIn(FlowPreview::class)
@Composable
fun rememberScrollMemory(key: String, load: () -> Int, save: (Int) -> Unit): ScrollState {
    val saved = remember(key) { load() }
    val state = remember(key) { ScrollState(0) }
    var restored by remember(key) { mutableStateOf(saved == 0) }
    LaunchedEffect(key, state.maxValue) {
        if (!restored && state.maxValue > 0 && state.maxValue != Int.MAX_VALUE) {
            state.scrollTo(minOf(saved, state.maxValue))
            if (state.maxValue >= saved) restored = true
        }
    }
    LaunchedEffect(key, restored) {
        if (!restored) return@LaunchedEffect
        snapshotFlow { state.value }.debounce(400).collect { save(it) }
    }
    val latestSave by androidx.compose.runtime.rememberUpdatedState(save)
    androidx.compose.runtime.DisposableEffect(key) {
        onDispose { if (restored) latestSave(state.value) }
    }
    return state
}
