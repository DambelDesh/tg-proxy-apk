package com.amurcanov.tgwsproxy.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.amurcanov.tgwsproxy.R
import com.amurcanov.tgwsproxy.SettingsStore
import kotlinx.coroutines.launch

internal enum class HelpTopic(@StringRes val title: Int, @StringRes val simple: Int,
    @StringRes val technical: Int, @StringRes val recommended: Int) {
    BIND(R.string.help_bind_title, R.string.help_bind_simple, R.string.help_bind_technical, R.string.help_bind_recommended),
    DC(R.string.help_dc_title, R.string.help_dc_simple, R.string.help_dc_technical, R.string.help_dc_recommended),
    POOL(R.string.help_pool_title, R.string.help_pool_simple, R.string.help_pool_technical, R.string.help_pool_recommended),
    SECRET(R.string.help_secret_title, R.string.help_secret_simple, R.string.help_secret_technical, R.string.help_secret_recommended),
    CF(R.string.help_cf_title, R.string.help_cf_simple, R.string.help_cf_technical, R.string.help_cf_recommended),
    BOOT(R.string.help_boot_title, R.string.help_boot_simple, R.string.help_boot_technical, R.string.help_boot_recommended),
    KEEP(R.string.help_keep_title, R.string.help_keep_simple, R.string.help_keep_technical, R.string.help_keep_recommended),
    SHADE(R.string.help_shade_title, R.string.help_shade_simple, R.string.help_shade_technical, R.string.help_shade_recommended),
    UPDATE(R.string.help_update_title, R.string.help_update_simple, R.string.help_update_technical, R.string.help_update_recommended),
    PROFILE(R.string.help_profile_title, R.string.help_profile_simple, R.string.help_profile_technical, R.string.help_profile_recommended),
    STATS(R.string.help_stats_title, R.string.help_stats_simple, R.string.help_stats_technical, R.string.help_stats_recommended),
    NOTIFY(R.string.help_notify_title, R.string.help_notify_simple, R.string.help_notify_technical, R.string.help_notify_recommended),
    CHECK(R.string.help_check_title, R.string.help_check_simple, R.string.help_check_technical, R.string.help_check_recommended),
    WAKE(R.string.help_wake_title, R.string.help_wake_simple, R.string.help_wake_technical, R.string.help_wake_recommended),
    EXPERIMENTAL(R.string.help_experimental_title, R.string.help_experimental_simple, R.string.help_experimental_technical, R.string.help_experimental_recommended)
}

@Composable
internal fun SettingHelpIcon(topic: HelpTopic) {
    var open by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val store = remember(context) { SettingsStore(context.applicationContext) }
    val scope = rememberCoroutineScope()
    IconButton(onClick = { open = true }, modifier = Modifier.size(40.dp)) {
        Icon(Icons.Outlined.Info, contentDescription = stringResource(R.string.help_accessibility, stringResource(topic.title)),
            tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(17.dp))
    }
    if (open) {
        val technical by store.helpTechnical.collectAsStateWithLifecycle(initialValue = false)
        val scroll = rememberScrollState()
        LaunchedEffect(technical) { scroll.scrollTo(0) }
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(topic.title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = !technical, onClick = { scope.launch { store.saveHelpTechnical(false) } },
                            label = { Text(stringResource(R.string.help_simple)) }, modifier = Modifier.weight(1f))
                        FilterChip(selected = technical, onClick = { scope.launch { store.saveHelpTechnical(true) } },
                            label = { Text(stringResource(R.string.help_technical)) }, modifier = Modifier.weight(1f))
                    }
                    Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(scroll),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(stringResource(if (technical) topic.technical else topic.simple),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
                        HorizontalDivider()
                        Text(stringResource(R.string.help_recommended), color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelLarge)
                        Text(stringResource(topic.recommended), style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { open = false }) { Text(stringResource(R.string.help_close)) } }
        )
    }
}

@Composable
internal fun HelpLabel(text: String, topic: HelpTopic, modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface, style: TextStyle = MaterialTheme.typography.bodyMedium,
    fontWeight: FontWeight? = null) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Text(text, modifier = Modifier.weight(1f, fill = false), color = color, style = style, fontWeight = fontWeight)
        SettingHelpIcon(topic)
    }
}
