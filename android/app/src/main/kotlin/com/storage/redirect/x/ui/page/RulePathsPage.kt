package com.storage.redirect.x.ui.page

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import com.storage.redirect.x.R
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.ui.component.PAGE_HORIZONTAL_PADDING
import com.storage.redirect.x.ui.component.SrxBackButton
import com.storage.redirect.x.ui.component.SrxScaffold
import com.storage.redirect.x.ui.component.SrxTopAppBar
import com.storage.redirect.x.ui.icon.AppIcons
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.window.WindowDialog

@Composable
internal fun RulePolicyOptions(
    isBlacklistMode: Boolean,
    readOnlyCount: Int,
    onModeChange: (Boolean) -> Unit,
    onReadOnly: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        val readOnlyTitle = stringResource(R.string.rule_read_only_paths)
        ArrowPreference(
            title = stringResource(R.string.rule_config_section_count, readOnlyTitle, readOnlyCount),
            onClick = onReadOnly,
            modifier = Modifier.testTag("rule_read_only_paths"),
        )
        OverlayDropdownPreference(
            title = stringResource(R.string.rule_work_mode),
            items = listOf(stringResource(R.string.rule_mode_whitelist), stringResource(R.string.rule_mode_blacklist)),
            selectedIndex = if (isBlacklistMode) 1 else 0,
            onSelectedIndexChange = { if ((it == 1) != isBlacklistMode) onModeChange(it == 1) },
            modifier = Modifier.testTag("rule_mapping_mode_only"),
        )
    }
}

@Composable
internal fun RuleReadOnlyPathsPage(
    paths: List<String>,
    onChange: (List<String>) -> Unit,
    onBrowse: () -> Unit,
    onBack: () -> Unit,
) {
    SrxScaffold(topBar = {
        SrxTopAppBar(title = stringResource(R.string.rule_read_only_paths), navigationIcon = { SrxBackButton(onClick = onBack) })
    }) { padding ->
        LazyColumn(contentPadding = padding, modifier = Modifier.padding(horizontal = PAGE_HORIZONTAL_PADDING)) {
            item {
                RulePolicyPathsCard(paths, onChange, onBrowse)
            }
        }
    }
}

@Composable
internal fun RulePolicyPathsCard(paths: List<String>, onChange: (List<String>) -> Unit, onBrowse: () -> Unit) {
    val showEditor = remember { mutableStateOf(false) }
    val showDelete = remember { mutableStateOf(false) }
    var index by remember { mutableStateOf<Int?>(null) }
    var input by remember { mutableStateOf("") }
    var hasError by remember { mutableStateOf(false) }

    fun edit(target: Int?) {
        index = target
        input = target?.let(paths::get).orEmpty()
        hasError = false
        showEditor.value = true
    }

    Card(Modifier.fillMaxWidth()) {
        if (paths.isEmpty()) RuleEmptyRow(stringResource(R.string.rule_policy_no_paths))
        paths.forEachIndexed { i, path ->
            AllowedPathRow(path, onDelete = { index = i; showDelete.value = true }, modifier = Modifier.clickable { edit(i) })
        }
        CardActionRow {
            CardActionButton(AppIcons.Add, stringResource(R.string.rule_config_add_path), onClick = { edit(null) })
            CardActionButton(AppIcons.FolderOpen, stringResource(R.string.rule_config_browse), onClick = onBrowse)
        }
    }
    WindowDialog(
        show = showEditor.value,
        title = stringResource(if (index == null) R.string.rule_config_add_path else R.string.common_edit),
        onDismissRequest = { showEditor.value = false },
    ) {
        Column {
            RulePathField(input, { input = it; hasError = false }, stringResource(R.string.rule_policy_path_hint))
            if (hasError) {
                Text(stringResource(R.string.rule_config_browser_invalid_path), color = MiuixTheme.colorScheme.error)
            }
            DialogButtonRow(showEditor) {
                val path = RedirectConfig.normalizePolicyPath(input)
                if (path == null) {
                    hasError = true
                    false
                } else {
                    val updated = paths.toMutableList()
                    val target = index
                    if (target == null) updated.add(path) else if (target in updated.indices) updated[target] = path
                    onChange(updated.distinctBy { it.lowercase() })
                    true
                }
            }
        }
    }
    WindowDialog(
        show = showDelete.value,
        title = stringResource(R.string.rule_config_delete_path),
        summary = stringResource(R.string.rule_config_delete_confirm),
        onDismissRequest = { showDelete.value = false },
    ) {
        DialogButtonRow(showDelete, stringResource(R.string.common_delete)) {
            onChange(paths.filterIndexed { i, _ -> i != index })
            true
        }
    }
}
