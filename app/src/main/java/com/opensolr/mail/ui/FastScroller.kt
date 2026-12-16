package com.opensolr.mail.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.height
import com.opensolr.mail.ui.theme.LocalPalette
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val Corner = RoundedCornerShape(2.dp)
private val THUMB = 84.dp
private val LABEL_LIFT = 64.dp
private val TRACK = 48.dp
private val THUMB_WIDTH = 28.dp
private val LABEL_ROOM = 260.dp
private const val SNAP_ITEMS = 4

/**
 * The shape of a lazy list for its fast scroller, built in the same order as the list's items:
 * [head] for a heading item, [row] for anything else. Every item carries the title it sits under.
 */
class ScrollIndex {
    val labels = ArrayList<String>()
    val heads = ArrayList<Boolean>()
    private var current = ""

    fun head(label: String) {
        current = label
        labels += label
        heads += true
    }

    /** A row; [label] gives it a title of its own (a flat list's day), otherwise it inherits the heading's. */
    fun row(label: String? = null) {
        if (label != null) current = label
        labels += current
        heads += false
    }

    fun rows(n: Int) = repeat(n) { row() }
}

/**
 * Where every item of a list starts: the height it had on screen where it has been seen, the average of its kind
 * elsewhere. Learning a height and asking for a place both cost log n, however far the list was scrolled.
 */
internal class HeightMap(private val heads: List<Boolean>) {
    val size = heads.size
    private val seen = FloatArray(size)
    private val headsBefore = IntArray(size + 1).also { for (i in 0 until size) it[i + 1] = it[i] + if (heads[i]) 1 else 0 }
    // Binary indexed trees over the items seen: their heights, and how many of them are headings and rows.
    private val px = DoubleArray(size + 1)
    private val knownHeads = IntArray(size + 1)
    private val knownRows = IntArray(size + 1)

    /** True when [h] is news for item [i]. */
    fun learn(i: Int, h: Float): Boolean {
        val old = seen[i]
        if (old == h) return false
        seen[i] = h
        val by = h.toDouble() - old
        val counts = if (old != 0f) null else if (heads[i]) knownHeads else knownRows
        var k = i + 1
        while (k <= size) { px[k] += by; counts?.let { it[k]++ }; k += k and -k }
        return true
    }

    /** The top of item [i]; of [size], the height of the whole list. */
    fun top(i: Int, rowPx: Float, headPx: Float): Float {
        var y = 0.0
        var rows = i - headsBefore[i]
        var titles = headsBefore[i]
        var k = i
        while (k > 0) { y += px[k]; rows -= knownRows[k]; titles -= knownHeads[k]; k -= k and -k }
        return (y + rows.toDouble() * rowPx + titles.toDouble() * headPx).toFloat()
    }
}

/**
 * The fast scroller of Opensolr Photos for a lazy list: the thumb follows a map of the real heights
 * (headings and rows are learned apart), snaps to a nearby title, taps back at every title crossed,
 * and shows the title being passed next to the thumb.
 */
/** How long the scroller stays visible after the list stops moving. */
private const val SCROLLER_LINGER_MS = 1800L

@Composable
fun BoxScope.FastScroller(state: LazyListState, index: ScrollIndex, minItems: Int = 25) {
    val p = LocalPalette.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var aimed by remember { mutableIntStateOf(-1) }
    var lastInto by remember { mutableFloatStateOf(0f) }
    var job by remember { mutableStateOf<Job?>(null) }
    val indexNow by rememberUpdatedState(index)
    // The average height of a row and of a heading, learned as they show; 0 until one has.
    val learned = remember { FloatArray(2) }
    var averages by remember { mutableStateOf(0f to 0f) }
    // The exact height of every row once it has been on screen (the answer card, a group head, a stacked
    // conversation all differ): the thumb is placed from real heights wherever they are known, and only the
    // rows never seen yet are guessed from the averages.
    val map = remember(index) { HeightMap(index.heads) }
    var news by remember { mutableIntStateOf(0) }
    val moving = dragging || state.isScrollInProgress
    LaunchedEffect(state, index) {
        snapshotFlow { state.layoutInfo.visibleItemsInfo }.collect { items ->
            var fresh = false
            items.forEach { item ->
                val h = item.size.toFloat()
                if (h <= 0f || item.index >= map.size) return@forEach
                if (map.learn(item.index, h)) fresh = true
                val kind = if (index.heads[item.index]) 1 else 0
                val old = learned[kind]
                learned[kind] = if (old == 0f) h else old * 0.9f + h * 0.1f
            }
            if (fresh) news++
            if (!dragging && !state.isScrollInProgress) averages = learned[0] to learned[1]
        }
    }
    // The averages stay frozen while the list moves or is dragged, so the thumb never jumps under the finger.
    LaunchedEffect(moving) { if (!moving) averages = learned[0] to learned[1] }
    val n = index.labels.size
    // The thumb stays a while after the list stops, so it is there to grab again.
    var linger by remember { mutableStateOf(false) }
    LaunchedEffect(moving) { if (moving) linger = true else { kotlinx.coroutines.delay(SCROLLER_LINGER_MS); linger = false } }
    val alpha = animateFloatAsState(
        targetValue = if (dragging || linger) 1f else 0f,
        animationSpec = tween(durationMillis = if (dragging) 0 else 450),
        label = "fastScrollerAlpha",
    )
    val shown by remember { derivedStateOf { alpha.value > 0.05f } }
    // A list that fits the screen has nothing to scroll to.
    if (n < minItems || !(state.canScrollForward || state.canScrollBackward)) return

    val density = LocalDensity.current
    val rowGuess = with(density) { 72.dp.toPx() }
    val headGuess = with(density) { 40.dp.toPx() }

    // Where each title starts: a heading, or the first row of a new title in a flat list.
    val starts = remember(index, n) { BooleanArray(n) { i -> index.heads[i] || (i > 0 && index.labels[i] != index.labels[i - 1]) } }

    // Where the list stands is read only where the thumb is placed: nothing here is composed again as the list moves.
    val mapNow by rememberUpdatedState(map)
    val startsNow by rememberUpdatedState(starts)
    val viewportPx by remember(state) { derivedStateOf { state.layoutInfo.viewportSize.height.toFloat() } }
    fun rowPx(): Float = averages.first.takeIf { it > 0f } ?: rowGuess
    fun topOf(i: Int): Float { news; return mapNow.top(i, rowPx(), averages.second.takeIf { it > 0f } ?: headGuess) }
    fun scrollablePx(): Float = (topOf(mapNow.size) - viewportPx).coerceAtLeast(1f)
    val fraction by remember(state, density) {
        derivedStateOf {
            val last = mapNow.size - 1
            if (last < 0) 0f else {
                val px = if (dragging && aimed >= 0) topOf(aimed.coerceIn(0, last)) + lastInto
                else topOf(state.firstVisibleItemIndex.coerceIn(0, last)) + state.firstVisibleItemScrollOffset
                (px / scrollablePx()).coerceIn(0f, 1f)
            }
        }
    }

    BoxWithConstraints(Modifier.matchParentSize()) {
        val travelPx = with(density) { (maxHeight - THUMB).toPx() }
        val halfThumb = with(density) { THUMB.toPx() } / 2f
        val liftPx = with(density) { LABEL_LIFT.toPx() }

        fun aimAt(y: Float) {
            val last = mapNow.size - 1
            if (last < 0) return
            val marks = startsNow
            val labels = indexNow.labels
            val at = if (travelPx <= 0f) 0f else ((y - halfThumb) / travelPx).coerceIn(0f, 1f)
            val wanted = at * scrollablePx()
            var lo = 0
            var hi = last
            while (lo < hi) {
                val mid = (lo + hi + 1) / 2
                if (topOf(mid) <= wanted) lo = mid else hi = mid - 1
            }
            var target = lo
            ((target - SNAP_ITEMS).coerceAtLeast(0)..(target + SNAP_ITEMS).coerceAtMost(last))
                .filter { marks.getOrElse(it) { false } }
                .minByOrNull { abs(topOf(it) - wanted) }
                ?.let { if (abs(topOf(it) - wanted) <= rowPx()) target = it }
            val into = if (target == lo) (wanted - topOf(target)).coerceAtLeast(0f) else 0f
            if (target == aimed && abs(into - lastInto) < 2f) return
            if (aimed >= 0 && target != aimed) {
                val from = minOf(aimed, target) + 1
                val to = maxOf(aimed, target)
                var crossed = 0
                for (i in from..to) if (marks.getOrElse(i) { false }) crossed++
                if (crossed > 0 && labels.getOrNull(aimed) != labels.getOrNull(target)) Haptics.tick(view, crossed > 1)
            }
            lastInto = into
            aimed = target
            job?.cancel()
            job = scope.launch(com.opensolr.mail.ui.Guard) { state.scrollToItem(target, into.roundToInt()) }
        }

        // As in Opensolr Photos: while it shows, the whole right strip takes the finger; hidden, it takes nothing, so a
        // swipe from the edge reaches the row. At the very top only the thumb takes it, leaving pull-to-refresh alone.
        // One gesture area whose shape changes, never a new one, so a drag in progress is never cut off.
        // There the thumb stands at 0, so the area starts at the top either way.
        fun thumbTop(): Float = travelPx * fraction
        val strip = dragging || state.canScrollBackward
        if (shown || dragging) Box(
            Modifier.align(Alignment.TopEnd).width(TRACK)
                .then(if (strip) Modifier.fillMaxHeight() else Modifier.height(THUMB))
                .pointerInput(travelPx) {
                    try {
                        detectVerticalDragGestures(
                            onDragStart = { o -> dragging = true; aimed = -1; Haptics.tick(view, false); aimAt(o.y) },
                            onDragEnd = { dragging = false; aimed = -1 },
                            onDragCancel = { dragging = false; aimed = -1 },
                            onVerticalDrag = { change, _ -> change.consume(); aimAt(change.position.y) },
                        )
                    } finally {
                        dragging = false
                        aimed = -1
                    }
                },
        )
        Thumb({ thumbTop() }, { alpha.value }, dragging)
        if (dragging) Bubble({ if (aimed >= 0) indexNow.labels.getOrNull(aimed).orEmpty() else "" }) { (thumbTop() - liftPx).coerceAtLeast(0f) }
    }
}

/** Titles of a scrolling column, each at its offset in the content; filled by [scrollMark]. */
class ScrollMarks {
    val at = mutableStateMapOf<Any, Pair<Int, String>>()
}

/** The marks of the column being built, so a [Zone] or a header registers itself without wiring. */
val LocalScrollMarks = compositionLocalOf<ScrollMarks?> { null }

/** Records this child of a scrolling column as a title at its position in the content. */
fun Modifier.scrollMark(marks: ScrollMarks?, key: Any, label: String): Modifier =
    if (marks == null) this else onGloballyPositioned {
        // told at every frame of a scroll: only a place that changed is written, so nothing is composed again for it
        val now = it.positionInParent().y.roundToInt() to label
        if (marks.at[key] != now) marks.at[key] = now
    }

/** The same scroller for a scrolling column: snaps to and taps at every title in [marks]. */
@Composable
fun BoxScope.FastScroller(state: ScrollState, marks: ScrollMarks, minScreens: Float = 2f) {
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    var dragging by remember { mutableStateOf(false) }
    var aimedPx by remember { mutableIntStateOf(-1) }
    // The thumb stays a while after the list stops, so it is there to grab again.
    val active = dragging || state.isScrollInProgress
    var linger by remember { mutableStateOf(false) }
    LaunchedEffect(active) { if (active) linger = true else { kotlinx.coroutines.delay(SCROLLER_LINGER_MS); linger = false } }
    val alpha = animateFloatAsState(
        targetValue = if (dragging || linger) 1f else 0f,
        animationSpec = tween(durationMillis = if (dragging) 0 else 450),
        label = "columnScrollerAlpha",
    )
    val shown by remember { derivedStateOf { alpha.value > 0.05f } }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.matchParentSize()) {
        val viewPx = with(density) { maxHeight.toPx() }
        if (state.maxValue <= 0 || state.maxValue == Int.MAX_VALUE || state.maxValue < viewPx * (minScreens - 1f)) return@BoxWithConstraints
        val travelPx = with(density) { (maxHeight - THUMB).toPx() }
        val halfThumb = with(density) { THUMB.toPx() } / 2f
        val liftPx = with(density) { LABEL_LIFT.toPx() }
        val snapPx = with(density) { 48.dp.toPx() }
        val sorted by rememberUpdatedState(marks.at.values.sortedBy { it.first })

        fun titleAt(px: Int): String = sorted.lastOrNull { it.first <= px + 1 }?.second.orEmpty()

        fun aimAt(y: Float) {
            val at = if (travelPx <= 0f) 0f else ((y - halfThumb) / travelPx).coerceIn(0f, 1f)
            var wanted = (at * state.maxValue).roundToInt()
            sorted.minByOrNull { abs(it.first - wanted) }?.let { if (abs(it.first - wanted) <= snapPx) wanted = it.first.coerceAtMost(state.maxValue) }
            if (wanted == aimedPx) return
            if (aimedPx >= 0) {
                val lo = minOf(aimedPx, wanted)
                val hi = maxOf(aimedPx, wanted)
                val crossed = sorted.count { it.first in (lo + 1)..hi }
                if (crossed > 0) Haptics.tick(view, crossed > 1)
            }
            aimedPx = wanted
            scope.launch(com.opensolr.mail.ui.Guard) { state.scrollTo(wanted) }
        }

        // Read only where the thumb is placed: nothing here is composed again as the column moves.
        fun px(): Int = if (dragging && aimedPx >= 0) aimedPx else state.value
        fun thumbY(): Float = travelPx * px() / state.maxValue.coerceAtLeast(1)
        // While it shows, the whole right strip takes the finger; one gesture area, so a drag is never cut off.
        if (shown || dragging) Box(
            Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(TRACK).pointerInput(travelPx) {
                try {
                    detectVerticalDragGestures(
                        onDragStart = { o -> dragging = true; aimedPx = -1; Haptics.tick(view, false); aimAt(o.y) },
                        onDragEnd = { dragging = false; aimedPx = -1 },
                        onDragCancel = { dragging = false; aimedPx = -1 },
                        onVerticalDrag = { change, _ -> change.consume(); aimAt(change.position.y) },
                    )
                } finally {
                    dragging = false
                    aimedPx = -1
                }
            },
        )
        Thumb({ thumbY() }, { alpha.value }, dragging)
        if (dragging) Bubble({ titleAt(px()) }) { (thumbY() - liftPx).coerceAtLeast(0f) }
    }
}

@Composable
private fun BoxScope.Thumb(y: () -> Float, alpha: () -> Float, dragging: Boolean) {
    val p = LocalPalette.current
    // A wide handle with up and down marks, as in Google Photos: easy to find and to hold.
    val mark = if (dragging) p.onAccentFill else p.paper
    Box(
        Modifier.align(Alignment.TopEnd).offset { IntOffset(0, y().roundToInt()) }
            .padding(end = 4.dp).size(width = THUMB_WIDTH, height = THUMB).graphicsLayer { this.alpha = alpha(); clip = true }
            .background(if (dragging) p.accentFill else p.ink, Corner)
            .border(1.dp, if (dragging) p.accentFill else p.paper, Corner),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.foundation.layout.Column(horizontalAlignment = Alignment.CenterHorizontally) {
            androidx.compose.material3.Icon(
                androidx.compose.ui.res.painterResource(com.opensolr.mail.R.drawable.ic_chevron_down), null, tint = mark,
                modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = 180f },
            )
            androidx.compose.material3.Icon(androidx.compose.ui.res.painterResource(com.opensolr.mail.R.drawable.ic_chevron_down), null, tint = mark, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun BoxScope.Bubble(label: () -> String, y: () -> Float) {
    val text = label()
    if (text.isBlank()) return
    val p = LocalPalette.current
    Box(
        Modifier.align(Alignment.TopEnd).offset { IntOffset(0, y().roundToInt()) }
            .padding(end = TRACK + 4.dp).widthIn(max = LABEL_ROOM - TRACK - 8.dp)
            .background(p.accentFill, Corner).padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = p.onAccentFill, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
