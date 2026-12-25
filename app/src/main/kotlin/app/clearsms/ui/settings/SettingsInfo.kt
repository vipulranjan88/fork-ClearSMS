package app.clearsms.ui.settings

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.clearsms.R
import app.clearsms.ui.components.TooltipIconButton

/**
 * Opens the full explanation of a settings row whose own line is short.
 * Only for rows where the short line leaves out something the user should
 * be able to read before deciding.
 */
@Composable
internal fun SettingsInfoButton(
    title: String,
    info: String,
) {
    var open by rememberSaveable { mutableStateOf(false) }
    TooltipIconButton(
        label = stringResource(R.string.settings_info, title),
        onClick = { open = true },
        icon = Icons.Outlined.Info,
        tint = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(title) },
            text = { Text(info) },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.action_ok)) }
            },
        )
    }
}
