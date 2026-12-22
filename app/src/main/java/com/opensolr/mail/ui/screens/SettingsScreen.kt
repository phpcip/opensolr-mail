package com.opensolr.mail.ui.screens

import com.opensolr.mail.ui.readable
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.res.painterResource
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.border
import com.opensolr.mail.BuildConfig
import com.opensolr.mail.R
import kotlin.math.roundToInt
import com.opensolr.mail.ui.ConfirmDialog
import com.opensolr.mail.ui.ToolButtons
import com.opensolr.mail.ui.Tool
import com.opensolr.mail.ui.AccentButton
import com.opensolr.mail.ui.AppLanguage
import com.opensolr.mail.ui.AppViewModel
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import com.opensolr.mail.ui.Hairline
import com.opensolr.mail.ui.Haptics
import com.opensolr.mail.ui.InfoRow
import com.opensolr.mail.ui.Notice
import com.opensolr.mail.ui.ScreenHeader
import com.opensolr.mail.ui.Zone
import com.opensolr.mail.ui.SubZone
import com.opensolr.mail.ui.bottomInset
import com.opensolr.mail.ui.fmtDate
import com.opensolr.mail.ui.hapticClickable
import com.opensolr.mail.ui.FastScroller
import com.opensolr.mail.ui.theme.LocalPalette
import java.util.Locale

/** Settings in zones, all folded until tapped, as in Opensolr Photos. */
@Composable
fun SettingsScreen(vm: AppViewModel) {
    val p = LocalPalette.current
    val context = LocalContext.current
    val accounts by vm.store.accounts.collectAsState()
    val s by vm.indexStatus.collectAsState()
    val view = LocalView.current
    var notify by remember { mutableStateOf(vm.prefs.notifyNewMail) }
    var images by remember { mutableStateOf(vm.prefs.remoteImages) }
    var haptics by remember { mutableStateOf(vm.prefs.haptics) }
    var confirmDelete by remember { mutableStateOf(vm.prefs.confirmSwipeDelete) }
    var undoFlag by remember { mutableStateOf(vm.prefs.undoSwipeFlag) }
    var confirmLeave by remember { mutableStateOf<String?>(null) }
    var confirmRemove by remember { mutableStateOf<String?>(null) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmIndex by remember { mutableStateOf<String?>(null) }
    val open = vm.zonesOpen
    fun n(v: Long) = String.format(Locale.US, "%,d", v)
    LaunchedEffect(Unit) { vm.refreshLimits(minAgeMs = 60_000) }
    // Each index run reads the plan again; the screen picks that up.
    LaunchedEffect(s.at) { vm.prefs.limits?.let { if (it.refreshedAt > (vm.limits?.refreshedAt ?: 0)) vm.limits = it } }

    val settingsScroll = com.opensolr.mail.ui.rememberScrollMemory(vm.prefs, "settings")
    val settingsMarks = remember { com.opensolr.mail.ui.ScrollMarks() }
    var accountsY by remember { mutableStateOf(-1) }
    // Asked for at the mail accounts: they are kept at the top while the zones unfold; a finger on the screen ends it.
    LaunchedEffect(vm.accountsAsked) {
        if (!vm.accountsAsked) return@LaunchedEffect
        try {
            kotlinx.coroutines.withTimeoutOrNull(1_200) {
                androidx.compose.runtime.snapshotFlow { Triple(accountsY, settingsScroll.maxValue, settingsScroll.value) }.collect { (y, max, at) ->
                    if (y >= 0 && at != minOf(y, max)) settingsScroll.scrollTo(minOf(y, max))
                }
            }
        } finally {
            vm.accountsAsked = false
        }
    }
    Box(Modifier.fillMaxSize()) {
        androidx.compose.runtime.CompositionLocalProvider(com.opensolr.mail.ui.LocalScrollMarks provides settingsMarks) {
        Column(Modifier.fillMaxSize().verticalScroll(settingsScroll).readable().padding(horizontal = 20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { ScreenHeader(stringResource(R.string.settings), onBack = { vm.back() }) }
            val allZones = setOf("backup", "updates", "accounts", "opensolr", "index", "preferences", "pref_signature", "pref_search", "pref_reading", "pref_feedback", "pref_swipes", "pref_language")
            val anyOpen = allZones.any { it in open }
            com.opensolr.mail.ui.IconBtn(if (anyOpen) R.drawable.ic_collapse_all else R.drawable.ic_expand_all, { vm.setKeySet("settings_zones", if (anyOpen) emptySet() else allZones) })
        }

        Zone(stringResource(R.string.zone_backup), 0, "backup" in open, { vm.toggleZone("backup") }) {
            Column {
                Text(stringResource(R.string.backup_text), style = MaterialTheme.typography.bodyMedium, color = p.muted)
                Spacer(Modifier.height(12.dp))
                com.opensolr.mail.ui.TransferTools(vm)
            }
        }

        Zone(stringResource(R.string.zone_updates), if (vm.update != null) 1 else 0, "updates" in open, { vm.toggleZone("updates") }) {
            Column {
                InfoRow(stringResource(R.string.app), BuildConfig.VERSION_NAME)
                Spacer(Modifier.height(10.dp))
                ToolButtons(listOf(
                    Tool(R.drawable.ic_idx_sync, stringResource(if (vm.updateChecking) R.string.acc_checking else R.string.tool_check), active = vm.updateChecking) { vm.checkForUpdateNow() },
                    Tool(R.drawable.ic_tool_docs, stringResource(R.string.tool_docs)) { com.opensolr.mail.ui.PlanInfo.open(context, com.opensolr.mail.ui.PlanInfo.DOCS_URL) },
                    Tool(R.drawable.ic_tool_open, stringResource(R.string.tool_privacy)) { com.opensolr.mail.ui.PlanInfo.open(context, com.opensolr.mail.ui.PlanInfo.PRIVACY_URL) },
                ))
                vm.updateResult?.let {
                    Spacer(Modifier.height(12.dp))
                    Notice(it, title = stringResource(if (vm.update != null) R.string.acc_update_available else R.string.acc_version))
                }
                vm.update?.let { newer ->
                    Spacer(Modifier.height(12.dp))
                    if (vm.updateResult == null) {
                        Notice(newer.notes.ifBlank { stringResource(R.string.acc_update_notes) }, title = stringResource(R.string.acc_version_available, newer.version))
                        Spacer(Modifier.height(10.dp))
                    }
                    // A copy from a store is updated by that store; the store build sideloaded opens the GitHub release;
                    // every other copy updates itself from the GitHub release.
                    if (com.opensolr.mail.net.SelfUpdate.fromStore(context)) {
                        ToolButtons(listOf(Tool(R.drawable.ic_tool_update, stringResource(R.string.acc_update_now, newer.version), accent = true) { com.opensolr.mail.net.SelfUpdate.openStore(context) }))
                    } else if (com.opensolr.mail.BuildConfig.PLAY_BUILD) {
                        ToolButtons(listOf(Tool(R.drawable.ic_tool_update, stringResource(R.string.acc_update_now, newer.version), accent = true) { com.opensolr.mail.net.SelfUpdate.openRelease(context, newer.pageUrl) }))
                    } else {
                        val progress = vm.updateProgress
                        ToolButtons(listOf(Tool(
                            R.drawable.ic_tool_update,
                            if (progress != null) stringResource(R.string.acc_downloading, progress) else stringResource(R.string.acc_update_now, newer.version),
                            accent = true, enabled = progress == null,
                        ) { vm.installUpdate(context) }))
                        vm.updateInstallError?.let {
                            Spacer(Modifier.height(8.dp))
                            Text(it, style = MaterialTheme.typography.bodySmall, color = p.muted)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.onGloballyPositioned { accountsY = it.positionInParent().y.toInt() })
        Zone(stringResource(R.string.mail_accounts), vm.needsLogin.size, "accounts" in open, { vm.toggleZone("accounts") }) {
            Column {
                accounts.forEach { a ->
                    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(Color(a.color)))
                        Spacer(Modifier.width(10.dp))
                        Text(a.username, style = MaterialTheme.typography.titleSmall, color = p.ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (a.key in vm.needsLogin) {
                        Spacer(Modifier.height(8.dp))
                        Notice(stringResource(R.string.sign_in_again_needed))
                    }
                    Toggle(stringResource(R.string.calendar_sync), a.calendarSync) { vm.setCalendarSync(a, it) }
                    Spacer(Modifier.height(8.dp))
                    ToolButtons(
                        listOf(
                            if (a.key in vm.needsLogin) Tool(R.drawable.ic_tool_signin, stringResource(R.string.tool_sign_in), accent = true) { vm.startFastmailSignIn(context) }
                            else Tool(R.drawable.ic_tool_signout, stringResource(R.string.sign_out)) { confirmLeave = a.key },
                            Tool(R.drawable.ic_trash, stringResource(R.string.remove)) { confirmRemove = a.key },
                        )
                    )
                    Spacer(Modifier.height(10.dp))
                    Hairline()
                }
                Spacer(Modifier.height(12.dp))
                ToolButtons(listOf(Tool(R.drawable.ic_add, stringResource(R.string.tool_add_account)) { vm.startFastmailSignIn(context) }))
                accounts.firstOrNull { it.key == confirmLeave }?.let { a ->
                    ConfirmDialog(stringResource(R.string.sign_out), stringResource(R.string.sign_out_account_what, a.username), stringResource(R.string.sign_out), { confirmLeave = null }) { confirmLeave = null; vm.signOutAccount(a) }
                }
                accounts.firstOrNull { it.key == confirmRemove }?.let { a ->
                    ConfirmDialog(stringResource(R.string.remove), stringResource(R.string.remove_account_what, a.username), stringResource(R.string.remove), { confirmRemove = null }) { confirmRemove = null; vm.removeAccount(a) }
                }
            }
        }

        val warnings = remember(vm.limits) { vm.limits?.let { com.opensolr.mail.ui.PlanInfo.warnings(it) } ?: emptyList() }
        // With Fastmail's own search chosen and no Opensolr account, nothing here asks to connect one.
        val showOpensolr = vm.signedIn || !vm.useFastmailSearch
        if (showOpensolr) Zone(stringResource(R.string.opensolr_account), if (!vm.signedIn) 1 else warnings.size, "opensolr" in open, { vm.toggleZone("opensolr") }) {
            Column {
                if (!vm.signedIn) {
                    com.opensolr.mail.ui.NeedsOpensolr(vm)
                    return@Column
                }
                com.opensolr.mail.ui.PlanDetails(vm) { confirmSignOut = true }
                if (confirmSignOut) ConfirmDialog(stringResource(R.string.sign_out), vm.prefs.email, stringResource(R.string.sign_out), { confirmSignOut = false }) { confirmSignOut = false; vm.signOutOpensolr() }
            }
        }

        if (showOpensolr) Zone(stringResource(R.string.idx_title), if (!vm.signedIn || s.error != null || s.noRoom || vm.limits?.closed == true) 1 else 0, "index" in open, { vm.toggleZone("index") }) {
            Column {
                if (!vm.signedIn) {
                    com.opensolr.mail.ui.NeedsOpensolr(vm)
                    return@Column
                }
                if (s.noRoom) Notice(stringResource(R.string.index_no_room))
                vm.limits?.takeIf { it.closed }?.let { Notice(stringResource(R.string.search_closed_text), title = stringResource(R.string.search_closed_title)) }
                s.error?.let { Notice(it, title = stringResource(R.string.idx_error_title)) }
                if (s.noRoom || s.error != null || vm.limits?.closed == true) Spacer(Modifier.height(8.dp))
                val state = when {
                    s.running && s.phase == com.opensolr.mail.index.MailIndexer.Phase.ATTACHMENTS -> R.string.idx_phase_attachments
                    s.running && s.phase == com.opensolr.mail.index.MailIndexer.Phase.HISTORY -> R.string.idx_phase_history
                    s.running && s.phase == com.opensolr.mail.index.MailIndexer.Phase.MAIL -> R.string.idx_phase_mail
                    s.running -> R.string.idx_running
                    vm.prefs.indexStopped -> R.string.idx_state_stopped
                    s.pending > 0 || !s.historyDone || s.messagesLeft > 0 -> R.string.idx_row_waiting
                    s.attLeft > 0 -> R.string.idx_row_waiting
                    else -> R.string.idx_row_done
                }
                InfoRow(stringResource(R.string.idx_row_state), stringResource(state))
                InfoRow(stringResource(R.string.idx_row_indexed), if (s.indexed < 0) "\u2014" else n(s.indexed))
                InfoRow(stringResource(R.string.idx_row_meaning), if (s.withMeaning < 0) "\u2014" else n(s.withMeaning))
                // What is left is measured against everything at Fastmail, not against what was queued so far.
                // Each count with its own bar: messages against all at Fastmail, attachments against all messages that have them.
                // Two bars, each named: messages indexed of all at Fastmail, attachments read of all messages that have them.
                s.messageProgress?.let { (done, total) -> ProgressLine(stringResource(R.string.idx_bar_messages), done, total) }
                    ?: InfoRow(stringResource(R.string.idx_row_msgs_left), if (s.messagesLeft < 0) "\u2014" else n(s.messagesLeft))
                s.attachmentProgress?.let { (done, total) -> ProgressLine(stringResource(R.string.idx_bar_attachments), done, total) }
                    ?: InfoRow(stringResource(R.string.idx_row_attachments), if (s.attLeft < 0) "\u2014" else n(s.attLeft))
                InfoRow(stringResource(R.string.idx_row_history), stringResource(if (s.historyDone) R.string.idx_row_done else R.string.idx_row_reading))
                InfoRow(stringResource(R.string.idx_row_last), if (s.at > 0) fmtDate(s.at) else "\u2014")
                InfoRow(stringResource(R.string.idx_row_name), vm.prefs.indexName.ifBlank { "\u2014" })
                if (!vm.prefs.vectorAllowed) { Spacer(Modifier.height(8.dp)); Notice(stringResource(R.string.index_words_only)) }
                if (vm.prefs.embedPausedUntil > System.currentTimeMillis()) { Spacer(Modifier.height(8.dp)); Notice(stringResource(R.string.index_quota)) }
                Spacer(Modifier.height(12.dp))
                // The index tools as in Opensolr Photos: one row of small icons with a short label under each.
                // Those that start over or cost AI requests ask first, in a dialog saying what they do.
                ToolButtons(listOf(
                    Tool(R.drawable.ic_idx_reload, stringResource(R.string.idx_tool_refresh)) { vm.refreshIndexStatus() },
                    Tool(R.drawable.ic_idx_sync, stringResource(R.string.idx_tool_now), active = s.running, strong = true) { vm.indexNow() },
                    Tool(R.drawable.ic_idx_stop, stringResource(R.string.idx_tool_stop), active = vm.prefs.indexStopped, strong = true) { vm.stopIndex() },
                    Tool(R.drawable.ic_idx_repair, stringResource(R.string.idx_tool_repair)) { confirmIndex = "repair" },
                    Tool(R.drawable.ic_idx_reload, stringResource(R.string.idx_tool_reindex)) { confirmIndex = "reindex" },
                    Tool(R.drawable.ic_idx_rebuild, stringResource(R.string.idx_tool_clean)) { confirmIndex = "clean" },
                    Tool(R.drawable.ic_idx_reset, stringResource(R.string.idx_tool_reset)) { confirmIndex = "reset" },
                ))
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.idx_tools_text), style = MaterialTheme.typography.bodySmall, color = p.muted)
                confirmIndex?.let { key ->
                    val (text, action) = when (key) {
                        "repair" -> R.string.idx_repair_confirm to R.string.idx_tool_repair
                        "reindex" -> R.string.idx_reindex_confirm to R.string.idx_tool_reindex
                        "clean" -> R.string.idx_reindex_clean_confirm to R.string.idx_tool_clean
                        else -> R.string.idx_reset_confirm to R.string.idx_tool_reset
                    }
                    ConfirmDialog(stringResource(action), stringResource(text), stringResource(action), { confirmIndex = null }) {
                        confirmIndex = null
                        when (key) {
                            "repair" -> vm.repairVectors()
                            "reindex" -> vm.startOver(wipe = false, restart = true)
                            "clean" -> vm.startOver(wipe = true, restart = true)
                            else -> vm.startOver(wipe = true, restart = false)
                        }
                    }
                }
            }
        }

        Zone(stringResource(R.string.preferences), 0, "preferences" in open, { vm.toggleZone("preferences") }) {
            Column {
                // One signature for every message sent, from every account.
                SubZone(stringResource(R.string.signature), "pref_signature" in open, { vm.toggleZone("pref_signature") }) {
                Column {
                    Text(stringResource(R.string.signature_text), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = p.muted)
                    Spacer(Modifier.height(10.dp))
                    com.opensolr.mail.ui.SignatureEditor(vm.prefs.signatureHtml) { vm.prefs.signatureHtml = it }
                    Spacer(Modifier.height(12.dp))
                }
                }
                SubZone(stringResource(R.string.zone_search), "pref_search" in open, { vm.toggleZone("pref_search") }) {
                Column {
                    // Where search runs: the Opensolr Index, or Fastmail's classic search by words.
                    Text(stringResource(R.string.search_where), style = MaterialTheme.typography.titleSmall, color = p.ink)
                    // Just the two names; what one does shows under it once it is tapped.
                    var explained by remember { mutableStateOf<Boolean?>(null) }
                    listOf(false to (R.string.engine_opensolr to R.string.engine_opensolr_sub), true to (R.string.engine_fastmail to R.string.engine_fastmail_sub)).forEach { (fm, labels) ->
                        // The chosen one stands out: a soft accent ground, an accent bar on its edge and a filled tick.
                        val chosen = vm.useFastmailSearch == fm
                        Row(
                            Modifier.fillMaxWidth().height(androidx.compose.foundation.layout.IntrinsicSize.Min)
                                .background(if (chosen) p.accent.copy(alpha = 0.12f) else androidx.compose.ui.graphics.Color.Transparent)
                                .hapticClickable { vm.chooseFastmailSearch(fm); explained = fm },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.width(4.dp).fillMaxHeight().background(if (chosen) p.accentFill else androidx.compose.ui.graphics.Color.Transparent))
                            Column(Modifier.weight(1f).padding(start = 10.dp, end = 8.dp, top = 10.dp, bottom = 10.dp)) {
                                Text(stringResource(labels.first), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Bold, color = if (chosen) p.accent else p.ink)
                                if (explained == fm) Text(stringResource(labels.second), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, color = p.muted)
                            }
                            if (chosen) Box(Modifier.padding(end = 10.dp).size(28.dp).background(p.accentFill, androidx.compose.foundation.shape.CircleShape), contentAlignment = Alignment.Center) {
                                Icon(painterResource(R.drawable.ic_check), null, tint = p.onAccentFill, modifier = Modifier.size(18.dp))
                            }
                        }
                        // Opensolr search settings sit right under the Opensolr choice, only while it is chosen.
                        if (!fm && chosen) {
                            Column(Modifier.fillMaxWidth().padding(start = 14.dp, bottom = 12.dp)) {
                            Spacer(Modifier.height(12.dp))
                            var lw by remember { mutableStateOf(vm.prefs.lexicalWeight) }
                            Text(stringResource(R.string.alpha_title), style = MaterialTheme.typography.titleSmall, color = p.ink)
                            // Semantic on the left, lexical on the right, as in every Opensolr app: to the right means more words.
                            Text(stringResource(R.string.alpha_value, ((1f - lw) * 100).roundToInt(), (lw * 100).roundToInt()), style = MaterialTheme.typography.bodySmall, color = p.muted)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.alpha_meaning), style = MaterialTheme.typography.bodySmall, color = p.muted)
                                androidx.compose.material3.Slider(
                                    value = lw,
                                    onValueChange = { v -> val next = (Math.round(v * 20) / 20f).coerceIn(0f, 1f); if (next != lw) Haptics.tick(view, false); lw = next },
                                    onValueChangeFinished = { vm.prefs.lexicalWeight = lw },
                                    steps = 19,
                                    colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = p.accentFill, activeTrackColor = p.accentFill, inactiveTrackColor = p.hairline),
                                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                                )
                                Text(stringResource(R.string.alpha_words), style = MaterialTheme.typography.bodySmall, color = p.muted)
                            }
                            // How many of the typed words must match, in three steps.
                            Spacer(Modifier.height(12.dp))
                            var level by remember { mutableStateOf(vm.prefs.matchLevel) }
                            Text(stringResource(R.string.match_title), style = MaterialTheme.typography.titleSmall, color = p.ink)
                            androidx.compose.material3.Slider(
                                value = level.toFloat(),
                                onValueChange = { v -> val next = v.roundToInt().coerceIn(0, 2); if (next != level) { Haptics.tick(view, false); level = next } },
                                onValueChangeFinished = { vm.prefs.matchLevel = level },
                                valueRange = 0f..2f, steps = 1,
                                colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = p.accentFill, activeTrackColor = p.accentFill, inactiveTrackColor = p.hairline),
                            )
                            Row(Modifier.fillMaxWidth()) {
                                listOf(R.string.match_flexible, R.string.match_balanced, R.string.match_strict).forEachIndexed { i, label ->
                                    Text(
                                        stringResource(label),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontWeight = if (i == level) FontWeight.Bold else FontWeight.Medium,
                                        color = if (i == level) p.accent else p.muted,
                                        textAlign = when (i) { 0 -> androidx.compose.ui.text.style.TextAlign.Start; 1 -> androidx.compose.ui.text.style.TextAlign.Center; else -> androidx.compose.ui.text.style.TextAlign.End },
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                            }
                        }
                        Hairline()
                    }
                }
                }
                SubZone(stringResource(R.string.reading), "pref_reading" in open, { vm.toggleZone("pref_reading") }) {
                Column {
                    Toggle(stringResource(R.string.notify_new_mail), notify) { notify = it; vm.prefs.notifyNewMail = it }
                    Hairline()
                    Toggle(stringResource(R.string.remote_images), images) { images = it; vm.prefs.remoteImages = it }
                    Hairline()
                    // Size of message text when reading and writing; 100% is the standard size.
                    var scale by remember { mutableStateOf(vm.prefs.textScale) }
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.text_size), style = MaterialTheme.typography.titleSmall, color = p.ink)
                    Text(stringResource(R.string.text_size_value, scale), style = MaterialTheme.typography.bodySmall, color = p.muted)
                    androidx.compose.material3.Slider(
                        value = scale.toFloat(),
                        onValueChange = { v -> val next = ((v / 10f).roundToInt() * 10).coerceIn(80, 200); if (next != scale) { Haptics.tick(view, false); scale = next } },
                        onValueChangeFinished = { vm.prefs.textScale = scale },
                        valueRange = 80f..200f, steps = 11,
                        colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = p.accentFill, activeTrackColor = p.accentFill, inactiveTrackColor = p.hairline),
                    )
                    Text(stringResource(R.string.text_size_sample), style = MaterialTheme.typography.bodyMedium.let { it.copy(fontSize = it.fontSize * scale / 100f, lineHeight = it.lineHeight * scale / 100f) }, color = p.ink)
                    Spacer(Modifier.height(12.dp))
                    Hairline()
                    // Lines of the message body under the subject in the mail lists, 1 to 4.
                    var lines by remember { mutableStateOf(vm.prefs.previewLines) }
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.preview_lines), style = MaterialTheme.typography.titleSmall, color = p.ink)
                    Text(stringResource(R.string.preview_lines_value, lines), style = MaterialTheme.typography.bodySmall, color = p.muted)
                    androidx.compose.material3.Slider(
                        value = lines.toFloat(),
                        onValueChange = { v -> val next = v.roundToInt().coerceIn(1, 4); if (next != lines) { Haptics.tick(view, false); lines = next } },
                        onValueChangeFinished = { vm.prefs.previewLines = lines },
                        valueRange = 1f..4f, steps = 2,
                        colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = p.accentFill, activeTrackColor = p.accentFill, inactiveTrackColor = p.hairline),
                    )
                    Spacer(Modifier.height(12.dp))
                }
                }
                SubZone(stringResource(R.string.feedback), "pref_feedback" in open, { vm.toggleZone("pref_feedback") }) {
                Column {
                    Toggle(stringResource(R.string.haptic_feedback), haptics) { haptics = it; vm.prefs.haptics = it; com.opensolr.mail.ui.Haptics.enabled = it }
                }
                }
                SubZone(stringResource(R.string.swipes), "pref_swipes" in open, { vm.toggleZone("pref_swipes") }) {
                Column {
                    Toggle(stringResource(R.string.ask_before_swipe_delete), confirmDelete) { confirmDelete = it; vm.prefs.confirmSwipeDelete = it }
                    Hairline()
                    Toggle(stringResource(R.string.undo_after_swipe_flag), undoFlag) { undoFlag = it; vm.prefs.undoSwipeFlag = it }
                }
                }
                SubZone(stringResource(R.string.language), "pref_language" in open, { vm.toggleZone("pref_language") }) {
                Column {
                    val current = AppLanguage.chosen(context)
                    (listOf("" to stringResource(R.string.language_phone)) + AppLanguage.SUPPORTED).forEach { (tag, name) ->
                        Row(Modifier.fillMaxWidth().hapticClickable { activityOf(context)?.let { AppLanguage.choose(it, tag) } }.height(46.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(name, style = MaterialTheme.typography.bodyLarge, color = p.ink, modifier = Modifier.weight(1f))
                            if (tag == current) Text("✓", style = MaterialTheme.typography.titleSmall, color = p.accent)
                        }
                        Hairline()
                    }
                }
                }
            }
        }

        Spacer(Modifier.height(bottomInset() + 40.dp))
    }
        }
        FastScroller(settingsScroll, settingsMarks)
    }
}

@Composable
private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) {
    val p = LocalPalette.current
    val view = LocalView.current
    Row(
        Modifier.fillMaxWidth().hapticClickable { Haptics.toggle(view, !on); onChange(!on) }.height(50.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = p.ink, modifier = Modifier.weight(1f))
        Box(Modifier.size(width = 40.dp, height = 22.dp).background(if (on) p.accentFill else p.hairline), contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.padding(3.dp).size(16.dp).background(p.paper))
        }
    }
}

internal fun activityOf(context: Context): Activity? {
    var c: Context? = context
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

/** A percentage and its bar, under the count it belongs to. */
@Composable
private fun ProgressLine(label: String, done: Long, total: Long) {
    val p = LocalPalette.current
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = p.ink, modifier = Modifier.weight(1f))
        Text(stringResource(R.string.idx_bar_value, String.format(java.util.Locale.US, "%,d", done), String.format(java.util.Locale.US, "%,d", total), (done * 100 / total).toInt()), style = MaterialTheme.typography.bodySmall, color = p.muted)
    }
    Spacer(Modifier.height(4.dp))
    LinearProgressIndicator(
        progress = { (done.toDouble() / total).toFloat().coerceIn(0f, 1f) },
        modifier = Modifier.fillMaxWidth().height(6.dp),
        color = p.accent, trackColor = p.hairline,
        strokeCap = androidx.compose.ui.graphics.StrokeCap.Butt, gapSize = 0.dp, drawStopIndicator = {},
    )
    Spacer(Modifier.height(10.dp))
}
