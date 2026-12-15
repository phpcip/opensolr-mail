package com.opensolr.mail

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.opensolr.mail.ui.AppLanguage
import com.opensolr.mail.ui.AppRoot
import com.opensolr.mail.ui.AppViewModel
import com.opensolr.mail.ui.ComposeInit
import com.opensolr.mail.ui.Screen
import com.opensolr.mail.ui.theme.OpensolrTheme

class MainActivity : ComponentActivity() {

    private val vm: AppViewModel by viewModels()

    private val askPermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // the system reads what is on screen for its own smart features: refused. It is nobody's business, and it takes
        // more than half of the work of every frame of a scroll
        androidx.compose.ui.contentcapture.ContentCaptureManager.isEnabled = false
        if (android.os.Build.VERSION.SDK_INT >= 29) getSystemService(android.view.contentcapture.ContentCaptureManager::class.java)?.isContentCaptureEnabled = false
        // an import laid out but not yet in place (the app was closed before it could be): it goes in first
        if (com.opensolr.mail.data.Transfer.staged(this)) {
            startActivity(android.content.Intent(this, RestoreActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            Runtime.getRuntime().exit(0)
            return
        }
        enableEdgeToEdge()
        AppText.init(this)
        setContent {
            val links = object : androidx.compose.ui.platform.UriHandler { override fun openUri(uri: String) { Outside.web(this@MainActivity, uri) } }
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides links) { OpensolrTheme { AppRoot(vm) } }
        }
        handle(intent)
        vm.checkForUpdate()
        askMissingPermissions()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
        askMissingPermissions()
    }

    private var stoppedAt = 0L

    override fun onStop() {
        super.onStop()
        stoppedAt = System.currentTimeMillis()
    }

    override fun onResume() {
        super.onResume()
        if (stoppedAt > 0) {
            com.opensolr.mail.net.Http.dropIdleConnections()
            stoppedAt = 0
        }
        runCatching { com.opensolr.mail.sync.Notifier.dropSummaryIfEmpty(this) }
        if (vm.store.all().isNotEmpty()) vm.refresh()
        // Also learns at once when the phone was signed out from Account > Devices.
        vm.refreshLimits(30_000)
    }

    /** Notifications, and the calendar store once an account syncs its calendars. */
    private fun askMissingPermissions() {
        if (vm.store.all().isEmpty()) return
        val wanted = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) wanted += Manifest.permission.POST_NOTIFICATIONS
        if (vm.store.all().any { it.calendarSync }) {
            wanted += Manifest.permission.READ_CALENDAR
            wanted += Manifest.permission.WRITE_CALENDAR
        }
        val missing = wanted.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) askPermissions.launch(missing.toTypedArray())
    }

    private fun handle(source: Intent?) {
        val intent = source ?: return
        (intent.getStringExtra(EXTRA_AUTH_CALLBACK))?.let {
            intent.removeExtra(EXTRA_AUTH_CALLBACK)
            vm.onAuthCallback(Uri.parse(it))
        }
        val acc = intent.getStringExtra(EXTRA_ACC)
        val thread = intent.getStringExtra(EXTRA_THREAD)
        if (acc != null && thread != null) {
            intent.removeExtra(EXTRA_ACC); intent.removeExtra(EXTRA_THREAD)
            vm.go(Screen.Thread(acc, thread))
        }
        if (intent.getBooleanExtra(EXTRA_SIGN_IN, false)) {
            intent.removeExtra(EXTRA_SIGN_IN)
            vm.openMailAccounts()
        }
        if ((intent.action == Intent.ACTION_SENDTO || intent.action == Intent.ACTION_VIEW) && intent.data?.scheme == "mailto") {
            val raw = intent.data.toString()
            intent.data = null
            vm.go(Screen.Compose(mailto(raw)))
        }
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) shared(intent)
    }

    /** A file, several files or a text shared from another app: a new message with them in it. */
    private fun shared(intent: Intent) {
        val uris = LinkedHashSet<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            streams(intent)?.let { uris += it }
        } else {
            stream(intent)?.let { uris += it }
        }
        intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it } }
        val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
        val to = intent.getStringArrayExtra(Intent.EXTRA_EMAIL)?.joinToString(", ").orEmpty()
        val cc = intent.getStringArrayExtra(Intent.EXTRA_CC)?.joinToString(", ").orEmpty()
        intent.action = null
        lifecycleScope.launch {
            val files = ArrayList<com.opensolr.mail.jmap.MailActions.OutFile>()
            var failed = 0
            for (uri in uris) com.opensolr.mail.ui.screens.copyIn(this@MainActivity, uri)?.let { files += it } ?: failed++
            if (failed > 0) vm.toast(R.string.attach_failed)
            vm.go(Screen.Compose(ComposeInit(to = to, cc = cc, subject = subject, body = text, files = files)))
        }
    }

    @Suppress("DEPRECATION")
    private fun stream(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri

    @Suppress("DEPRECATION")
    private fun streams(intent: Intent): List<Uri>? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)

    /** mailto:a@b?subject=..&body=..&cc=.. */
    private fun mailto(raw: String): ComposeInit {
        val body = raw.removePrefix("mailto:")
        val to = Uri.decode(body.substringBefore('?'))
        val q = body.substringAfter('?', "").split('&').mapNotNull {
            val k = it.substringBefore('=').lowercase()
            if (k.isEmpty()) null else k to Uri.decode(it.substringAfter('=', ""))
        }.toMap()
        return ComposeInit(to = listOfNotNull(to.ifBlank { null }, q["to"]).joinToString(", "), cc = q["cc"].orEmpty(), subject = q["subject"].orEmpty(), body = q["body"].orEmpty())
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    companion object {
        const val EXTRA_AUTH_CALLBACK = "auth_callback"
        const val EXTRA_ACC = "acc"
        const val EXTRA_THREAD = "thread"
        const val EXTRA_SIGN_IN = "sign_in"
    }
}
