package com.nuvio.tv.ui.components

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.ui.theme.NuvioTheme

/**
 * Asks before installing an add-on that arrived through a link (stremio://…). Any web page or app
 * can open such a link, so nothing is installed until the user confirms on the TV.
 */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun AddonInstallConfirmDialog(
    addonName: String,
    installUrl: String,
    onInstall: () -> Unit,
    onDismiss: () -> Unit
) {
    NuvioDialog(
        onDismiss = onDismiss,
        title = stringResource(R.string.addon_install_title),
        subtitle = "$addonName\n$installUrl",
        width = 560.dp,
        suppressFirstKeyUp = false
    ) {
        Button(
            onClick = onInstall,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(stringResource(R.string.addon_install_btn))
        }
        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.colors(
                containerColor = NuvioTheme.colors.BackgroundCard,
                contentColor = NuvioTheme.colors.TextPrimary
            )
        ) {
            Text(stringResource(R.string.action_cancel))
        }
    }
}
