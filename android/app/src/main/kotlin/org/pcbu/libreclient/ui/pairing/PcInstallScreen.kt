package org.pcbu.libreclient.ui.pairing

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import org.pcbu.libreclient.R
import org.pcbu.libreclient.ui.components.PillButton
import org.pcbu.libreclient.ui.components.SectionCard
import org.pcbu.libreclient.ui.components.SubScreen
import org.pcbu.libreclient.ui.theme.Accent
import org.pcbu.libreclient.ui.theme.TextSecondary

/** Typed by hand on the PC: short, no "https://". */
private const val PC_PAGE = "larchitect.cloud/biokey"

/**
 * How to get BioKey on a PC. A phone cannot install anything there: it gives the address of a page
 * that offers the right file for the PC's system, then [onInstalled] goes on to the pairing.
 */
@Composable
fun PcInstallScreen(onInstalled: () -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    SubScreen(title = stringResource(R.string.pc_install_title), onBack = onBack) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SectionCard(stringResource(R.string.pc_install_step_open)) {
                Text(
                    PC_PAGE,
                    style = MaterialTheme.typography.titleLarge,
                    color = Accent,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                )
                Text(stringResource(R.string.pc_install_page_hint), color = TextSecondary)
                PillButton(stringResource(R.string.pc_install_send), { sharePage(context) }, Modifier.fillMaxWidth())
                PillButton(stringResource(R.string.pc_install_copy), { copyPage(context) }, Modifier.fillMaxWidth())
            }
            SectionCard(stringResource(R.string.pc_install_step_pair)) {
                Text(stringResource(R.string.pc_install_pair_hint), color = TextSecondary)
                PillButton(stringResource(R.string.pairing_scan_title), onInstalled, Modifier.fillMaxWidth())
            }
        }
    }
}

private fun sharePage(context: Context) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
        .putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.pc_install_title))
        .putExtra(Intent.EXTRA_TEXT, "https://$PC_PAGE")
    context.startActivity(Intent.createChooser(send, context.getString(R.string.pc_install_send)))
}

private fun copyPage(context: Context) {
    context.getSystemService(ClipboardManager::class.java)
        .setPrimaryClip(ClipData.newPlainText("BioKey", "https://$PC_PAGE"))
    // Android 13+ already shows what was copied.
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, R.string.pc_install_copied, Toast.LENGTH_SHORT).show()
}
