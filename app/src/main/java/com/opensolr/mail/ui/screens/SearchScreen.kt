package com.opensolr.mail.ui.screens

import com.opensolr.mail.ui.readable
import com.opensolr.mail.ui.sides
import kotlinx.coroutines.flow.first
import com.opensolr.mail.ui.band
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.focus.onFocusChanged
import com.opensolr.mail.ui.hapticClickable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.DatePickerDefaults
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DateRangePicker
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDateRangePickerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opensolr.mail.R
import androidx.compose.runtime.mutableIntStateOf
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import com.opensolr.mail.data.View
import com.opensolr.mail.search.MailSearch
import com.opensolr.mail.ui.AppViewModel
import com.opensolr.mail.ui.Avatar
import com.opensolr.mail.ui.Hairline
import com.opensolr.mail.ui.Haptics
import com.opensolr.mail.ui.IconBtn
import com.opensolr.mail.ui.tile
import com.opensolr.mail.ui.tint
import com.opensolr.mail.ui.Markdown
import com.opensolr.mail.ui.Screen
import com.opensolr.mail.ui.Zone
import com.opensolr.mail.ui.bottomInset
import com.opensolr.mail.ui.fmtDate
import com.opensolr.mail.ui.highlighted
import com.opensolr.mail.ui.FastScroller
import com.opensolr.mail.ui.dragSelect
import com.opensolr.mail.ui.itemMotion
import com.opensolr.mail.ui.sideStripe
import com.opensolr.mail.ui.theme.LocalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private val Corner = RoundedCornerShape(2.dp)

/** A search as it was left: parameters, results and the pages loaded after the first. */
private data class SearchSnapshot(
    val query: String,
    val filters: MailSearch.Filters,
    val groupBy: MailSearch.GroupBy,
    val ai: Boolean,
    val fresh: Boolean,
    val result: MailSearch.Result,
    val extraHits: List<MailSearch.Hit>,
    val extraGroups: List<MailSearch.Group>,
    val fetchedMore: Int = 0,
    val fastmail: Boolean = false,
    val cursor: com.opensolr.mail.search.FastmailSearch.Cursor? = null,
)

/** Search and browse every account at once, the way Opensolr Photos and search.opensolr.com do it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchScreen(vm: AppViewModel, sheet: String?, screen: Screen? = null) {
    val p = LocalPalette.current
    // Chosen in Settings: Fastmail's own search, classic, words only; or the Opensolr Index.
    if (!vm.useFastmailSearch && !vm.signedIn) {
        Column(Modifier.fillMaxSize()) {
            com.opensolr.mail.ui.TopBar(stringResource(R.string.search_hint), onBack = { vm.back() })
            Column(Modifier.padding(20.dp)) { com.opensolr.mail.ui.NeedsOpensolr(vm) }
        }
        return
    }
    LaunchedEffect(Unit) { vm.refreshLimits(minAgeMs = 5 * 60_000) }
    val limits = vm.limits
    // The Opensolr Index chosen but out of disk or bandwidth, or not answering: the search falls back to Fastmail.
    var unreachable by remember { mutableStateOf(false) }
    val closed = !vm.useFastmailSearch && limits?.closed == true
    val fastmail = vm.useFastmailSearch || closed || unreachable
    // AI search, AI answers and their instructions need the Opensolr Index, AI in the plan and allowance left this month.
    val aiOk = !fastmail && (limits?.aiUsable ?: vm.prefs.vectorAllowed)
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val accounts by vm.store.accounts.collectAsState()
    val snap = remember { vm.searchSnapshot as? SearchSnapshot }
    // Read only by the box and its suggestions: a key typed composes those two, never the screen with its results.
    val query = rememberSaveable { mutableStateOf(snap?.query ?: vm.searchQuery) }
    // What was last searched: typing changes nothing until Search on the keyboard, so no half word is ever searched or embedded.
    var submitted by rememberSaveable { mutableStateOf(snap?.query ?: vm.searchQuery) }
    var filters by remember { mutableStateOf(snap?.filters ?: vm.searchFilters) }
    var groupPick by remember { mutableStateOf(snap?.groupBy ?: runCatching { MailSearch.GroupBy.valueOf(vm.prefs.groupBy) }.getOrDefault(MailSearch.GroupBy.BEST)) }
    // Fastmail has no grouping: its results are one list, newest first.
    val groupBy = if (fastmail) MailSearch.GroupBy.NONE else groupPick
    var ai by remember { mutableStateOf(vm.prefs.aiSearch) }
    var fresh by remember { mutableStateOf(vm.prefs.freshSearch) }
    var result by remember { mutableStateOf(snap?.result) }
    var extraHits by remember { mutableStateOf(snap?.extraHits ?: emptyList()) }
    var extraGroups by remember { mutableStateOf(snap?.extraGroups ?: emptyList()) }
    // Messages read from the index by the pages after the first: pages go by messages, the list shows conversations.
    var fetchedMore by remember { mutableIntStateOf(snap?.fetchedMore ?: 0) }
    // Where each Fastmail account's next page starts.
    var cursor by remember { mutableStateOf(snap?.cursor) }
    var skipFirst by remember { mutableStateOf(snap != null && snap.ai == ai && snap.fresh == fresh && snap.fastmail == fastmail) }
    var loading by remember { mutableStateOf(false) }
    // A page that brought nothing (the rest hidden after a bulk action): no page after it is asked for until a new search.
    var pagesDone by remember { mutableStateOf(false) }
    // Every row of a drag changes it: only the count, and the row whose tick changed, watch it.
    var selectedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selecting by remember { derivedStateOf { selectedKeys.isNotEmpty() } }
    // "Select all results": the whole result set as the index found it, nothing on it can be deselected; the action
    // runs on the server from the exact select, one request from here.
    var wholeSet by remember { mutableStateOf(false) }
    var wholeBusy by remember { mutableStateOf(false) }
    // The whole set is a words-only run of the same search: deterministic, so what is moved is exactly what the words match.
    var wholeResult by remember { mutableStateOf<MailSearch.Result?>(null) }
    var loadingMore by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // The sheet asked for opens once per entry, not again on the way back from a message.
    val openSheet = remember { sheet.takeIf { screen == null || vm.searchSheetShown !== screen }.also { if (screen != null) vm.searchSheetShown = screen } }
    var showFilters by remember { mutableStateOf(openSheet == "filters" && !fastmail) }
    var showGroup by remember { mutableStateOf(openSheet == "group" && !fastmail) }
    var showOperators by remember { mutableStateOf(false) }
    var showInstructions by remember { mutableStateOf(false) }
    var instructions by remember { mutableStateOf(vm.prefs.aiInstructions) }
    val zonesOpen = vm.keySet("filter_zones")
    vm.keySet("search_folds")
    val focus = remember { FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val inputMode = androidx.compose.ui.platform.LocalInputModeManager.current
    val listState = com.opensolr.mail.ui.rememberListMemory("search", result != null, { vm.positions["search"] ?: (0 to 0) }, { i, o -> vm.positions["search"] = i to o })

    // Only the last search asked for fills the list: an earlier, slower one that answers after it is dropped.
    val runNo = remember { intArrayOf(0) }
    fun run() {
        val mine = ++runNo[0]
        vm.searchFilters = filters
        scope.launch(com.opensolr.mail.ui.Guard) {
            loading = true
            error = null
            try {
                if (fastmail) {
                    val (res, next) = vm.fastmailSearch.search(submitted)
                    if (mine != runNo[0]) return@launch
                    result = res
                    cursor = next
                } else {
                    val res = vm.search.search(submitted, filters, groupBy)
                    if (mine != runNo[0]) return@launch
                    result = res
                    cursor = null
                }
                // AI was asked for but the search came back words only: the plan or the allowance may have changed.
                if (ai && aiOk && submitted.isNotBlank() && result?.smart == false) vm.refreshLimits(minAgeMs = 60_000)
                extraHits = emptyList()
                fetchedMore = 0
                extraGroups = emptyList()
                pagesDone = false
                // A new search is a new list: the whole-set selection of the old one is gone.
                wholeSet = false; wholeResult = null; selectedKeys = emptySet()
                // A new result always opens at its top: the list would otherwise stay anchored on
                // whatever row it showed before (the empty list's last row) and land mid-way down.
                vm.positions["search"] = 0 to 0
                runCatching { listState.scrollToItem(0) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (mine != runNo[0]) return@launch
                // The index did not answer: the same search goes to Fastmail instead.
                if (!fastmail) unreachable = true else error = e.message ?: vm.text(R.string.err_generic)
            } finally {
                if (mine == runNo[0]) loading = false
            }
        }
    }

    LaunchedEffect(Unit) { if (openSheet == null && snap == null) focus.requestFocus() }
    val boxFocused = remember { mutableStateOf(false) }
    // Another question stops the answer to the previous one at once.
    LaunchedEffect(submitted) { if (vm.aiQuestion != null && vm.aiQuestion != submitted) vm.stopAi() }
    LaunchedEffect(submitted, filters) {
        vm.searchQuery = submitted
        vm.searchFilters = filters
    }
    // Searched again only when something that shapes the result changed: coming back from a message with the same
    // search keeps the list and its place, even when the plan's limits load a moment later.
    var lastRun by remember { mutableStateOf(if (skipFirst) listOf<Any?>(submitted, filters, groupBy, ai, fresh, fastmail) else null) }
    LaunchedEffect(submitted, filters, groupBy, ai, fresh, fastmail) {
        val now = listOf<Any?>(submitted, filters, groupBy, ai, fresh, fastmail)
        if (skipFirst) { skipFirst = false; lastRun = now; return@LaunchedEffect }
        if (now == lastRun) return@LaunchedEffect
        lastRun = now
        run()
    }
    LaunchedEffect(result, extraHits, extraGroups, fetchedMore, cursor) {
        val res = result ?: return@LaunchedEffect
        vm.searchSnapshot = SearchSnapshot(submitted, filters, groupPick, ai, fresh, res, extraHits, extraGroups, fetchedMore, fastmail, cursor)
    }

    val r = result
    remember(r) { r?.let { knownNames = knownNames + it.names } }
    // Later pages can bring more matches from a conversation already listed: it stays one line.
    // One line per conversation, and one per mail in each account: every account keeps its own line (Sent in one, Inbox in the other).
    val shownHits = remember(r, extraHits) {
        ((r?.hits.orEmpty()) + extraHits).distinctBy { it.acc + ":" + it.threadId.ifEmpty { it.emailId } }
            .distinctBy { it.acc + ":" + it.messageId.ifEmpty { it.emailId } }
    }
    // A group comes once even if a later page repeats it: two items with one key would close the app.
    val shownGroups = remember(r, extraGroups) { ((r?.groups.orEmpty()) + extraGroups).distinctBy { it.value } }
    // Best matches / Also similar, as in Opensolr Photos: the cut is made once, on the first page, where the
    // score falls the most below the share of the best one; every later page is Also similar. A first page
    // with no such fall (scores close together) is all Best matches: the grouping is always there.
    val bestKeys = remember(r, groupBy, submitted) {
        val first = r?.hits.orEmpty()
            .distinctBy { it.acc + ":" + it.threadId.ifEmpty { it.emailId } }
            .distinctBy { it.acc + ":" + it.messageId.ifEmpty { it.emailId } }
        if (groupBy != MailSearch.GroupBy.BEST || submitted.isBlank()) null
        else first.take(scoreCut(first) ?: first.size).map { it.acc + ":" + it.emailId }.toSet()
    }
    val openKeys = vm.keySet("search_open")
    val bestFolded = vm.isFolded("search_folds", BEST_KEY)
    val similarFolded = SIMILAR_KEY !in openKeys
    // The next page comes once the reader is a quarter of the way down what is loaded, well before the end,
    // so neither scrolling nor the fast scroller ever reaches a bottom that is not the real one.
    val atEnd by remember { derivedStateOf {
        val total = listState.layoutInfo.totalItemsCount
        // 20 rows ahead of the end, or the bottom itself (the fast scroller held there): the next page comes.
        val last = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
        total > 0 && (last >= total - 20 || (!listState.canScrollForward && listState.canScrollBackward))
    } }
    // A page that failed is asked for again shortly; the list is never left without its next page.
    var pageRetry by remember { mutableIntStateOf(0) }
    // a page that could not be had is asked for again after a pause that doubles (3 s up to 5 min), only while on screen
    var pageFails by remember { mutableIntStateOf(0) }
    val pageLife = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    suspend fun pauseBeforeRetry() {
        kotlinx.coroutines.delay((3_000L shl pageFails.coerceAtMost(7)).coerceAtMost(300_000L))
        pageFails++
        pageLife.currentStateFlow.first { it.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED) }
    }
    val bestNow by androidx.compose.runtime.rememberUpdatedState(bestKeys)
    val similarFoldedNow by androidx.compose.runtime.rememberUpdatedState(similarFolded)
    val hitsNow by androidx.compose.runtime.rememberUpdatedState(shownHits.size)
    val groupNow by androidx.compose.runtime.rememberUpdatedState(groupBy)
    // One collector for the whole screen, one page at a time: a page is never cancelled half way by a fast scroll,
    // and every change (end reached, page landed, search done, group opened) is looked at again once it is back.
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow {
            listOf<Any?>(result, loading, atEnd, hitsNow, extraGroups.size, fetchedMore, similarFoldedNow, bestNow == null, pageRetry, cursor)
        }.collect {
            val res = result ?: return@collect
            if (!atEnd || loading) return@collect
            // Fastmail: every account goes on from where its last page was cut.
            if (fastmail) {
                val c = cursor ?: return@collect
                if (!c.more) return@collect
                loadingMore = true
                try {
                    val (next, nc) = vm.fastmailSearch.search(submitted, c)
                    if (result === res && cursor === c) { extraHits = extraHits + next.hits; cursor = nc }
                    pageFails = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    loadingMore = false
                    pauseBeforeRetry()
                    pageRetry++
                } finally {
                    loadingMore = false
                }
                return@collect
            }
            // A folded Also similar shows none of the later pages: none is fetched until it is opened.
            if (bestNow != null && similarFoldedNow) return@collect
            val grouped = groupNow.field != null
            // Pages go by what was read from the index, not by the lines shown: a page whose messages all belong to
            // conversations on screen (or whose groups repeat) adds no line, and the next one is still asked for.
            val read = res.fetched + fetchedMore
            val groupsRead = res.groups.size + extraGroups.size
            val more = if (grouped) groupsRead > 0 && groupsRead % 20 == 0 else read < res.total
            val from = if (grouped) groupsRead else read
            // Past the last page there is, the index would give that same page again.
            if (!more || pagesDone || from > MailSearch.MAX_START) return@collect
            loadingMore = true
            try {
                val next = vm.search.search(submitted, filters, groupNow, start = from)
                // A new search started meanwhile: this page belongs to the old one.
                if (result === res) {
                    if (next.fetched == 0 && next.groups.isEmpty()) pagesDone = true
                    if (grouped) extraGroups = extraGroups + next.groups else { extraHits = extraHits + next.hits; fetchedMore += next.fetched.coerceAtLeast(1) }
                }
                pageFails = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadingMore = false
                pauseBeforeRetry()
                pageRetry++
            } finally {
                loadingMore = false
            }
        }
    }

    // The same controls as the mail lists: swipe to delete or flag, long tap to select, the same bar of actions.
    // Flag and read changes show at once; the index catches up at the next indexing.
    val context = androidx.compose.ui.platform.LocalContext.current
    // The selection when a drag started, and whether that drag unselects.
    var dragBase by remember { mutableStateOf<Set<String>?>(null) }
    var dragOff by remember { mutableStateOf(false) }
    val flagNow = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val seenNow = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    // Conversations deleted or archived from here stay out of the results until the index catches up.
    val gone = remember { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    var confirmDelete by remember { mutableStateOf<com.opensolr.mail.data.ThreadRow?>(null) }
    // A result in Trash or Junk acts on what lies there, like those folders do: a delete there is for good.
    val binOf = remember { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    fun viewOf(row: com.opensolr.mail.data.ThreadRow): View? = when (binOf[row.acc + ":" + row.threadId]) {
        "trash" -> View.Unified(com.opensolr.mail.data.Role.TRASH)
        "junk" -> View.Unified(com.opensolr.mail.data.Role.JUNK)
        else -> null
    }
    fun keyOf(h: MailSearch.Hit) = h.acc + ":" + h.threadId
    // Flag and read state as this phone holds it, which leads the index: one query per account for the results shown.
    val dbVersion by vm.db.version.collectAsState()
    var held by remember { mutableStateOf<Map<String, Pair<Boolean, Boolean>>>(emptyMap()) }
    // The folder of each result as this phone holds it, which leads the index after a move.
    var heldFolders by remember { mutableStateOf<Map<String, List<String>>>(emptyMap()) }
    // The role of each folder by account and name, for its colour: a folder named by the index is found here too.
    var folderRoles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    // The names of the role folders the filters always offer.
    var roleFolders by remember { mutableStateOf<List<String>>(emptyList()) }
    LaunchedEffect(shownHits, shownGroups, dbVersion) { com.opensolr.mail.ui.guarded {
            val hits = shownHits + shownGroups.flatMap { it.hits }
            held = withContext(Dispatchers.IO) {
                hits.filter { it.threadId.isNotEmpty() }.groupBy { it.acc }.flatMap { (acc, hs) ->
                    vm.db.threadStates(acc, hs.map { it.threadId }).map { (t, st) -> "$acc:$t" to st }
                }.toMap()
            }
            val boxes = withContext(Dispatchers.IO) { vm.db.mailboxes().filter { it.role != null } }
            folderRoles = boxes.associate { it.acc + ":" + it.name to it.role!! }
            roleFolders = boxes.filter { it.role != "drafts" }.map { it.name }.distinct()
            heldFolders = withContext(Dispatchers.IO) {
                hits.filter { it.emailId.isNotEmpty() }.groupBy { it.acc }.flatMap { (acc, hs) ->
                    vm.db.folderNamesOf(acc, hs.map { it.emailId }).map { (m, names) -> "$acc:$m" to names }
                }.toMap()
            }
        }
    }
    // Folders and accounts wear the same colour in the filters and their pills as on the results.
    val roleByName = remember(folderRoles) { folderRoles.entries.associate { it.key.substringAfter(':') to it.value } }
    fun facetColor(field: String, value: String): Color? = when (field) {
        "mailbox_name_ss" -> folderColor(roleByName[value], value)
        "account_email_s" -> accounts.firstOrNull { it.username.equals(value, ignoreCase = true) }?.color?.let { Color(it) }
        else -> null
    }
    fun flaggedOf(h: MailSearch.Hit) = flagNow[keyOf(h)] ?: held[keyOf(h)]?.first ?: h.flagged
    fun seenOf(h: MailSearch.Hit) = seenNow[keyOf(h)] ?: held[keyOf(h)]?.let { !it.second } ?: h.seen
    fun rowOf(h: MailSearch.Hit) = com.opensolr.mail.data.ThreadRow(
        acc = h.acc, threadId = h.threadId, latestId = h.emailId, subject = h.subject, senders = h.from, preview = h.snippet,
        received = h.received, count = h.threadCount, unread = !seenOf(h), flagged = flaggedOf(h),
        hasAttachment = h.hasAttachment, fromName = h.from, fromEmail = h.fromEmail,
    )
    val allHits = remember(shownHits, shownGroups) { (shownHits + shownGroups.flatMap { it.hits }).filter { it.threadId.isNotEmpty() }.distinctBy { keyOf(it) } }
    // "Select all results": the whole result set as the index found it, nothing on it can be deselected; the action
    // runs on the server from the exact select, one request from here.
    var wholePick by remember { mutableStateOf(false) }
    var wholeAsk by remember { mutableStateOf<AppViewModel.FolderPick?>(null) }
    val hitOf = remember(allHits) { allHits.associateBy { keyOf(it) } }
    fun selectedRows() = if (wholeSet || selectedKeys.isEmpty()) emptyList() else allHits.filter { keyOf(it) in selectedKeys }.map { rowOf(it) }
    androidx.activity.compose.BackHandler(enabled = selecting || wholeSet) { selectedKeys = emptySet(); wholeSet = false; wholeResult = null }

    @Composable
    fun ActionHit(h: MailSearch.Hit) {
        val k = keyOf(h)
        if (h.bin.isNotEmpty()) binOf[k] = h.bin
        val flagged = flaggedOf(h)
        val seen = seenOf(h)
        val inFolders = heldFolders[h.acc + ":" + h.emailId] ?: h.folders
        val shown = remember(h, flagged, seen, inFolders) { h.copy(flagged = flagged, seen = seen, folders = inFolders) }
        val folders = remember(shown, folderRoles) { shown.folders.map { it to folderColor(folderRoles[h.acc + ":" + it], it) } }
        val row = rowOf(h)
        SwipeRow(
            key = row,
            onDelete = { if (vm.prefs.confirmSwipeDelete) confirmDelete = row else { gone[k] = true; vm.deleteWithUndo(row, viewOf(row)) { gone.remove(k) } } },
            onFlag = { val was = row.flagged; flagNow[k] = !was; vm.toggleFlagWithUndo(row) { flagNow[k] = was } },
            enabled = !selecting && !wholeSet && h.threadId.isNotEmpty(),
        ) {
            val picked by remember(k) { derivedStateOf { k in selectedKeys } }
            HitRow(
                vm, shown, folders, accounts.size > 1, accounts.firstOrNull { it.key == h.acc }?.color, selected = wholeSet || picked,
                onClick = {
                    if (wholeSet) Haptics.tick(view, false)
                    else if (selecting) { Haptics.toggle(view, k !in selectedKeys); selectedKeys = if (k in selectedKeys) selectedKeys - k else selectedKeys + k }
                    else if (h.threadId.isNotEmpty()) { seenNow[k] = true; vm.go(Screen.Thread(h.acc, h.threadId)) }
                },
            )
        }
    }

    Column(Modifier.fillMaxSize()) {
        Alone { if (selecting) com.opensolr.mail.ui.SelectionBar(selectedKeys.size, onClear = { selectedKeys = emptySet() }, line = false)
        else Row(Modifier.fillMaxWidth().background(p.band).padding(horizontal = 6.dp).height(52.dp), verticalAlignment = Alignment.CenterVertically) {
            IconBtn(R.drawable.ic_back, { vm.back() })
            SearchField(
                query, boxFocused, focus, Modifier.weight(1f),
                onSearch = {
                    Haptics.tick(view, true)
                    keyboard?.hide()
                    // with keys there is always a focus: let go here, it would land on the back button
                    if (inputMode.inputMode == androidx.compose.ui.input.InputMode.Touch) focusManager.clearFocus()
                    // A new text starts a search through the effect; the same text searched again is a refresh.
                    val typed = query.value.trim()
                    if (submitted != typed) submitted = typed else run()
                },
                onClear = { Haptics.tick(view, false); query.value = ""; submitted = "" },
            )
            // With the Opensolr tools row, help sits there; the classic Fastmail search keeps it here.
            if (fastmail) IconBtn(R.drawable.ic_help, { showOperators = true }, tint = p.muted, contentDescription = stringResource(R.string.cd_search_help))
        } }
        Hairline()
        Autocomplete(
            vm, query, boxFocused, fastmail, submitted,
            onPerson = { label ->
                // A person picked: their name (or address) is the search
                val name = Regex("^(.*) \\(([^()]+@[^()]+)\\)$").find(label)?.groupValues?.let { it[1].ifBlank { it[2] } } ?: label
                query.value = name; focusManager.clearFocus(); submitted = name
            },
            onMail = { h -> focusManager.clearFocus(); vm.go(Screen.Thread(h.acc, h.threadId)) },
        )
        // Fastmail's search is the classic one: no grouping, no filters, no AI; the Opensolr tools only with the index.
        if (!fastmail) Row(
            Modifier.fillMaxWidth().background(p.toolFill).readable().padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            com.opensolr.mail.ui.Dock(fill = false) {
            Box {
                IconAction(R.drawable.ic_group, active = groupBy.field != null) { showGroup = true }
                DropdownMenu(expanded = showGroup, onDismissRequest = { showGroup = false }, containerColor = p.paper) {
                    Text(stringResource(R.string.group_by), style = MaterialTheme.typography.labelSmall, color = p.muted, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                    MailSearch.GroupBy.entries.forEach { how ->
                        DropdownMenuItem(
                            text = { Text(stringResource(groupLabel(how)), style = MaterialTheme.typography.bodyLarge, fontWeight = if (how == groupBy) FontWeight.Bold else FontWeight.Medium, color = if (how == groupBy) p.accent else p.ink) },
                            leadingIcon = { if (how == groupBy) Icon(Icons.Filled.Check, null, tint = p.accent, modifier = Modifier.size(18.dp)) else Spacer(Modifier.size(18.dp)) },
                            onClick = { Haptics.tick(view, false); showGroup = false; groupPick = how; vm.prefs.groupBy = how.name },
                        )
                    }
                }
            }
            IconAction(R.drawable.ic_filters, active = filters.count > 0, badge = filters.count) { showFilters = true }
            IconToggle(R.drawable.ic_ai, stringResource(R.string.ai), ai && aiOk, enabled = aiOk) { ai = it; vm.prefs.aiSearch = it }
            IconToggle(R.drawable.ic_fresh, stringResource(R.string.fresh), fresh) { fresh = it; vm.prefs.freshSearch = it }
            // Lit when the reader has instructions of their own for the AI answer.
            if (aiOk) IconAction(R.drawable.ic_instructions, active = instructions.isNotBlank(), contentDescription = stringResource(R.string.ai_instructions)) { showInstructions = true }
            // Collapse / expand all, when the results have groups to fold: after the instructions, before help.
            if (groupBy.field != null) {
                val anyOpen = vm.anyUnfolded("search_folds", shownGroups.map { groupBy.name + ":" + it.value })
                IconAction(if (anyOpen) R.drawable.ic_collapse_all else R.drawable.ic_expand_all, active = false) { vm.foldAll("search_folds", anyOpen) }
            } else if (bestKeys != null) {
                val anyOpen = !bestFolded || !similarFolded
                IconAction(if (anyOpen) R.drawable.ic_collapse_all else R.drawable.ic_expand_all, active = false) {
                    if (bestFolded == anyOpen) vm.toggleFold("search_folds", BEST_KEY)
                    vm.setKeySet("search_open", if (anyOpen) openKeys - SIMILAR_KEY else openKeys + SIMILAR_KEY)
                }
            }
            if (!fastmail && r != null && r.total > 0) IconAction(R.drawable.ic_check, active = wholeSet, contentDescription = stringResource(R.string.select_all_results)) {
                if (wholeSet) { wholeSet = false; wholeResult = null }
                else {
                    selectedKeys = emptySet()
                    wholeBusy = true
                    vm.blocking = context.getString(R.string.whole_counting)
                    val text = submitted; val f = filters
                    vm.viewModelScopeLaunch {
                        try {
                            wholeResult = vm.search.search(text, f, MailSearch.GroupBy.NONE, rows = 1, wordsOnly = true)
                            wholeSet = true
                        } catch (e: Exception) {
                            vm.message = e.message ?: vm.text(R.string.err_generic)
                        } finally {
                            wholeBusy = false
                            vm.blocking = null
                        }
                    }
                }
            }
            IconAction(R.drawable.ic_help, active = false, contentDescription = stringResource(R.string.cd_search_help)) { showOperators = true }
            }
            Spacer(Modifier.weight(1f))
            r?.let { Text(String.format(Locale.US, "%,d", it.total), style = MaterialTheme.typography.labelSmall, color = p.muted) }
        }
        if (!fastmail) ActivePills(filters, ::facetColor, onChange = { filters = it })
        // What the plan stops right now: a closed index has no search, a spent AI allowance leaves words only.
        // Why this search runs on Fastmail when the Opensolr Index was chosen.
        if (closed || unreachable) {
            Text(
                stringResource(if (closed) R.string.fallback_closed else R.string.fallback_unreachable),
                style = MaterialTheme.typography.bodySmall, color = p.accent, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            )
        } else if (fastmail) Unit else if (limits != null && !limits.aiUsable) {
            Text(
                stringResource(if (limits.vectorAllowed) R.string.search_ai_off_quota else R.string.search_ai_off_plan),
                style = MaterialTheme.typography.bodySmall, color = p.accent, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            )
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = p.accent, trackColor = p.hairline) else Hairline()

        val groupLabels = shownGroups.map { groupValueLabel(groupBy, it.value, accounts) }
        val searchFolds = vm.keySet("search_folds")
        val hasAnswerCard = r != null && submitted.isNotBlank() && shownHits.isNotEmpty() && aiOk
        val hasEmpty = r != null && !loading && shownHits.isEmpty()
        // The rows the list shows, and the same rows for the fast scroller: one list, so both always agree.
        val hiddenNow = vm.hiddenThreads.toMap()
        val goneNow = gone.toMap()
        val listed = remember(shownHits, hiddenNow, goneNow) { shownHits.filter { hiddenNow[keyOf(it)] != true && goneNow[keyOf(it)] != true } }
        val best = remember(listed, bestKeys) { if (bestKeys == null) emptyList() else listed.filter { (it.acc + ":" + it.emailId) in bestKeys } }
        val similar = remember(listed, bestKeys) { if (bestKeys == null) emptyList() else listed.filter { (it.acc + ":" + it.emailId) !in bestKeys } }
        val bestLabel = stringResource(R.string.best_matches)
        val similarLabel = stringResource(R.string.also_similar)
        // Also similar is shown while it has rows or pages still to read; an empty last section is not.
        val showSimilar = similar.isNotEmpty() || (r != null && r.fetched + fetchedMore < r.total)
        val scrollIndex = remember(listed, bestKeys, bestFolded, similarFolded, showSimilar, shownGroups, groupBy, groupLabels, searchFolds, hasAnswerCard, error != null, hasEmpty, loadingMore) {
            val dayLabel = SimpleDateFormat("EEE, MM/dd/yyyy", Locale.getDefault())
            com.opensolr.mail.ui.ScrollIndex().apply {
                if (hasAnswerCard) row()
                if (error != null) row()
                if (hasEmpty) row()
                if (groupBy.field == null && bestKeys != null) {
                    head(bestLabel)
                    if (!bestFolded) best.forEach { h -> row(dayLabel.format(java.util.Date(h.received))) }
                    if (showSimilar) head(similarLabel)
                    if (showSimilar && !similarFolded) similar.forEach { h -> row(dayLabel.format(java.util.Date(h.received))) }
                } else if (groupBy.field == null) {
                    // Ranked results carry no headings; the day of each hit is its title.
                    listed.forEach { h -> row(dayLabel.format(java.util.Date(h.received))) }
                } else {
                    shownGroups.forEachIndexed { i, g ->
                        head(groupLabels[i])
                        if (!vm.isFolded("search_folds", groupBy.name + ":" + g.value)) {
                            rows(g.hits.size)
                            if (g.total > g.hits.size) row()
                        }
                    }
                }
                if (loadingMore) row()
                row()
            }
        }
        // Pulling down after a fallback asks the Opensolr Index again.
        com.opensolr.mail.ui.RefreshBox(refreshing = loading, onRefresh = { vm.stopAi(); if (unreachable) unreachable = false else run() }, modifier = Modifier.weight(1f)) {
        // Long press and drag selects every result between, as in Opensolr Photos.
        // Put together only once a drag asks for it.
        val dragOrder by lazy(LazyThreadSafetyMode.NONE) { buildList<Pair<Any, MailSearch.Hit>> {
            if (groupBy.field == null && bestKeys != null) {
                if (!bestFolded) best.forEach { add(("h:" + it.acc + ":" + it.emailId) to it) }
                if (!similarFolded) similar.forEach { add(("h:" + it.acc + ":" + it.emailId) to it) }
            } else if (groupBy.field == null) {
                listed.forEach { add(("h:" + it.acc + ":" + it.emailId) to it) }
            } else {
                shownGroups.forEach { g ->
                    val key = groupBy.name + ":" + g.value
                    if (!vm.isFolded("search_folds", key)) g.hits.filter { vm.hiddenThreads[keyOf(it)] != true && gone[keyOf(it)] != true }
                        .distinctBy { it.acc + ":" + it.messageId.ifEmpty { it.emailId } }
                        .forEach { add(("gh:$key:" + it.acc + ":" + it.emailId) to it) }
                }
            }
        }.filter { it.second.threadId.isNotEmpty() } }
        val dragHits by lazy(LazyThreadSafetyMode.NONE) { dragOrder.toMap() }
        LazyColumn(Modifier.fillMaxSize().dragSelect(
            listState,
            order = { dragOrder.map { it.first } },
            onStart = { k ->
                val h = dragHits[k] ?: return@dragSelect
                Haptics.tick(view, true)
                dragBase = selectedKeys
                dragOff = keyOf(h) in selectedKeys
                selectedKeys = if (dragOff) selectedKeys - keyOf(h) else selectedKeys + keyOf(h)
            },
            onRange = { ks ->
                val base = dragBase ?: return@dragSelect
                val picked = ks.mapNotNull { dragHits[it]?.let(::keyOf) }
                Haptics.tick(view, false)
                selectedKeys = if (dragOff) base - picked.toSet() else base + picked
            },
            onEnd = { dragBase = null },
        ), contentPadding = sides(), state = listState) {
            if (hasAnswerCard) item(key = "ai", contentType = "ai") {
                // The answer shown belongs to the question typed now; another question offers a new one.
                val mine = vm.aiQuestion == submitted
                AnswerCard(if (mine) vm.aiText else null, mine && vm.aiRunning, if (mine) vm.aiRefs else emptyList(), onRef = { vm.openAnswerRef(view.context, it) }, onClose = { vm.stopAi() }) {
                    // The first rows of the list on screen, in their order, go to the answer: nothing else.
                    val res = r ?: return@AnswerCard
                    val rows = if (groupBy.field != null) shownGroups.flatMap { it.hits } else shownHits
                    val byId = res.docs.associateBy { it.id }
                    val top = rows.distinctBy { it.acc + ":" + it.threadId.ifEmpty { it.emailId } }
                        .mapNotNull { byId[it.docId] }.take(MailSearch.ANSWER_ROWS)
                    vm.askAi(submitted, top, res.highlights)
                }
            }
            error?.let { e -> item(key = "err", contentType = "note") { Text(e, style = MaterialTheme.typography.bodyMedium, color = p.accent, modifier = Modifier.padding(16.dp)) } }
            if (r != null && !loading && shownHits.isEmpty()) item(key = "empty", contentType = "note") {
                Text(stringResource(R.string.empty_view), style = MaterialTheme.typography.bodyMedium, color = p.muted, modifier = Modifier.padding(24.dp))
            }
            if (groupBy.field == null && bestKeys != null) {
                item(key = "g:best", contentType = "head") { Box(itemMotion()) { GroupHeader(bestLabel, best.size.toLong(), !bestFolded) { vm.toggleFold("search_folds", BEST_KEY) } } }
                if (!bestFolded) items(best, key = { "h:" + it.acc + ":" + it.emailId }, contentType = ::hitType) { h -> Box(itemMotion()) { ActionHit(h) } }
                if (showSimilar) item(key = "g:similar", contentType = "head") {
                    Box(itemMotion()) {
                        GroupHeader(similarLabel, similar.size.toLong(), !similarFolded) {
                            vm.setKeySet("search_open", if (similarFolded) openKeys + SIMILAR_KEY else openKeys - SIMILAR_KEY)
                        }
                    }
                }
                if (!similarFolded) items(similar, key = { "h:" + it.acc + ":" + it.emailId }, contentType = ::hitType) { h -> Box(itemMotion()) { ActionHit(h) } }
            } else if (groupBy.field == null) {
                items(listed, key = { "h:" + it.acc + ":" + it.emailId }, contentType = ::hitType) { h -> Box(itemMotion()) { ActionHit(h) } }
            } else {
                shownGroups.forEach { g ->
                    val key = groupBy.name + ":" + g.value
                    val folded = vm.isFolded("search_folds", key)
                    item(key = "g:$key", contentType = "head") {
                        Box(itemMotion()) { GroupHeader(groupValueLabel(groupBy, g.value, accounts), g.total, !folded) { vm.toggleFold("search_folds", key) } }
                    }
                    if (!folded) {
                        items(g.hits.filter { vm.hiddenThreads[keyOf(it)] != true && gone[keyOf(it)] != true }.distinctBy { it.acc + ":" + it.messageId.ifEmpty { it.emailId } }, key = { "gh:$key:" + it.acc + ":" + it.emailId }, contentType = ::hitType) { h -> Box(itemMotion()) { ActionHit(h) } }
                        if (g.total > g.hits.size) item(key = "more:$key", contentType = "more") {
                            val morePress = com.opensolr.mail.ui.rememberPress()
                            Text(
                                stringResource(R.string.show_all_n, String.format(Locale.US, "%,d", g.total)),
                                style = MaterialTheme.typography.labelLarge, color = morePress.tint(p.accent),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).tile(morePress) {
                                    Haptics.tick(view, false)
                                    val field = groupBy.field ?: return@tile
                                    filters = if (field == "month_s" || field == "day_s") filters.copy(dates = rangeOf(field, g.value))
                                    else filters.toggled(groupFacet(field), g.value)
                                    groupPick = MailSearch.GroupBy.BEST
                                    vm.prefs.groupBy = groupPick.name
                                }.padding(horizontal = 16.dp, vertical = 10.dp),
                            )
                        }
                    }
                }
            }
            if (loadingMore) item(key = "loading", contentType = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp), color = p.accent, trackColor = p.hairline) }
            item(key = "end", contentType = "end") { Spacer(Modifier.height(bottomInset())) }
        }
        FastScroller(listState, scrollIndex, minItems = 10)
        }
        wholeResult?.takeIf { wholeSet }?.let { w ->
            // The whole result set: its count, and the two actions that make sense on thousands at once.
            Column(Modifier.fillMaxWidth().background(p.dockFill).padding(horizontal = 12.dp, vertical = 8.dp)) {
                com.opensolr.mail.ui.Hairline()
                Text(stringResource(R.string.whole_set_count, String.format(Locale.US, "%,d", w.total)), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = p.ink, modifier = Modifier.padding(vertical = 8.dp))
                com.opensolr.mail.ui.AccentButton(stringResource(R.string.whole_move_to), { wholePick = true }, modifier = Modifier.fillMaxWidth(), enabled = !wholeBusy, icon = R.drawable.ic_archive)
            }
        }
        // Where to: every folder any mailbox has; each message goes to that folder in its own mailbox.
        if (wholePick) {
            val picks = remember { vm.folderPicks() }
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { wholePick = false },
                title = { Text(stringResource(R.string.whole_move_to)) },
                text = {
                    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        Text(stringResource(R.string.whole_move_note), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = p.muted)
                        Spacer(Modifier.height(8.dp))
                        picks.forEach { pick ->
                            val press = com.opensolr.mail.ui.rememberPress()
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 3.dp).tile(press) { Haptics.tick(view, false); wholePick = false; wholeAsk = pick }.padding(horizontal = 12.dp, vertical = 11.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(Modifier.size(12.dp).background(folderColor(pick.role, pick.name), androidx.compose.foundation.shape.CircleShape))
                                Spacer(Modifier.width(10.dp))
                                Text(pick.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = press.tint(p.ink))
                            }
                        }
                    }
                },
                confirmButton = {
                    com.opensolr.mail.ui.DialogDock {
                        com.opensolr.mail.ui.DialogButton(stringResource(R.string.cancel), { wholePick = false })
                    }
                },
                containerColor = p.paper, titleContentColor = p.ink, textContentColor = p.ink,
            )
        }
        wholeAsk?.let { pick ->
            val total = wholeResult?.total ?: 0L
            val junk = pick.role == "junk"
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { wholeAsk = null },
                title = { Text(stringResource(R.string.whole_move_title, String.format(Locale.US, "%,d", total), pick.name)) },
                text = { Text(stringResource(if (junk) R.string.whole_junk_text else R.string.whole_move_text, pick.name)) },
                confirmButton = {
                    com.opensolr.mail.ui.DialogDock {
                        com.opensolr.mail.ui.DialogButton(stringResource(R.string.cancel), { wholeAsk = null })
                    com.opensolr.mail.ui.DialogButton(stringResource(R.string.whole_move_go), {
                        wholeAsk = null
                        val params = wholeResult?.params.orEmpty()
                        wholeBusy = true
                        vm.blocking = context.getString(R.string.whole_working)
                        vm.viewModelScopeLaunch {
                            try {
                                val n = vm.mailBulk(pick, params, total)
                                vm.message = context.getString(R.string.whole_move_done, String.format(Locale.US, "%,d", n), pick.name)
                                wholeSet = false; wholeResult = null
                                run()
                            } catch (e: Exception) {
                                vm.message = e.message ?: vm.text(R.string.err_generic)
                            } finally {
                                wholeBusy = false
                                vm.blocking = null
                            }
                        }
                    }, accent = true, heavy = true)
                    }
                },
                containerColor = p.paper, titleContentColor = p.ink, textContentColor = p.ink,
            )
        }
        val acting by remember(hitOf) { derivedStateOf { !wholeSet && selectedKeys.any { it in hitOf } } }
        Alone { if (acting) {
            // Plain values: an action runs on after the selection is cleared, with what they were when it was asked for.
            val anyUnread = remember(hitOf) { derivedStateOf { selectedKeys.any { k -> hitOf[k]?.let { !seenOf(it) } == true } } }.value
            val anyUnflagged = remember(hitOf) { derivedStateOf { selectedKeys.any { k -> hitOf[k]?.let { !flaggedOf(it) } == true } } }.value
            val anyOutOfJunk = remember(hitOf) { derivedStateOf { selectedKeys.any { k -> k in hitOf && binOf[k] != "junk" } } }.value
            // The one bin everything selected lies in; empty when it lies in none, null when not all in the same place.
            val oneBin = remember(hitOf) { derivedStateOf {
                val here = selectedKeys.asSequence().filter { it in hitOf }.map { binOf[it].orEmpty() }
                here.firstOrNull()?.takeIf { first -> here.all { it == first } }
            } }.value
            fun each(rows: List<com.opensolr.mail.data.ThreadRow>, block: suspend (String, List<String>) -> Unit) {
                vm.blocking = context.getString(R.string.whole_working)
                vm.viewModelScopeLaunch { try { vm.holdThreads(rows); rows.groupBy { it.acc }.forEach { (acc, rs) -> block(acc, vm.threadIds(acc, rs)) } } finally { vm.blocking = null } }
            }
            SelectionBar(
                count = { selectedRows().size }, inBins = { selectedRows().count { binOf[it.acc + ":" + it.threadId] != null } }, flagging = anyUnflagged,
                onRead = { val rows = selectedRows(); rows.forEach { seenNow[it.acc + ":" + it.threadId] = anyUnread }; each(rows) { acc, ids -> vm.setSeen(acc, ids, anyUnread) }; selectedKeys = emptySet() },
                readIcon = if (anyUnread) R.drawable.ic_check else R.drawable.ic_unread,
                readLabel = if (anyUnread) R.string.tool_read else R.string.tool_unread,
                onFlag = { val rows = selectedRows(); rows.forEach { flagNow[it.acc + ":" + it.threadId] = anyUnflagged }; each(rows) { acc, ids -> vm.setFlagged(acc, ids, anyUnflagged) }; selectedKeys = emptySet() },
                onArchive = { val rows = selectedRows(); gone.putAll(rows.associate { (it.acc + ":" + it.threadId) to true }); each(rows) { acc, ids -> vm.archive(acc, ids) }; selectedKeys = emptySet() },
                onDelete = {
                    // What is already in Trash stays where it is; only when everything selected is in a bin is it deleted for good.
                    val picked = selectedRows()
                    val rows = picked.filter { binOf[it.acc + ":" + it.threadId] != "trash" }.ifEmpty { picked }
                    gone.putAll(rows.associate { (it.acc + ":" + it.threadId) to true })
                    vm.blocking = context.getString(R.string.whole_working)
                    vm.viewModelScopeLaunch { try { vm.deleteMany(rows, ::viewOf) } finally { vm.blocking = null } }
                    selectedKeys = emptySet()
                },
                // Forwarding is for a few conversations, never a whole result set.
                onForward = { val rows = selectedRows(); if (rows.size > FORWARD_MAX) vm.message = context.getString(R.string.forward_limit, FORWARD_MAX) else { vm.forwardSelected(rows); selectedKeys = emptySet() } },
                // What is already in Junk stays; the rest is reported.
                onJunk = if (anyOutOfJunk) ({
                    val rows = selectedRows().filter { binOf[it.acc + ":" + it.threadId] != "junk" }
                    gone.putAll(rows.associate { (it.acc + ":" + it.threadId) to true })
                    vm.reportJunkRows(rows); selectedKeys = emptySet()
                }) else null,
                // Results that all lie in Trash, or all in Junk, can go back to the Inbox, as from those folders.
                restoreLabel = oneBin?.let {
                    when (it) { "junk" -> R.string.not_junk; "trash" -> R.string.move_to_inbox; else -> null }
                },
                onRestore = {
                    val rows = selectedRows()
                    val notJunk = rows.all { binOf[it.acc + ":" + it.threadId] == "junk" }
                    // Where each lies now: only what is in that bin goes back, whatever the rows say once they are drawn again.
                    val from = rows.associate { (it.acc + ":" + it.threadId) to viewOf(it) }
                    vm.blocking = context.getString(R.string.whole_working)
                    vm.viewModelScopeLaunch { try { vm.holdThreads(rows); rows.groupBy { it.acc }.forEach { (acc, rs) -> vm.restoreToInbox(acc, vm.threadIds(acc, rs) { from[it.acc + ":" + it.threadId] }, notJunk) } } finally { vm.blocking = null } }
                    rows.forEach { binOf.remove(it.acc + ":" + it.threadId) }
                    selectedKeys = emptySet()
                },
            )
        } }
    }
    confirmDelete?.let { row ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.confirm_delete_title)) },
            text = { Text(stringResource(if (viewOf(row) != null) R.string.confirm_delete_forever else R.string.confirm_delete_trash)) },
            confirmButton = {
                com.opensolr.mail.ui.DialogDock {
                    com.opensolr.mail.ui.DialogButton(stringResource(R.string.cancel), { confirmDelete = null })
                com.opensolr.mail.ui.DialogButton(stringResource(R.string.delete), {
                    confirmDelete = null
                    val k = row.acc + ":" + row.threadId
                    gone[k] = true
                    vm.deleteWithUndo(row, viewOf(row)) { gone.remove(k) }
                }, accent = true, heavy = true)
                }
            },
            containerColor = p.paper, titleContentColor = p.ink, textContentColor = p.muted,
        )
    }

    if (showOperators) SearchOperatorsDialog(onDismiss = { showOperators = false })
    if (showInstructions) InstructionsDialog(instructions, onSave = { text ->
        vm.prefs.aiInstructions = text
        instructions = vm.prefs.aiInstructions
        showInstructions = false
    }, onDismiss = { showInstructions = false })

    // A field with a filter on it keeps the values it showed before the filter: the hybrid query's candidates are
    // fixed once, so the index cannot count the other values of that field any more, and a chosen value must stay
    // on screen to be un-chosen.
    val facetMemory = remember { mutableStateMapOf<String, List<MailSearch.Facet>>() }
    LaunchedEffect(r) { r?.facets?.forEach { (f, list) -> if (filters.facets[f].isNullOrEmpty() && list.isNotEmpty()) facetMemory[f] = list } }
    if (showFilters) {
        val sheetFacets = r?.facets.orEmpty().mapValues { (f, list) ->
            val shown = if (filters.facets[f].isNullOrEmpty()) list else (facetMemory[f] ?: list).map { known -> list.firstOrNull { it.value == known.value } ?: known }
            // Folders: every role folder of the mailboxes is always offered (Junk, Trash, Archive…), at zero when the search found nothing in it.
            if (f != "mailbox_name_ss") shown
            else shown + roleFolders.filter { n -> shown.none { it.value.equals(n, ignoreCase = true) } }.map { MailSearch.Facet(it, 0) }
        }
        FilterSheet(
            facets = sheetFacets, current = filters, total = r?.total ?: 0, accounts = accounts.map { it.username },
            open = zonesOpen, colorOf = ::facetColor, onToggle = { vm.toggleKey("filter_zones", it) }, onAll = { vm.setKeySet("filter_zones", it) }, onChange = { filters = it }, onDismiss = { showFilters = false },
        )
    }
}

/** The reader's own instructions for the AI answer: saved on this phone, empty until written. */
@Composable
private fun InstructionsDialog(current: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val p = LocalPalette.current
    var text by remember { mutableStateOf(current) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(R.string.ai_instructions))
                Text(stringResource(R.string.ai_instructions_sub), style = MaterialTheme.typography.bodyMedium, color = p.muted)
            }
        },
        text = {
            com.opensolr.mail.ui.OutlinedTextBox(
                value = text, onValueChange = { text = it.take(2000) },
                placeholder = { Text(stringResource(R.string.ai_instructions_hint), color = p.muted) },
                minLines = 4, maxLines = 10,
                keyboardOptions = KeyboardOptions(capitalization = androidx.compose.ui.text.input.KeyboardCapitalization.Sentences),
                colors = androidx.compose.material3.OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = p.accent, unfocusedBorderColor = p.hairline, cursorColor = p.accent,
                    focusedTextColor = p.ink, unfocusedTextColor = p.ink,
                ),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            com.opensolr.mail.ui.DialogDock {
                if (current.isNotBlank()) com.opensolr.mail.ui.DialogButton(stringResource(R.string.clear), { onSave("") })
                com.opensolr.mail.ui.DialogButton(stringResource(R.string.cancel), onDismiss)
                com.opensolr.mail.ui.DialogButton(stringResource(R.string.save), { onSave(text) }, accent = true)
            }
        },
        containerColor = p.paper, titleContentColor = p.ink, textContentColor = p.ink,
    )
}

/** The same Search Operators help as on search.opensolr.com and in Opensolr Photos; the syntax itself is untranslated. */
@Composable
private fun SearchOperatorsDialog(onDismiss: () -> Unit) {
    val p = LocalPalette.current
    val code = androidx.compose.ui.text.SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, color = p.accent, fontWeight = FontWeight.SemiBold)

    @Composable
    fun Heading(label: String, syntax: String?) {
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                append(label)
                if (syntax != null) { append("  "); pushStyle(code); append(syntax); pop() }
            },
            style = MaterialTheme.typography.labelLarge, color = p.ink,
        )
    }

    @Composable
    fun Line(lead: String?, syntax: String, rest: String) {
        Text(
            androidx.compose.ui.text.buildAnnotatedString {
                if (lead != null) { append(lead); append(" ") }
                pushStyle(code); append(syntax); pop()
                append("  ")
                append(rest)
            },
            style = MaterialTheme.typography.bodyMedium, color = p.muted,
        )
    }

    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(stringResource(R.string.ops_title))
                Text(stringResource(R.string.ops_sub), style = MaterialTheme.typography.bodyMedium, color = p.muted)
            }
        },
        text = {
            val example = stringResource(R.string.ops_example)
            val phraseToo = stringResource(R.string.ops_phrase_too)
            // Each operator folds under its own heading, all folded at first: the list reads at a glance.
            var open by remember { mutableStateOf(setOf<String>()) }
            val view = androidx.compose.ui.platform.LocalView.current
            @Composable
            fun Section(key: String, label: String, syntax: String?, body: @Composable () -> Unit) {
                val on = key in open
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier.fillMaxWidth().clickable { com.opensolr.mail.ui.Haptics.tick(view, false); open = if (on) open - key else open + key }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (on) androidx.compose.material.icons.Icons.Filled.KeyboardArrowDown else androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null, tint = p.accent, modifier = Modifier.size(20.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Heading(label, syntax)
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = on,
                        enter = androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(200)) + androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(200)),
                        exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(160)) + androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)),
                    ) {
                        Column(Modifier.padding(start = 26.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { body() }
                    }
                    com.opensolr.mail.ui.Hairline()
                }
            }
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Section("phrase", stringResource(R.string.ops_phrase_h), "\"word1 word2\"") {
                    Text(stringResource(R.string.ops_phrase_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    Line(example, "\"purchase order\"", stringResource(R.string.ops_phrase_ex))
                    Text(stringResource(R.string.ops_phrase_ai), style = MaterialTheme.typography.bodyMedium, color = p.muted)
                }
                Section("required", stringResource(R.string.ops_req_h), "+word") {
                    Text(stringResource(R.string.ops_req_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    Line(example, "+invoice hosting march", stringResource(R.string.ops_req_ex))
                    Line(phraseToo, "+\"purchase order\"", stringResource(R.string.ops_req_phrase))
                }
                Section("excluded", stringResource(R.string.ops_exc_h), "-word") {
                    Text(stringResource(R.string.ops_exc_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    Line(example, "invoice -newsletter", stringResource(R.string.ops_exc_ex))
                    Line(phraseToo, "-\"order confirmation\"", stringResource(R.string.ops_exc_phrase))
                }
                Section("combine", stringResource(R.string.ops_comb_h), null) {
                    Text(stringResource(R.string.ops_comb_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    Line(example, "+invoice +\"purchase order\" -newsletter", stringResource(R.string.ops_comb_ex))
                }
                Section("time", stringResource(R.string.ops_time_h), null) {
                    Text(stringResource(R.string.ops_time_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    Text(stringResource(R.string.ops_time_list), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                    val lastMonth = java.time.LocalDate.now().minusMonths(1).format(java.time.format.DateTimeFormatter.ofPattern("MMMM yyyy", java.util.Locale.US))
                    Line(example, stringResource(R.string.ops_time_query), stringResource(R.string.ops_time_ex, lastMonth))
                    if (java.util.Locale.getDefault().language != "en") Text(stringResource(R.string.ops_time_en), style = MaterialTheme.typography.bodyMedium, color = p.muted)
                }
                Section("why", stringResource(R.string.ops_why_h), null) {
                    Text(stringResource(R.string.ops_why_b), style = MaterialTheme.typography.bodyMedium, color = p.ink)
                }
            }
        },
        confirmButton = {
            com.opensolr.mail.ui.DialogDock {
                com.opensolr.mail.ui.DialogButton(stringResource(R.string.ops_close), onDismiss, accent = true)
            }
        },
        containerColor = p.paper,
        titleContentColor = p.ink,
        textContentColor = p.ink,
    )
}

private const val FORWARD_MAX = 10
private const val BEST_KEY = "BEST:best"
private const val SIMILAR_KEY = "similar"
private const val MIN_HITS_TO_CUT = 8
private const val MIN_BEST_MATCHES = 3
private const val ALSO_SIMILAR_SHARE = 0.6

/** Where Best matches end, as in Opensolr Photos: the biggest fall in score below [ALSO_SIMILAR_SHARE] of the best; none for a short list. */
private fun scoreCut(hits: List<MailSearch.Hit>): Int? {
    if (hits.size < MIN_HITS_TO_CUT) return null
    val top = hits.first().score
    if (top <= 0.0) return null
    var cut = -1
    var biggest = 0.0
    for (i in MIN_BEST_MATCHES until hits.size) {
        val fall = hits[i - 1].score - hits[i].score
        if (fall > biggest && hits[i].score < top * ALSO_SIMILAR_SHARE) {
            biggest = fall
            cut = i
        }
    }
    return cut.takeIf { it > 0 }
}

private fun groupLabel(g: MailSearch.GroupBy): Int = when (g) {
    MailSearch.GroupBy.BEST -> R.string.best_matches
    MailSearch.GroupBy.NONE -> R.string.group_none
    MailSearch.GroupBy.DATE -> R.string.group_month
    MailSearch.GroupBy.DAY -> R.string.group_day
    MailSearch.GroupBy.SENDER -> R.string.group_sender
    MailSearch.GroupBy.COMPANY -> R.string.group_company
    MailSearch.GroupBy.ACCOUNT -> R.string.group_account
}

/** Code spans and links already in an answer. */
private val LEFT_ALONE = Regex("`[^`]*`|\\[[^\\]]*\\]\\([^)]*\\)")

/** What each name of [refs] is found by, with its place in the list: the longest first, so a file name wins over a subject inside it. */
private fun refNames(refs: List<MailSearch.AnswerRef>): List<Pair<Int, Regex>> =
    refs.indices.sortedByDescending { refs[it].label.length }.map { it to Regex(Regex.escape(refs[it].label), RegexOption.IGNORE_CASE) }

/**
 * [text] with every mention of a name in [refs] (from [refNames]) turned into a "ref:n" link; code spans and links
 * already in the text are left alone.
 */
private fun linkRefs(text: String, refs: List<Pair<Int, Regex>>): String {
    if (refs.isEmpty()) return text
    val taken = ArrayList<IntRange>()
    LEFT_ALONE.findAll(text).forEach { taken += it.range }
    val hits = ArrayList<Pair<IntRange, Int>>()
    refs.forEach { (i, name) ->
        name.findAll(text).forEach { m ->
            if (taken.none { it.first <= m.range.last && m.range.first <= it.last }) {
                taken += m.range
                hits += m.range to i
            }
        }
    }
    if (hits.isEmpty()) return text
    val out = StringBuilder()
    var at = 0
    hits.sortedBy { it.first.first }.forEach { (r, i) ->
        out.append(text, at, r.first).append('[').append(text, r.first, r.last + 1).append("](ref:").append(i).append(')')
        at = r.last + 1
    }
    return out.append(text.substring(at)).toString()
}

/** The facet a group's "show all" filters on. */
private fun groupFacet(field: String): String = when (field) {
    "from_domain_s" -> "domains_ss"
    else -> field
}

private fun rangeOf(field: String, value: String): MailSearch.DateRange? = runCatching {
    val utc = TimeZone.getTimeZone("UTC")
    if (field == "day_s") {
        val d = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = utc }.parse(value)!!.time
        MailSearch.DateRange(d, d)
    } else {
        val from = SimpleDateFormat("yyyy-MM", Locale.US).apply { timeZone = utc }.parse(value)!!.time
        val c = java.util.Calendar.getInstance(utc).apply { timeInMillis = from; add(java.util.Calendar.MONTH, 1); add(java.util.Calendar.DAY_OF_MONTH, -1) }
        MailSearch.DateRange(from, c.timeInMillis)
    }
}.getOrNull()

@Composable
private fun groupValueLabel(g: MailSearch.GroupBy, value: String, accounts: List<com.opensolr.mail.data.MailAccount>): String = when (g) {
    MailSearch.GroupBy.DATE -> runCatching {
        val d = SimpleDateFormat("yyyy-MM", Locale.US).parse(value)!!
        SimpleDateFormat("LLLL yyyy", Locale.getDefault()).format(d).replaceFirstChar { it.uppercase() }
    }.getOrDefault(value)
    MailSearch.GroupBy.DAY -> runCatching {
        SimpleDateFormat("MM/dd/yyyy", Locale.US).format(SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(value)!!)
    }.getOrDefault(value)
    MailSearch.GroupBy.SENDER -> knownNames[value]?.let { "$it ($value)" } ?: value.ifBlank { stringResource(R.string.no_sender) }
    else -> value.ifBlank { stringResource(R.string.no_sender) }
}

@Composable
internal fun IconAction(icon: Int, active: Boolean, badge: Int = 0, contentDescription: String? = null, onClick: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val press = com.opensolr.mail.ui.rememberPress()
    Box(
        Modifier.padding(if (com.opensolr.mail.ui.LocalDock.current) androidx.compose.foundation.layout.PaddingValues(2.dp) else androidx.compose.foundation.layout.PaddingValues(end = 4.dp)).size(36.dp).tile(press, rim = if (active) p.accent else null) { Haptics.tick(view, false); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription, tint = press.tint(if (active) p.accent else p.ink), modifier = Modifier.size(22.dp))
        if (badge > 0) Text(
            "$badge", style = MaterialTheme.typography.labelSmall, color = p.onAccentFill,
            modifier = Modifier.align(Alignment.TopEnd).background(p.accentFill, Corner).padding(horizontal = 3.dp),
        )
    }
}

/** An icon switch for AI and Fresh: filled in the accent when on. */
@Composable
private fun IconToggle(icon: Int, label: String, on: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    // Greyed out and inert when the plan does not allow it.
    val press = com.opensolr.mail.ui.rememberPress()
    Box(
        Modifier.padding(if (com.opensolr.mail.ui.LocalDock.current) androidx.compose.foundation.layout.PaddingValues(2.dp) else androidx.compose.foundation.layout.PaddingValues(end = 4.dp)).size(36.dp).alpha(if (enabled) 1f else 0.35f)
            .tile(press, enabled, fill = if (on) p.accentFill else null, rim = if (on) p.accentFill else null, solid = on) { Haptics.toggle(view, !on); onChange(!on) },
        contentAlignment = Alignment.Center,
    ) { Icon(painterResource(icon), label, tint = press.tint(if (on) p.onAccentFill else p.ink, solid = on), modifier = Modifier.size(22.dp)) }
}

@Composable
private fun ActivePills(filters: MailSearch.Filters, colorOf: (String, String) -> Color?, onChange: (MailSearch.Filters) -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val pills = buildList<Triple<String, MailSearch.Filters, Color?>> {
        filters.facets.forEach { (field, values) -> values.forEach { v -> add(Triple(facetValueLabel(field, v), filters.toggled(field, v), colorOf(field, v))) } }
        filters.dates?.let {
            val day = SimpleDateFormat("MM/dd/yyyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            add(Triple(day.format(it.from) + " – " + day.format(it.to), filters.copy(dates = null), null))
        }
        if (filters.unread) add(Triple(stringResource(R.string.unread), filters.copy(unread = false), null))
        if (filters.flagged) add(Triple(stringResource(R.string.flagged), filters.copy(flagged = false), null))
        if (filters.answered) add(Triple(stringResource(R.string.f_answered), filters.copy(answered = false), null))
        if (filters.attachments) add(Triple(stringResource(R.string.with_attachments), filters.copy(attachments = false), null))
        if (filters.attachmentText) add(Triple(stringResource(R.string.f_attachment_text), filters.copy(attachmentText = false), null))
    }
    if (pills.isEmpty()) return
    Row(Modifier.fillMaxWidth().background(p.toolFill).horizontalScroll(rememberScrollState()).padding(start = 10.dp, end = 10.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        pills.forEach { (label, without, tint) ->
            val press = com.opensolr.mail.ui.rememberPress()
            val on = press.tint(if (tint != null) Color(0xFFFFFFFF) else p.onAccentFill, solid = true)
            Row(
                Modifier.tile(press, fill = tint ?: p.accentFill, rim = tint ?: p.accentFill, solid = true) { Haptics.tick(view, false); onChange(without) }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = on, maxLines = 1)
                Spacer(Modifier.width(6.dp))
                Icon(painterResource(R.drawable.ic_close), null, tint = on, modifier = Modifier.size(14.dp))
            }
        }
    }
}

/** The names behind addresses, from the last search; used to label the From, To and sender groups. */
private var knownNames: Map<String, String> = emptyMap()

@Composable
private fun facetValueLabel(field: String, value: String): String = when (field) {
    "from_s", "to_ss" -> knownNames[value]?.let { "$it ($value)" } ?: value
    "weekday_i" -> value.toIntOrNull()?.let { DateFormatSymbols.getInstance().weekdays.getOrNull(it) } ?: value
    "attachment_ext_ss" -> "." + value
    else -> value
}

private fun facetTitle(field: String): Int = when (field) {
    "from_s" -> R.string.f_from
    "to_ss" -> R.string.f_to
    "domains_ss" -> R.string.f_companies
    "account_email_s" -> R.string.f_accounts
    "mailbox_name_ss" -> R.string.f_folders
    "year_i" -> R.string.f_year
    "attachment_ext_ss" -> R.string.f_attachment_types
    "weekday_i" -> R.string.f_weekday
    else -> R.string.filters
}

@Composable
private fun GroupHeader(label: String, total: Long, open: Boolean, onToggle: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).band(p.groupFill, p.groupRim)
            .clickable { Haptics.tick(view, false); onToggle() }.padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            if (open) Icons.Filled.KeyboardArrowDownCompat else Icons.Filled.KeyboardArrowRightCompat,
            null, tint = p.accent, modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.titleSmall, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(String.format(Locale.US, "%,d", total), style = MaterialTheme.typography.labelSmall, color = p.muted)
    }
}

/** What a row is built of, for the list to fill one that left the screen with the next one: a conversation of several is a stack. */
private fun hitType(h: MailSearch.Hit): String = if (h.threadCount < 2) "row" else "stack"

@Composable
@OptIn(ExperimentalFoundationApi::class)
private fun HitRow(vm: AppViewModel, h: MailSearch.Hit, folders: List<Pair<String, Color>>, multi: Boolean, color: Int?, selected: Boolean, onClick: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val lines = remember { vm.prefs.previewLines }
    Column(Modifier.fillMaxWidth()) {
    // A conversation of several messages is drawn as a stack of cards.
    com.opensolr.mail.ui.StackCard(h.threadCount, if (selected) p.chip else if (h.flagged) p.flagFill else if (!h.seen) com.opensolr.mail.ui.unreadFill() else p.paper) {
    // The sender is the blackest, boldest line, the subject second, the body lines last in plain muted text;
    // unread adds an accent edge, a large dot and a darker semibold subject.
    val edge = if (selected || !h.seen) 5.dp else 3.dp
    Row(
        Modifier.fillMaxWidth().sideStripe(if (selected) p.accent else if (multi && color != null) Color(color) else if (!h.seen) p.accent else Color.Transparent, edge)
            .combinedClickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(Modifier.width(edge))
        Spacer(Modifier.width(9.dp))
        if (selected) Box(Modifier.size(40.dp).background(p.accentFill, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_check), null, tint = p.onAccentFill, modifier = Modifier.size(22.dp))
        } else Avatar(if (h.from == h.fromEmail) "" else h.from, h.fromEmail)
        Column(Modifier.weight(1f).padding(start = 10.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (!h.seen) { com.opensolr.mail.ui.UnreadDot(12.dp); Spacer(Modifier.width(7.dp)) }
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(h.from, style = com.opensolr.mail.ui.listSenderStyle(!h.seen), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    com.opensolr.mail.ui.CountBadge(h.threadCount)
                }
                Spacer(Modifier.width(6.dp))
                Text(fmtDate(h.received), style = MaterialTheme.typography.bodySmall, color = if (h.seen) p.muted else p.accent, fontWeight = if (h.seen) null else FontWeight.Bold)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(h.subject.ifBlank { stringResource(R.string.no_subject) }, style = com.opensolr.mail.ui.listSubjectStyle(!h.seen), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (h.hasAttachment) com.opensolr.mail.ui.AttachBadge()
                if (h.flagged) com.opensolr.mail.ui.FlagBadge()
            }
            Row(verticalAlignment = Alignment.Top) {
                // The folders the message lies in, ahead of its words, each in its own colour.
                folders.take(2).forEach { (name, bg) ->
                    Text(
                        name, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFFFFFFF), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 110.dp).background(bg, Corner).padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Text(remember(h.snippet) { highlighted(h.snippet) }, style = com.opensolr.mail.ui.listBodyStyle(), maxLines = lines, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
    }
    }
    Hairline()
    }
}

/** The order of the filter zones in the sheet. */
private val ZONE_ORDER = listOf("year_i", "dates", "mailbox_name_ss", "account_email_s", "attachment_ext_ss", "is", "from_s", "to_ss", "domains_ss", "weekday_i")

/** Folder colours: the same for a role in every account, a steady one per name for the rest; all dark enough for white text. */
private fun folderColor(role: String?, name: String): Color = when (role ?: name.lowercase().let { n ->
    when (n) { "inbox" -> "inbox"; "sent", "sent items", "sent mail" -> "sent"; "archive" -> "archive"; "drafts" -> "drafts"; "trash", "deleted items" -> "trash"; "spam", "junk", "junk mail" -> "junk"; else -> null }
}) {
    "inbox" -> Color(0xFF1D4ED8)
    "sent" -> Color(0xFF047857)
    "archive" -> Color(0xFF6D28D9)
    "drafts" -> Color(0xFFB45309)
    "trash" -> Color(0xFFB91C1C)
    "junk" -> Color(0xFF475569)
    else -> FOLDER_COLORS[Math.floorMod(name.lowercase().hashCode(), FOLDER_COLORS.size)]
}

private val FOLDER_COLORS = listOf(
    Color(0xFF0E7490), Color(0xFFBE185D), Color(0xFF4D7C0F), Color(0xFF9A3412), Color(0xFF86198F), Color(0xFF854D0E), Color(0xFF155E75), Color(0xFF3730A3),
)

@Composable
private fun AnswerCard(
    answer: String?,
    answering: Boolean,
    refs: List<MailSearch.AnswerRef>,
    onRef: (MailSearch.AnswerRef) -> Unit,
    onClose: () -> Unit,
    onAsk: () -> Unit,
) {
    val p = LocalPalette.current
    val view = LocalView.current
    Column(Modifier.fillMaxWidth().padding(10.dp).background(p.band, Corner).border(1.dp, p.hairline, Corner).padding(12.dp)) {
        if (answer == null && !answering) {
            val press = com.opensolr.mail.ui.rememberPress()
            Row(
                Modifier.tile(press, rim = p.accent) { Haptics.tick(view, true); onAsk() }.padding(horizontal = 12.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(painterResource(R.drawable.ic_ask), null, tint = press.tint(p.accent), modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.ask_answer), style = MaterialTheme.typography.labelLarge, color = press.tint(p.accent))
            }
        } else {
            // Regenerate asks again over the same results; close stops the answer and clears it.
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.answer).uppercase(), style = MaterialTheme.typography.labelMedium, color = p.muted, modifier = Modifier.weight(1f))
                IconBtn(R.drawable.ic_idx_reload, onAsk, strong = true, contentDescription = stringResource(R.string.regenerate))
                IconBtn(R.drawable.ic_close, onClose, contentDescription = stringResource(R.string.ops_close))
            }
            Spacer(Modifier.height(2.dp))
            if (answer.isNullOrBlank()) Text(stringResource(R.string.thinking), style = MaterialTheme.typography.bodyMedium, color = p.muted)
            else {
                // The attachments and subjects the answer names become links: a tap opens the file or the conversation.
                val names = remember(refs) { refNames(refs) }
                val linked = remember(answer, names) { linkRefs(answer, names) }
                androidx.compose.foundation.text.selection.SelectionContainer { Markdown(linked, onRef = { i -> refs.getOrNull(i)?.let(onRef) }) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun FilterSheet(
    facets: Map<String, List<MailSearch.Facet>>,
    current: MailSearch.Filters,
    total: Long,
    accounts: List<String>,
    open: Set<String>,
    colorOf: (String, String) -> Color?,
    onToggle: (String) -> Unit,
    onAll: (Set<String>) -> Unit,
    onChange: (MailSearch.Filters) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalPalette.current
    val view = LocalView.current
    var picking by remember { mutableStateOf(false) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = p.paper, shape = Corner) {
        val sheetScroll = rememberScrollState()
        val sheetMarks = remember { com.opensolr.mail.ui.ScrollMarks() }
        Box(Modifier.fillMaxWidth()) {
            androidx.compose.runtime.CompositionLocalProvider(com.opensolr.mail.ui.LocalScrollMarks provides sheetMarks) {
            Column(Modifier.fillMaxWidth().verticalScroll(sheetScroll).padding(horizontal = 20.dp).navigationBarsPadding()) {
            val allZones = ZONE_ORDER
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.filters), style = MaterialTheme.typography.headlineSmall, color = p.ink, modifier = Modifier.weight(1f))
                val anyOpen = allZones.any { it in open }
                IconAction(if (anyOpen) R.drawable.ic_collapse_all else R.drawable.ic_expand_all, active = false) { onAll(if (anyOpen) emptySet() else allZones.toSet()) }
            }
            Spacer(Modifier.height(8.dp))
            SheetActions(total, onClear = { onChange(MailSearch.Filters()) }, onDone = onDismiss)
            Spacer(Modifier.height(8.dp))

            // Year, dates, folders, accounts and attachment types first; the rest after them.
            ZONE_ORDER.forEach { field ->
                when (field) {
                    "dates" -> {
                        Zone(stringResource(R.string.f_dates), if (current.dates != null) 1 else 0, "dates" in open, { onToggle("dates") }) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                SheetChip(current.dates?.let { fmtDate(it.from).take(10) + " – " + fmtDate(it.to).take(10) } ?: stringResource(R.string.f_choose_dates), current.dates != null) { picking = true }
                                if (current.dates != null) SheetChip(stringResource(R.string.f_any_date), false) { onChange(current.copy(dates = null)) }
                            }
                        }
                    }
                    "is" -> {
                        val switchesOn = listOf(current.unread, current.flagged, current.answered, current.attachments, current.attachmentText).count { it }
                        Zone(stringResource(R.string.f_message_is), switchesOn, "is" in open, { onToggle("is") }) {
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                SheetChip(stringResource(R.string.unread), current.unread) { onChange(current.copy(unread = !current.unread)) }
                                SheetChip(stringResource(R.string.flagged), current.flagged) { onChange(current.copy(flagged = !current.flagged)) }
                                SheetChip(stringResource(R.string.f_answered), current.answered) { onChange(current.copy(answered = !current.answered)) }
                                SheetChip(stringResource(R.string.with_attachments), current.attachments) { onChange(current.copy(attachments = !current.attachments)) }
                                SheetChip(stringResource(R.string.f_attachment_text), current.attachmentText) { onChange(current.copy(attachmentText = !current.attachmentText)) }
                            }
                        }
                    }
                    else -> {
                        if (field == "account_email_s" && accounts.size < 2) return@forEach
                        val values = facets[field].orEmpty()
                        val chosen = current.values(field)
                        if (values.isEmpty() && chosen.isEmpty()) return@forEach
                        Zone(stringResource(facetTitle(field)), chosen.size, field in open, { onToggle(field) }) {
                            FacetValues(field, values, chosen, colorOf) { v -> Haptics.tick(view, v !in chosen); onChange(current.toggled(field, v)) }
                        }
                    }
                }
            }
            Hairline()
            Spacer(Modifier.height(12.dp))
            SheetActions(total, onClear = { onChange(MailSearch.Filters()) }, onDone = onDismiss)
            Spacer(Modifier.height(24.dp))
        }
            }
            FastScroller(sheetScroll, sheetMarks)
        }
    }

    if (picking) {
        val state = rememberDateRangePickerState(initialSelectedStartDateMillis = current.dates?.from, initialSelectedEndDateMillis = current.dates?.to)
        DatePickerDialog(
            onDismissRequest = { picking = false },
            colors = DatePickerDefaults.colors(containerColor = p.paper),
            confirmButton = {
                com.opensolr.mail.ui.DialogDock {
                    com.opensolr.mail.ui.DialogButton(stringResource(R.string.cancel), { picking = false })
                com.opensolr.mail.ui.DialogButton(stringResource(R.string.apply), {
                    val from = state.selectedStartDateMillis
                    val to = state.selectedEndDateMillis ?: from
                    if (from != null && to != null) onChange(current.copy(dates = MailSearch.DateRange(minOf(from, to), maxOf(from, to)), facets = current.facets - "year_i"))
                    picking = false
                }, accent = true, enabled = state.selectedStartDateMillis != null)
                }
            },
        ) {
            DateRangePicker(
                state = state,
                title = { Text(stringResource(R.string.f_dates), style = MaterialTheme.typography.titleMedium, color = p.ink, modifier = Modifier.padding(start = 20.dp, top = 16.dp)) },
                showModeToggle = false,
                colors = DatePickerDefaults.colors(
                    containerColor = p.paper, selectedDayContainerColor = p.accentFill, selectedDayContentColor = p.onAccentFill,
                    dayInSelectionRangeContainerColor = p.chip, todayDateBorderColor = p.accent,
                ),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FacetValues(field: String, values: List<MailSearch.Facet>, chosen: Set<String>, colorOf: (String, String) -> Color?, onToggle: (String) -> Unit) {
    val p = LocalPalette.current
    var all by remember(field) { mutableStateOf(false) }
    var filter by remember(field) { mutableStateOf("") }
    val list = values.ifEmpty { chosen.map { MailSearch.Facet(it, 0) } }
    val matching = if (filter.isBlank()) list else list.filter { it.value.contains(filter, ignoreCase = true) }
    val shown = if (all || matching.size <= PREVIEW) matching else matching.take(PREVIEW) + matching.drop(PREVIEW).filter { it.value in chosen }
    if (list.size > PREVIEW) {
        Row(Modifier.fillMaxWidth().band(p.paper, p.hairline, 0.6f).padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_search), null, tint = p.muted, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(8.dp))
            Box(Modifier.weight(1f)) {
                if (filter.isEmpty()) Text(stringResource(R.string.f_find), style = MaterialTheme.typography.bodyMedium, color = p.muted)
                com.opensolr.mail.ui.TextBox(filter, { filter = it }, singleLine = true, textStyle = MaterialTheme.typography.bodyMedium.copy(color = p.ink), cursorBrush = SolidColor(p.accent), modifier = Modifier.fillMaxWidth())
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        shown.forEach { f ->
            SheetChip(if (f.count > 0) "${facetValueLabel(field, f.value)} (${String.format(Locale.US, "%,d", f.count)})" else facetValueLabel(field, f.value), f.value in chosen, colorOf(field, f.value)) { onToggle(f.value) }
        }
        if (matching.size > PREVIEW) SheetChip(if (all) stringResource(R.string.show_fewer) else stringResource(R.string.show_all_n, String.format(Locale.US, "%,d", matching.size)), false) { all = !all }
    }
}

@Composable
private fun SheetChip(label: String, selected: Boolean, color: Color? = null, onClick: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    // A folder or an account in its own colour: a solid swatch and border when off, the whole chip in it when chosen.
    val press = com.opensolr.mail.ui.rememberPress()
    if (color != null) {
        Row(
            Modifier.tile(press, fill = if (selected) color else null, rim = if (selected) p.ink else color, solid = selected, rimWidth = 2.dp) { Haptics.tap(view); onClick() }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selected) Icon(Icons.Filled.Check, null, tint = press.tint(Color(0xFFFFFFFF), solid = true), modifier = Modifier.size(14.dp))
            else Box(Modifier.size(12.dp).background(if (press.on) p.onAccentFill else color, Corner))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = press.tint(if (selected) Color(0xFFFFFFFF) else p.ink, solid = selected), maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        return
    }
    Box(
        Modifier.tile(press, fill = if (selected) p.accentFill else null, rim = if (selected) p.accentFill else null, solid = selected) { Haptics.tap(view); onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) { Text(label, style = MaterialTheme.typography.labelSmall, color = press.tint(if (selected) p.onAccentFill else p.ink, solid = selected), maxLines = 3, overflow = TextOverflow.Ellipsis) }
}

@Composable
private fun SheetActions(total: Long, onClear: () -> Unit, onDone: () -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    val clear = com.opensolr.mail.ui.rememberPress()
    val done = com.opensolr.mail.ui.rememberPress()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { com.opensolr.mail.ui.DialogDock {
        Box(Modifier.padding(2.dp).height(36.dp).tile(clear) { Haptics.tick(view, false); onClear() }.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.clear_all), style = MaterialTheme.typography.labelMedium, color = clear.tint(p.ink))
        }
        Box(Modifier.padding(2.dp).height(36.dp).tile(done, fill = p.accentFill, rim = p.accentFill, solid = true) { Haptics.tick(view, true); onDone() }.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.done_count, String.format(Locale.US, "%,d", total)), style = MaterialTheme.typography.labelMedium, color = done.tint(p.onAccentFill, solid = true))
        }
    } }
}

private const val PREVIEW = 10

private val Icons.Filled.KeyboardArrowDownCompat get() = androidx.compose.material.icons.Icons.Filled.KeyboardArrowDown
private val Icons.Filled.KeyboardArrowRightCompat get() = androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight

private const val SUGGEST_DEBOUNCE_MS = 250L

/** The search box and its clear button, composed on their own at every key. */
@Composable
private fun SearchField(query: androidx.compose.runtime.MutableState<String>, focused: androidx.compose.runtime.MutableState<Boolean>, focus: FocusRequester, modifier: Modifier, onSearch: () -> Unit, onClear: () -> Unit) {
    val p = LocalPalette.current
    Row(modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            if (query.value.isEmpty()) Text(stringResource(R.string.search_hint), style = MaterialTheme.typography.bodyLarge, color = p.muted)
            com.opensolr.mail.ui.TextBox(
                value = query.value, onValueChange = { query.value = it }, singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = p.ink), cursorBrush = SolidColor(p.accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onImeAction = onSearch,
                modifier = Modifier.fillMaxWidth().focusRequester(focus).onFocusChanged { focused.value = it.isFocused },
            )
        }
        // A small, quiet clear at the end of the box: back to the plain list, newest first.
        if (query.value.isNotEmpty()) Icon(
            painterResource(R.drawable.ic_close), stringResource(R.string.clear), tint = p.muted,
            modifier = Modifier.padding(start = 4.dp).size(28.dp).clickable(onClick = onClear).padding(7.dp),
        )
    }
}

/** While the box holds words not yet searched: people and mails that match them, a moment after the last key. */
@Composable
private fun Autocomplete(vm: AppViewModel, query: androidx.compose.runtime.State<String>, focused: androidx.compose.runtime.State<Boolean>, fastmail: Boolean, submitted: String, onPerson: (String) -> Unit, onMail: (MailSearch.Hit) -> Unit) {
    var suggestions by remember { mutableStateOf<MailSearch.Suggestions?>(null) }
    LaunchedEffect(query.value, focused.value, fastmail, submitted) {
        val typed = query.value.trim()
        if (fastmail || !focused.value || typed.length < 2 || typed == submitted) { suggestions = null; return@LaunchedEffect }
        kotlinx.coroutines.delay(SUGGEST_DEBOUNCE_MS)
        suggestions = runCatching { vm.search.suggest(typed) }.getOrNull()
    }
    suggestions?.takeIf { it.people.isNotEmpty() || it.mails.isNotEmpty() }?.let { sg ->
        SuggestionList(sg, onPerson = { suggestions = null; onPerson(it) }, onMail = { suggestions = null; onMail(it) })
    }
}

/** The autocomplete under the search box: people first (a tap searches them), then mails (a tap opens the conversation). */
@Composable
private fun SuggestionList(sg: MailSearch.Suggestions, onPerson: (String) -> Unit, onMail: (MailSearch.Hit) -> Unit) {
    val p = LocalPalette.current
    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).background(p.paper).verticalScroll(rememberScrollState())) {
        sg.people.forEach { label ->
            Row(Modifier.fillMaxWidth().hapticClickable { onPerson(label) }.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_contact), null, tint = p.muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        sg.mails.forEach { h ->
            Row(Modifier.fillMaxWidth().hapticClickable { onMail(h) }.padding(horizontal = 14.dp, vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(painterResource(R.drawable.ic_inbox), null, tint = p.muted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(h.subject.ifBlank { "\u2014" }, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(h.from + " \u00b7 " + com.opensolr.mail.ui.fmtDate(h.received), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = p.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        Hairline()
    }
}
