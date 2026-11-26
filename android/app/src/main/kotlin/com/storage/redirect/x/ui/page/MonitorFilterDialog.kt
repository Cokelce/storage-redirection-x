package com.storage.redirect.x.ui.page

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.storage.redirect.x.R
import com.storage.redirect.x.data.repository.MonitorCaptureFilters
import com.storage.redirect.x.data.repository.MonitorFilterSaveResult
import com.storage.redirect.x.data.repository.MonitorFilterSnapshot
import com.storage.redirect.x.data.repository.MonitorFilterStore
import com.storage.redirect.x.data.repository.parseMonitorRuleLines
import com.storage.redirect.x.ui.component.PillButton
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun MonitorFilterDialog(onDismiss: () -> Unit) {
    val store = remember { MonitorFilterStore() }
    val scope = rememberCoroutineScope()
    var snapshot by remember { mutableStateOf<MonitorFilterSnapshot?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var isLoading by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var paths by remember { mutableStateOf("") }
    var operations by remember { mutableStateOf("") }

    LaunchedEffect(attempt) {
        isLoading = true
        val loaded = store.read()
        snapshot = loaded
        if (loaded != null) {
            paths = loaded.filters.paths.joinToString("\n")
            operations = loaded.filters.operations.joinToString("\n")
        }
        error = if (loaded == null) R.string.file_monitor_capture_rules_unavailable else null
        isLoading = false
    }

    fun clearSaveErrorOnEdit() {
        if (error != R.string.file_monitor_capture_conflict) error = null
    }

    fun save(current: MonitorFilterSnapshot) {
        val pathRules = parseMonitorRuleLines(paths, current.filters.paths) { MonitorCaptureFilters.normalizePath(it) }
        val operationRules = parseMonitorRuleLines(operations, current.filters.operations) { MonitorCaptureFilters.normalizeOperation(it) }
        if (pathRules == null || operationRules == null) {
            error = if (pathRules == null) R.string.file_monitor_capture_invalid_paths else R.string.file_monitor_capture_invalid_operations
            return
        }
        isSaving = true
        error = null
        scope.launch {
            val result = try {
                store.save(current, MonitorCaptureFilters(pathRules, operationRules))
            } finally {
                isSaving = false
            }
            when (result) {
                MonitorFilterSaveResult.SAVED -> onDismiss()
                MonitorFilterSaveResult.CHANGED -> error = R.string.file_monitor_capture_conflict
                MonitorFilterSaveResult.FAILED -> error = R.string.file_monitor_capture_save_failed
            }
        }
    }

    WindowDialog(
        show = true,
        title = stringResource(R.string.file_monitor_capture_rules),
        onDismissRequest = { if (!isSaving) onDismiss() },
    ) {
        val current = snapshot
        val needsReload = error == R.string.file_monitor_capture_conflict
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (isLoading) {
                CircularProgressIndicator()
            } else if (current != null) {
                Column(
                    modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.file_monitor_capture_edit_hint), style = MiuixTheme.textStyles.body2)
                    TextField(
                        value = paths,
                        onValueChange = { paths = it; clearSaveErrorOnEdit() },
                        modifier = Modifier.fillMaxWidth().testTag("monitor_excluded_paths"),
                        label = stringResource(R.string.file_monitor_capture_edit_paths),
                        enabled = !isSaving,
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                    )
                    if (paths.lineSequence().any(::isAndroidDataExclusion)) {
                        PillButton(
                            text = stringResource(R.string.file_monitor_capture_remove_android_data),
                            onClick = {
                                paths = paths.lineSequence().filterNot(::isAndroidDataExclusion).joinToString("\n")
                                clearSaveErrorOnEdit()
                            },
                            enabled = !isSaving,
                        )
                    }
                    TextField(
                        value = operations,
                        onValueChange = { operations = it; clearSaveErrorOnEdit() },
                        modifier = Modifier.fillMaxWidth().testTag("monitor_excluded_operations"),
                        label = stringResource(R.string.file_monitor_capture_edit_operations),
                        enabled = !isSaving,
                        singleLine = false,
                        minLines = 2,
                        maxLines = 4,
                    )
                    Text(stringResource(R.string.file_monitor_capture_limits), style = MiuixTheme.textStyles.body2)
                }
            }
            error?.let {
                Text(stringResource(it), color = MiuixTheme.colorScheme.error, style = MiuixTheme.textStyles.body2)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(
                    text = stringResource(R.string.common_cancel),
                    onClick = onDismiss,
                    enabled = !isSaving,
                    modifier = Modifier.weight(1f),
                )
                when {
                    !isLoading && (current == null || needsReload) -> PillButton(
                        text = stringResource(R.string.file_monitor_capture_reload),
                        onClick = { attempt++ },
                        modifier = Modifier.weight(1f),
                    )
                    !isLoading && current != null -> PillButton(
                        text = stringResource(if (isSaving) R.string.file_monitor_capture_saving else R.string.common_save),
                        onClick = { save(current) },
                        enabled = !isSaving && (paths != current.filters.paths.joinToString("\n") ||
                            operations != current.filters.operations.joinToString("\n")),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                        modifier = Modifier.weight(1f).testTag("monitor_save_capture_rules"),
                    )
                }
            }
        }
    }
}

private fun isAndroidDataExclusion(line: String): Boolean =
    MonitorCaptureFilters.normalizePath(line, isLegacy = true)?.equals("Android/data", ignoreCase = true) == true
