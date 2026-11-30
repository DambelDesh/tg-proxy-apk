package com.amurcanov.tgwsproxy.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import com.amurcanov.tgwsproxy.UpdateInstaller
import com.amurcanov.tgwsproxy.R
import java.io.File
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.amurcanov.tgwsproxy.AppReleaseInfo
import com.amurcanov.tgwsproxy.RemoteVersionSource

@Composable
fun AppUpdateDialog(
    release: AppReleaseInfo,
    onPostpone: () -> Unit,
    onUpdate: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember(release.versionTag) { mutableStateOf<Job?>(null) }
    var busy by remember(release.versionTag) { mutableStateOf(false) }
    var received by remember(release.versionTag) { mutableLongStateOf(0L) }
    var total by remember(release.versionTag) { mutableLongStateOf(0L) }
    var ready by remember(release.versionTag) { mutableStateOf<File?>(null) }
    var permissionNeeded by remember(release.versionTag) { mutableStateOf(false) }
    var failed by remember(release.versionTag) { mutableStateOf(false) }
    val isTagOnly = release.source == RemoteVersionSource.Tag
    val title = if (isTagOnly) stringResource(com.amurcanov.tgwsproxy.R.string.update_new_tag_title) else stringResource(com.amurcanov.tgwsproxy.R.string.update_available_title)
    val description = if (isTagOnly) {
        stringResource(com.amurcanov.tgwsproxy.R.string.update_new_tag_description, release.versionTag)
    } else {
        stringResource(com.amurcanov.tgwsproxy.R.string.update_available_description, release.versionTag)
    }
    val actionLabel = stringResource(com.amurcanov.tgwsproxy.R.string.update_action)

    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        )
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 8.dp,
            modifier = Modifier.fillMaxWidth(0.92f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Update,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = release.versionTag,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 20.sp
                )

                if (busy) {
                    if (total > 0) {
                        val fraction = (received.toFloat() / total).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.primary, trackColor = MaterialTheme.colorScheme.surfaceVariant)
                        Text(stringResource(R.string.update_progress, (fraction * 100).toInt()), color = MaterialTheme.colorScheme.onSurface)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.primary)
                        Text(stringResource(R.string.update_downloading), color = MaterialTheme.colorScheme.onSurface)
                    }
                }
                if (permissionNeeded) Text(stringResource(R.string.update_permission_hint), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (ready != null && !busy && !permissionNeeded) Text(stringResource(R.string.update_ready), color = MaterialTheme.colorScheme.onSurface)
                if (failed) Text(stringResource(R.string.update_download_error), color = MaterialTheme.colorScheme.error)

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = { job?.cancel(); onPostpone() },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        Text(
                            text = stringResource(if (busy) R.string.update_cancel else R.string.later),
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Button(
                        enabled = !busy,
                        onClick = {
                            if (isTagOnly) { onUpdate(); return@Button }
                            busy = true
                            failed = false
                            job = scope.launch {
                                try {
                                    val apk = ready ?: UpdateInstaller.download(context, release) { done, size ->
                                        received = done
                                        total = size
                                    }
                                    ready = apk
                                    if (!UpdateInstaller.canInstall(context)) {
                                        permissionNeeded = true
                                        UpdateInstaller.requestPermission(context)
                                    } else {
                                        permissionNeeded = false
                                        UpdateInstaller.install(context, release, apk)
                                        onUpdate()
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    failed = true
                                    ready = null
                                    android.util.Log.w("TgWsProxy", "[WARN] Update download/install failed", e)
                                } finally { busy = false }
                            }
                        },
                        modifier = Modifier
                            .weight(1f)
                            .height(50.dp),
                        shape = RoundedCornerShape(22.dp)
                    ) {
                        Text(
                            text = if (ready != null) stringResource(R.string.update_install) else actionLabel,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
