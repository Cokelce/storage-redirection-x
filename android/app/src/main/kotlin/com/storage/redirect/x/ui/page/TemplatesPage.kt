package com.storage.redirect.x.ui.page

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import com.storage.redirect.x.data.model.AppRedirectConfig
import com.storage.redirect.x.data.model.MappingEdit
import com.storage.redirect.x.data.model.editMapping
import com.storage.redirect.x.data.repository.TemplateApplyStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.preference.OverlayDropdownPreference
import com.google.gson.JsonArray
import com.google.gson.JsonParseException
import java.io.IOException
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.storage.redirect.x.R
import com.storage.redirect.x.ui.icon.AppIcons
import com.storage.redirect.x.data.model.PathValidationResult
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.repository.PathBrowserRepository
import com.storage.redirect.x.data.repository.TemplateRepository
import com.storage.redirect.x.ui.component.PageMessageState
import com.storage.redirect.x.ui.component.PillButton
import com.storage.redirect.x.ui.component.PAGE_CONTENT_TOP_PADDING
import com.storage.redirect.x.ui.component.PAGE_GROUP_GAP
import com.storage.redirect.x.ui.component.PAGE_HORIZONTAL_PADDING
import com.storage.redirect.x.ui.component.PAGE_ITEM_GAP
import com.storage.redirect.x.ui.component.SrxBackButton
import com.storage.redirect.x.ui.component.SrxScaffold
import com.storage.redirect.x.ui.component.SrxTopAppBar
import com.storage.redirect.x.ui.navigation.PageStackHost
import com.storage.redirect.x.ui.navigation.rememberPageStack
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import com.storage.redirect.x.ui.component.SrxIconButton as IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import top.yukonga.miuix.kmp.window.WindowDialog
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical

private val TEMPLATE_CARD_HORIZONTAL_PADDING = 16.dp
private val TEMPLATE_CARD_VERTICAL_PADDING = 14.dp
private val TEMPLATE_DIALOG_FIELD_SPACING = 8.dp
private val TEMPLATE_DIALOG_BOTTOM_SPACING = 16.dp
private val TEMPLATE_DIALOG_BUTTON_SPACING = 12.dp

@Composable
fun TemplatesPage(onBack: () -> Unit = {}) {
    val templateRepo = remember { TemplateRepository() }
    var templates by remember { mutableStateOf<List<RedirectTemplate>>(emptyList()) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentUser = android.os.Process.myUid() / PER_USER_UID_RANGE
    LaunchedEffect(templateRepo) {
        templateOperation(context) { templateRepo.loadTemplates() }?.let { templates = it }
    }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            templateOperation(context) {
                val content = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                        ?: throw IOException("Cannot open templates")
                }
                templates = templateRepo.importTemplates(content)
                Toast.makeText(context, R.string.templates_import_done, Toast.LENGTH_SHORT).show()
            }
        }
    }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri != null) scope.launch {
            templateOperation(context) {
                val content = templateRepo.exportTemplates(currentUser)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter()?.use { it.write(content) }
                        ?: throw IOException("Cannot write templates")
                }
            }
        }
    }
    // 路由为模板 id
    val editorStack = rememberPageStack<String>()
    val showNameDialog = remember { mutableStateOf(false) }
    var nameDialogInput by remember { mutableStateOf("") }
    var nameDialogError by remember { mutableStateOf(false) }

    PageStackHost(
        stack = editorStack,
        page = { templateId, onEditorBack ->
            // 只取打开时的内容，编辑页自行维护后续修改；删除后的退出转场仍有内容可画
            val template = remember(templateId) { templates.firstOrNull { it.id == templateId } }
            template?.let {
                TemplateEditorPage(
                    template = it,
                    onTemplateChange = { updated, expected ->
                        templateOperation(context) {
                            templates = templateRepo.saveTemplate(updated, expected)
                            templates.first { it.id == templateId }
                        }
                    },
                    onDelete = {
                        templateOperation(context) {
                            templates = templateRepo.deleteTemplate(templateId)
                            onEditorBack()
                        }
                    },
                    onBack = onEditorBack,
                )
            }
        },
    ) {
        TemplateListContent(
            templates = templates,
            onBack = onBack,
            onAdd = {
                nameDialogInput = ""
                nameDialogError = false
                showNameDialog.value = true
            },
            onOpen = { template -> editorStack.push(template.id) },
            onImport = { importFile.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
            onExport = { exportFile.launch("templates.json") },
        )
    }

    WindowDialog(
        show = showNameDialog.value,
        title = stringResource(R.string.templates_add),
        onDismissRequest = { showNameDialog.value = false },
    ) {
        TextField(
            value = nameDialogInput,
            onValueChange = {
                nameDialogInput = it
                nameDialogError = false
            },
            label = stringResource(R.string.templates_name),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("templates_name_input"),
        )
        if (nameDialogError) {
            Spacer(Modifier.height(TEMPLATE_DIALOG_FIELD_SPACING))
            Text(
                text = stringResource(R.string.templates_name_empty),
                color = MiuixTheme.colorScheme.error,
                style = MiuixTheme.textStyles.body2,
            )
        }
        Spacer(Modifier.height(TEMPLATE_DIALOG_BOTTOM_SPACING))
        TemplateDialogButtonRow(
            show = showNameDialog,
            confirmTag = "templates_name_confirm",
            cancelTag = "templates_name_cancel",
            onConfirm = {
                val name = nameDialogInput.trim()
                if (name.isEmpty()) {
                    nameDialogError = true
                    return@TemplateDialogButtonRow false
                }
                scope.launch {
                    val template = RedirectTemplate(name = name, portableUserId = currentUser)
                    templateOperation(context) {
                        templates = templateRepo.saveTemplate(template)
                        editorStack.push(template.id)
                    }
                }
                true
            },
        )
    }
}

@Composable
private fun TemplateListContent(
    templates: List<RedirectTemplate>,
    onBack: () -> Unit,
    onAdd: () -> Unit,
    onOpen: (RedirectTemplate) -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
) {
    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    SrxScaffold(
        modifier = Modifier.testTag("page_templates"),
        topBar = {
            SrxTopAppBar(
                title = stringResource(R.string.templates_title),
                navigationIcon = {
                    SrxBackButton(onClick = onBack, modifier = Modifier.testTag("templates_back_button"))
                },
                actions = {
                    IconButton(onClick = onImport) {
                        Icon(AppIcons.FolderOpen, contentDescription = stringResource(R.string.templates_import_json))
                    }
                    IconButton(onClick = onExport) {
                        Icon(AppIcons.Export, contentDescription = stringResource(R.string.templates_export_json))
                    }
                    IconButton(
                        onClick = onAdd,
                        modifier = Modifier.testTag("templates_add_button"),
                    ) {
                        Icon(
                            AppIcons.Add,
                            contentDescription = stringResource(R.string.templates_add),
                            tint = MiuixTheme.colorScheme.primary,
                        )
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
    ) { padding ->
        if (templates.isEmpty()) {
            PageMessageState(
                icon = AppIcons.Layers,
                title = stringResource(R.string.templates_empty),
                message = stringResource(R.string.empty_templates_summary),
                contentPadding = padding,
                modifier = Modifier.testTag("templates_empty_state"),
                action = {
                    PillButton(text = stringResource(R.string.templates_add), onClick = onAdd)
                },
            )
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = PAGE_HORIZONTAL_PADDING),
                overscrollEffect = null,
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding(),
                    bottom = padding.calculateBottomPadding(),
                ),
            ) {
                item { Spacer(Modifier.height(PAGE_CONTENT_TOP_PADDING)) }
                items(templates, key = { it.id }) { template ->
                    TemplateCard(template = template, onClick = { onOpen(template) })
                    Spacer(Modifier.height(PAGE_ITEM_GAP))
                }
                item { Spacer(Modifier.height(PAGE_GROUP_GAP)) }
            }
        }
    }
}

@Composable
private fun TemplateEditorPage(
    template: RedirectTemplate,
    onTemplateChange: suspend (RedirectTemplate, RedirectTemplate) -> RedirectTemplate?,
    onDelete: suspend () -> Unit,
    onBack: () -> Unit,
) {
    var currentTemplate by remember(template.id) { mutableStateOf(template.normalized()) }
    val currentUser = android.os.Process.myUid() / PER_USER_UID_RANGE
    val userIds = currentTemplate.userIds
    var userId by remember(template.id) { mutableIntStateOf(currentUser.takeIf { it in userIds } ?: userIds.firstOrNull() ?: currentUser) }
    val profile = requireNotNull(currentTemplate.profileFor(userId))
    val rules = AppRedirectConfig.fromUserJson("", profile)
    val showRenameDialog = remember { mutableStateOf(false) }
    val showTemplateDeleteDialog = remember { mutableStateOf(false) }
    var renameInput by remember { mutableStateOf(currentTemplate.name) }
    var renameError by remember { mutableStateOf(false) }

    val context = LocalContext.current
    val pathBrowserRepo = remember { PathBrowserRepository() }
    val browseStack = rememberPageStack<TemplateBrowseTarget>()

    val showMappingDialog = remember { mutableStateOf(false) }
    var mappingIndex by remember { mutableStateOf<Int?>(null) }
    var dialogMappingRequestPathInput by remember { mutableStateOf("") }
    var dialogMappingFinalPathInput by remember { mutableStateOf("") }
    var mappingDialogErrorResId by remember { mutableStateOf<Int?>(null) }

    val showDeleteDialog = remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<TemplateDeleteTarget?>(null) }

    val scope = rememberCoroutineScope()
    var isSaving by remember { mutableStateOf(false) }

    fun updateTemplate(updated: RedirectTemplate): Boolean {
        if (isSaving) return false
        isSaving = true
        scope.launch {
            try {
                onTemplateChange(updated.normalized(), currentTemplate)?.let { currentTemplate = it }
            } finally {
                isSaving = false
            }
        }
        return true
    }

    fun updateRules(updated: AppRedirectConfig): Boolean {
        val next = profile.deepCopy()
        if (updated.pathMappings != rules.pathMappings && !AppRedirectConfig.writeMappings(next, updated.pathMappings)) {
            Toast.makeText(context, R.string.templates_rules_unsupported, Toast.LENGTH_SHORT).show()
            return false
        }
        val before = rules.toUserJson()
        val after = updated.toUserJson()
        for (field in listOf("allowed_real_paths", "sandboxed_paths", "read_only_paths", "mapping_mode_only", "enabled")) {
            if (before.get(field) == after.get(field)) continue
            if (field in RedirectTemplate.pathKeys && TemplateRepository.readPaths(profile, field) == null) {
                Toast.makeText(context, R.string.templates_rules_unsupported, Toast.LENGTH_SHORT).show()
                return false
            }
            val value = after.get(field)
            if (value != null) next.add(field, value)
            else if (field == "mapping_mode_only") next.addProperty(field, false)
            else next.add(field, JsonArray())
        }
        return updateTemplate(currentTemplate.withProfile(userId, next))
    }

    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())

    PageStackHost(
        stack = browseStack,
        page = { target, onBrowserBack ->
            PathBrowserPage(
                browserRepository = pathBrowserRepo,
                userId = userId,
                multiSelect = true,
                allowExclude = true,
                onBack = onBrowserBack,
                onPathSelect = {},
                onPathsSelect = { paths ->
                    val validPaths = paths.mapNotNull { raw ->
                        if (target == TemplateBrowseTarget.Path) {
                            (RedirectConfig.validateRealPathRule(raw) as? PathValidationResult.Valid)?.normalized
                        } else RedirectConfig.normalizePolicyPath(raw)
                    }
                    if (validPaths.isEmpty()) {
                        Toast.makeText(context, R.string.rule_config_browser_invalid_path, Toast.LENGTH_SHORT).show()
                    } else {
                        updateRules(when (target) {
                            TemplateBrowseTarget.Path -> rules.copy(allowedRealPaths = (rules.allowedRealPaths + validPaths).distinct())
                            TemplateBrowseTarget.Sandbox -> rules.copy(sandboxedPaths = (rules.sandboxedPaths + validPaths).distinct())
                            TemplateBrowseTarget.ReadOnly -> rules.copy(readOnlyPaths = (rules.readOnlyPaths + validPaths).distinct())
                        })
                        if (validPaths.size < paths.size) {
                            Toast.makeText(context, R.string.rule_config_paths_partially_invalid, Toast.LENGTH_SHORT).show()
                        }
                    }
                    onBrowserBack()
                },
            )
        },
    ) {
        SrxScaffold(
            modifier = Modifier.testTag("page_template_editor"),
            topBar = {
                SrxTopAppBar(
                    title = currentTemplate.name,
                    navigationIcon = {
                        SrxBackButton(onClick = onBack, modifier = Modifier.testTag("template_editor_back_button"))
                    },
                    actions = {
                        IconButton(
                            onClick = {
                                renameInput = currentTemplate.name
                                renameError = false
                                showRenameDialog.value = true
                            },
                            modifier = Modifier.testTag("template_rename_button"),
                        ) {
                            Icon(AppIcons.Edit, contentDescription = stringResource(R.string.common_edit))
                        }
                        IconButton(
                            onClick = { showTemplateDeleteDialog.value = true },
                            modifier = Modifier.testTag("template_delete_button"),
                        ) {
                            Icon(AppIcons.Delete, contentDescription = stringResource(R.string.templates_delete))
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .overScrollVertical()
                    .nestedScroll(scrollBehavior.nestedScrollConnection)
                    .padding(horizontal = PAGE_HORIZONTAL_PADDING),
                overscrollEffect = null,
                contentPadding = PaddingValues(
                    top = padding.calculateTopPadding(),
                    bottom = padding.calculateBottomPadding(),
                ),
            ) {
                if (userIds.isNotEmpty()) item {
                    Card(Modifier.fillMaxWidth()) {
                        OverlayDropdownPreference(
                            title = stringResource(R.string.templates_profile_user),
                            items = userIds.map { it.toString() },
                            selectedIndex = userIds.indexOf(userId),
                            onSelectedIndexChange = { userId = userIds[it] },
                        )
                    }
                }
                item {
                    Card(Modifier.fillMaxWidth()) {
                        OverlayDropdownPreference(
                            title = stringResource(R.string.rule_work_mode),
                            items = listOf(stringResource(R.string.rule_mode_whitelist), stringResource(R.string.rule_mode_blacklist)),
                            selectedIndex = if (rules.isMappingModeOnly) 1 else 0,
                            onSelectedIndexChange = { updateRules(rules.copy(isMappingModeOnly = it == 1)) },
                        )
                    }
                }
                item {
                    key(userId) {
                        RuleSectionTitle(stringResource(R.string.rule_sandboxed_paths))
                        RulePolicyPathsCard(rules.sandboxedPaths, { updateRules(rules.copy(sandboxedPaths = it)) }) {
                            browseStack.push(TemplateBrowseTarget.Sandbox)
                        }
                        RuleSectionTitle(stringResource(R.string.rule_read_only_paths))
                        RulePolicyPathsCard(rules.readOnlyPaths, { updateRules(rules.copy(readOnlyPaths = it)) }) {
                            browseStack.push(TemplateBrowseTarget.ReadOnly)
                        }
                    }
                }
                item {
                    RuleSectionTitle(
                        title = stringResource(
                            R.string.rule_config_section_count,
                            stringResource(R.string.rule_config_allowed_paths),
                            rules.allowedRealPaths.size,
                        ),
                    )
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        if (rules.allowedRealPaths.isEmpty()) {
                            RuleEmptyRow(stringResource(R.string.rule_config_no_paths))
                        }
                        rules.allowedRealPaths.forEachIndexed { index, path ->
                            AllowedPathRow(
                                path = path,
                                onDelete = {
                                    deleteTarget = TemplateDeleteTarget.Path(index)
                                    showDeleteDialog.value = true
                                },
                                modifier = Modifier.testTag("template_allowed_path_item_$index"),
                            )
                        }
                        CardActionRow {
                            CardActionButton(
                                icon = AppIcons.Add,
                                text = stringResource(R.string.rule_config_add_path),
                                onClick = { browseStack.push(TemplateBrowseTarget.Path) },
                                modifier = Modifier.testTag("template_add_allowed_path"),
                            )
                        }
                    }
                }

                item {
                    RuleSectionTitle(
                        title = stringResource(
                            R.string.rule_config_section_count,
                            stringResource(R.string.rule_config_path_mappings),
                            rules.pathMappings.size,
                        ),
                    )
                }
                item {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        if (rules.pathMappings.isEmpty()) {
                            RuleEmptyRow(stringResource(R.string.rule_config_no_mappings))
                        }
                        rules.pathMappings.forEachIndexed { index, mapping ->
                            PathMappingRow(
                                requestPath = mapping.requestPath,
                                finalPath = mapping.finalPath,
                                onDelete = {
                                    deleteTarget = TemplateDeleteTarget.Mapping(index)
                                    showDeleteDialog.value = true
                                },
                                modifier = Modifier.testTag("template_mapping_item_$index"),
                                onEdit = {
                                    mappingIndex = index
                                    dialogMappingRequestPathInput = mapping.requestPath
                                    dialogMappingFinalPathInput = mapping.finalPath
                                    mappingDialogErrorResId = null
                                    showMappingDialog.value = true
                                },
                            )
                        }
                        CardActionRow {
                            CardActionButton(
                                icon = AppIcons.Add,
                                text = stringResource(R.string.rule_config_add_mapping),
                                onClick = {
                                    mappingIndex = null
                                    dialogMappingRequestPathInput = ""
                                    dialogMappingFinalPathInput = ""
                                    mappingDialogErrorResId = null
                                    showMappingDialog.value = true
                                },
                                modifier = Modifier.testTag("template_add_mapping"),
                            )
                        }
                    }
                }

                item { Spacer(Modifier.height(PAGE_GROUP_GAP)) }
            }
        }
    }

    WindowDialog(
        show = showRenameDialog.value,
        title = stringResource(R.string.templates_edit),
        onDismissRequest = { showRenameDialog.value = false },
    ) {
        TextField(
            value = renameInput,
            onValueChange = {
                renameInput = it
                renameError = false
            },
            label = stringResource(R.string.templates_name),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("template_rename_input"),
        )
        if (renameError) {
            Spacer(Modifier.height(TEMPLATE_DIALOG_FIELD_SPACING))
            Text(
                text = stringResource(R.string.templates_name_empty),
                color = MiuixTheme.colorScheme.error,
                style = MiuixTheme.textStyles.body2,
            )
        }
        Spacer(Modifier.height(TEMPLATE_DIALOG_BOTTOM_SPACING))
        TemplateDialogButtonRow(
            show = showRenameDialog,
            confirmTag = "template_rename_confirm",
            cancelTag = "template_rename_cancel",
            onConfirm = {
                val name = renameInput.trim()
                if (name.isEmpty()) {
                    renameError = true
                    return@TemplateDialogButtonRow false
                }
                updateTemplate(currentTemplate.copy(name = name))
            },
        )
    }

    WindowDialog(
        show = showMappingDialog.value,
        title = stringResource(R.string.rule_config_add_mapping),
        summary = stringResource(R.string.rule_config_mapping_hint),
        onDismissRequest = {
            mappingDialogErrorResId = null
            showMappingDialog.value = false
        },
    ) {
        RulePathField(
            value = dialogMappingRequestPathInput,
            onValueChange = {
                dialogMappingRequestPathInput = it
                mappingDialogErrorResId = null
            },
            label = stringResource(R.string.rule_config_mapping_request_path),
            modifier = Modifier.testTag("template_mapping_request_input"),
        )
        MappingDirectionArrow()
        RulePathField(
            value = dialogMappingFinalPathInput,
            onValueChange = {
                dialogMappingFinalPathInput = it
                mappingDialogErrorResId = null
            },
            label = stringResource(R.string.rule_config_mapping_final_path),
            modifier = Modifier.testTag("template_mapping_final_input"),
        )
        mappingDialogErrorResId?.let { errorResId ->
            Spacer(Modifier.height(TEMPLATE_DIALOG_FIELD_SPACING))
            Text(
                text = stringResource(errorResId),
                color = MiuixTheme.colorScheme.error,
                style = MiuixTheme.textStyles.body2,
            )
        }
        Spacer(Modifier.height(TEMPLATE_DIALOG_BOTTOM_SPACING))
        TemplateDialogButtonRow(
            show = showMappingDialog,
            confirmTag = "template_mapping_confirm",
            cancelTag = "template_mapping_cancel",
            onConfirm = {
                when (val edit = editMapping(
                    rules.pathMappings, mappingIndex, dialogMappingRequestPathInput, dialogMappingFinalPathInput,
                    packageName = "", userId = userId, supportsBranchMappings = true, isSharedUid = false,
                )) {
                    is MappingEdit.Rejected -> {
                        mappingDialogErrorResId = edit.problem.messageId()
                        false
                    }
                    is MappingEdit.Accepted -> updateRules(rules.copy(pathMappings = edit.mappings))
                }
            },
        )
    }

    val isDeletePath = deleteTarget is TemplateDeleteTarget.Path
    WindowDialog(
        show = showDeleteDialog.value,
        title = stringResource(if (isDeletePath) R.string.rule_config_delete_path else R.string.rule_config_delete_mapping),
        summary = stringResource(
            if (isDeletePath) R.string.rule_config_delete_confirm else R.string.rule_config_delete_mapping_confirm,
        ),
        onDismissRequest = { showDeleteDialog.value = false },
    ) {
        TemplateDialogButtonRow(
            show = showDeleteDialog,
            confirmText = stringResource(R.string.common_delete),
            confirmTag = "template_rule_delete_confirm",
            cancelTag = "template_rule_delete_cancel",
            onConfirm = {
                val target = deleteTarget ?: return@TemplateDialogButtonRow true
                when (target) {
                    is TemplateDeleteTarget.Path -> {
                        val paths = rules.allowedRealPaths.toMutableList()
                        if (target.index in paths.indices) {
                            paths.removeAt(target.index)
                            if (!updateRules(rules.copy(allowedRealPaths = paths))) return@TemplateDialogButtonRow false
                        }
                    }
                    is TemplateDeleteTarget.Mapping -> {
                        val mappings = rules.pathMappings.toMutableList()
                        if (target.index in mappings.indices) {
                            mappings.removeAt(target.index)
                            if (!updateRules(rules.copy(pathMappings = mappings))) return@TemplateDialogButtonRow false
                        }
                    }
                }
                true
            },
        )
    }

    WindowDialog(
        show = showTemplateDeleteDialog.value,
        title = stringResource(R.string.templates_delete),
        summary = stringResource(R.string.templates_delete_confirm, currentTemplate.name),
        onDismissRequest = { showTemplateDeleteDialog.value = false },
    ) {
        TemplateDialogButtonRow(
            show = showTemplateDeleteDialog,
            confirmText = stringResource(R.string.common_delete),
            confirmTag = "template_delete_confirm",
            cancelTag = "template_delete_cancel",
            onConfirm = {
                if (isSaving) return@TemplateDialogButtonRow false
                isSaving = true
                scope.launch {
                    try {
                        onDelete()
                    } finally {
                        isSaving = false
                    }
                }
                true
            },
        )
    }
}

// 模板卡片：名称 + 规则数量，点按进入编辑
@Composable
private fun TemplateCard(template: RedirectTemplate, onClick: () -> Unit) {
    val summaryColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("template_item_${template.id}"),
        insideMargin = PaddingValues(horizontal = TEMPLATE_CARD_HORIZONTAL_PADDING, vertical = TEMPLATE_CARD_VERTICAL_PADDING),
        onClick = onClick,
        pressFeedbackType = PressFeedbackType.Sink,
        showIndication = true,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = template.name,
                    style = MiuixTheme.textStyles.title4,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (template.userIds.isEmpty()) stringResource(R.string.templates_profile_portable)
                    else stringResource(R.string.templates_profile_users, template.userIds.joinToString()),
                    modifier = Modifier.padding(top = 2.dp),
                    style = MiuixTheme.textStyles.body2,
                    color = summaryColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                AppIcons.ChevronRight,
                contentDescription = null,
                modifier = Modifier.padding(start = 8.dp).size(18.dp),
                tint = summaryColor,
            )
        }
    }
}

@Composable
private fun TemplateDialogButtonRow(
    show: MutableState<Boolean>,
    confirmText: String = stringResource(R.string.common_ok),
    confirmTag: String = "template_dialog_confirm",
    cancelTag: String = "template_dialog_cancel",
    onConfirm: () -> Boolean,
) {
    Row {
        TextButton(
            text = stringResource(R.string.common_cancel),
            onClick = { show.value = false },
            modifier = Modifier
                .weight(1f)
                .testTag(cancelTag),
        )
        Spacer(Modifier.width(TEMPLATE_DIALOG_BUTTON_SPACING))
        TextButton(
            text = confirmText,
            colors = ButtonDefaults.textButtonColorsPrimary(),
            onClick = {
                val shouldClose = onConfirm()
                if (shouldClose) {
                    show.value = false
                }
            },
            modifier = Modifier
                .weight(1f)
                .testTag(confirmTag),
        )
    }
}

private sealed class TemplateDeleteTarget {
    data class Path(val index: Int) : TemplateDeleteTarget()
    data class Mapping(val index: Int) : TemplateDeleteTarget()
}

private const val PER_USER_UID_RANGE = 100000

private enum class TemplateBrowseTarget {
    Path, Sandbox, ReadOnly,
}

internal fun TemplateApplyStatus.messageId(): Int = when (this) {
    TemplateApplyStatus.Saved -> R.string.apps_template_apply_success
    TemplateApplyStatus.MissingUser -> R.string.templates_missing_user
    TemplateApplyStatus.UnsupportedRules -> R.string.templates_rules_unsupported
    TemplateApplyStatus.WriteFailed -> R.string.templates_write_failed
}

internal suspend fun <T> templateOperation(context: android.content.Context, action: suspend () -> T): T? {
    try {
        return action()
    } catch (_: IOException) {
        Toast.makeText(context, R.string.templates_exchange_failed, Toast.LENGTH_SHORT).show()
    } catch (_: JsonParseException) {
        Toast.makeText(context, R.string.templates_exchange_failed, Toast.LENGTH_SHORT).show()
    }
    return null
}
