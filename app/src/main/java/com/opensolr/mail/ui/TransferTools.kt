package com.opensolr.mail.ui

import com.opensolr.mail.Outside
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicSecureTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.opensolr.mail.R
import com.opensolr.mail.ui.theme.LocalPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Export all and Import: every Fastmail account with its tokens, the Opensolr session and the settings in one file
 * sealed with a password, so another phone or another build starts signed in.
 */
@Composable
fun TransferTools(vm: AppViewModel, export: Boolean = true) {
    val context = androidx.compose.ui.platform.LocalContext.current
    var asking by remember { mutableStateOf<String?>(null) }
    var exportPassword by remember { mutableStateOf<CharArray?>(null) }
    var importUri by remember { mutableStateOf<Uri?>(null) }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val pw = exportPassword
        exportPassword = null
        if (uri != null && pw != null) vm.exportAll(uri, pw) else pw?.fill(' ')
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) { importUri = uri; asking = "import" }
    }

    ToolButtons(listOfNotNull(
        if (export) Tool(R.drawable.ic_export, stringResource(R.string.tool_export_all), enabled = !vm.transferBusy) { asking = "export" } else null,
        Tool(R.drawable.ic_import, stringResource(R.string.tool_import), enabled = !vm.transferBusy) { Outside.pick(context, open, arrayOf("application/json", "application/octet-stream", "text/plain", "*/*")) },
    ))

    if (vm.transferBusy) {
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.transfer_progress, String.format(Locale.US, "%,.1f", vm.transferBytes / 1_048_576.0)),
            style = MaterialTheme.typography.bodyMedium, color = LocalPalette.current.accent,
        )
    }

    when (asking) {
        "export" -> PasswordPanel(
            title = stringResource(R.string.export_title),
            text = stringResource(R.string.export_text),
            twice = true,
            action = stringResource(R.string.tool_export_all),
            onDismiss = { asking = null },
        ) { pw ->
            asking = null
            exportPassword = pw
            if (!Outside.pick(context, save, "opensolr-mail-export-" + SimpleDateFormat("MM-dd-yyyy", Locale.US).format(Date()) + ".json")) { exportPassword = null; pw.fill(' ') }
        }
        "import" -> PasswordPanel(
            title = stringResource(R.string.import_title),
            text = stringResource(R.string.import_text),
            twice = false,
            action = stringResource(R.string.tool_import),
            onDismiss = { asking = null; importUri = null },
        ) { pw ->
            asking = null
            importUri?.let { vm.importAll(it, pw) } ?: pw.fill(' ')
            importUri = null
        }
    }
}

/**
 * A password asked in the page itself, under the tools, [twice] when it seals something; at least 8 characters.
 * In the page and not in a dialog: the screen moves up with the keyboard, so the fields and the buttons stay in sight.
 */
@Composable
private fun PasswordPanel(title: String, text: String, twice: Boolean, action: String, onDismiss: () -> Unit, onDone: (CharArray) -> Unit) {
    val p = LocalPalette.current
    val first = rememberTextFieldState()
    val second = rememberTextFieldState()
    val long = first.text.length >= 8
    val same = !twice || first.text.toString() == second.text.toString()
    Column(Modifier.fillMaxWidth().padding(top = 12.dp).border(1.dp, p.hairline, ButtonShape).padding(14.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = p.ink)
        Spacer(Modifier.height(6.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = p.muted)
        Spacer(Modifier.height(14.dp))
        Secret(first, stringResource(R.string.transfer_password))
        if (twice) {
            Spacer(Modifier.height(10.dp))
            Secret(second, stringResource(R.string.transfer_password_again))
        }
        if (first.text.isNotEmpty() && !long) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.transfer_password_short), style = MaterialTheme.typography.bodySmall, color = p.accent)
        } else if (twice && second.text.isNotEmpty() && !same) {
            Spacer(Modifier.height(8.dp))
            Text(stringResource(R.string.transfer_password_differ), style = MaterialTheme.typography.bodySmall, color = p.accent)
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            DialogDock {
                DialogButton(stringResource(R.string.cancel), onDismiss)
                DialogButton(action, { onDone(first.text.toString().toCharArray()) }, accent = true, enabled = long && same)
            }
        }
    }
}

@Composable
private fun Secret(state: TextFieldState, hint: String) {
    val p = LocalPalette.current
    Box(Modifier.fillMaxWidth().heightIn(min = 44.dp).border(1.dp, p.hairline).padding(horizontal = 12.dp, vertical = 11.dp)) {
        if (state.text.isEmpty()) Text(hint, style = MaterialTheme.typography.bodyMedium, color = p.muted)
        BasicSecureTextField(
            state = state,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = p.ink),
            cursorBrush = SolidColor(p.accent),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
