package com.codegeasse1.hikariadblock.ui.dialog

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.codegeasse1.hikariadblock.R

/**
 * Shown on non-root devices where shell iptables is blocked and Shizuku mode
 * falls back to the local HTTP proxy. Explains that apps bypassing the system
 * HTTP proxy may leak ads unless AdGuard Private DNS is enabled, and lets the
 * user choose whether to turn it on or keep it off.
 */
@Composable
fun ShizukuPrivateDnsDialog(
    modifier: Modifier = Modifier,
    onDismiss: () -> Unit,
    onTurnOn: () -> Unit,
    onKeepOff: () -> Unit,
) {
    AlertDialog(
        containerColor = MaterialTheme.colorScheme.background,
        modifier = modifier,
        onDismissRequest = onDismiss,
        title = {
            Text(text = stringResource(R.string.shizuku_private_dns_dialog_title))
        },
        text = {
            Text(text = stringResource(R.string.shizuku_private_dns_dialog_desc))
        },
        confirmButton = {
            TextButton(onClick = onTurnOn) {
                Text(stringResource(R.string.shizuku_private_dns_turn_on))
            }
        },
        dismissButton = {
            TextButton(onClick = onKeepOff) {
                Text(stringResource(R.string.shizuku_private_dns_keep_off))
            }
        }
    )
}
