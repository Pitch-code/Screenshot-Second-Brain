package com.shelfie.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.shelfie.core.classify.UserRule
import com.shelfie.core.classify.UserRuleKeyword
import com.shelfie.core.designsystem.category.labelRes
import com.shelfie.core.model.ScreenshotCategory

/** Persisted sorting-rule rows and their mutation dialogs. */
@Composable
internal fun SortingRules(
    rules: List<UserRule>,
    preview: SettingsRulePreviewState,
    mutation: RuleMutationUiState,
    onPreviewKeywordChanged: (String) -> Unit,
    onSave: (Long, String, ScreenshotCategory) -> Unit,
    onDelete: (Long) -> Unit,
    onMutationHandled: () -> Unit,
) {
    var editingRuleId by rememberSaveable { mutableStateOf<Long?>(null) }
    var deletingRuleId by rememberSaveable { mutableStateOf<Long?>(null) }
    val editingRule = editingRuleId?.let { id -> rules.firstOrNull { it.id == id } }
    val deletingRule = deletingRuleId?.let { id -> rules.firstOrNull { it.id == id } }

    LaunchedEffect(mutation) {
        when {
            mutation.closesEditDialog(editingRuleId) -> {
                onPreviewKeywordChanged("")
                editingRuleId = null
                onMutationHandled()
            }
            mutation.closesDeleteDialog(deletingRuleId) -> {
                deletingRuleId = null
                onMutationHandled()
            }
        }
    }

    editingRule?.let { rule ->
        val isSaving = mutation == RuleMutationUiState.Saving(rule.id)
        RuleEditDialog(
            rule = rule,
            allRules = rules,
            preview = preview,
            isSaving = isSaving,
            onPreviewKeywordChanged = onPreviewKeywordChanged,
            onDismiss = {
                if (!isSaving) {
                    onPreviewKeywordChanged("")
                    editingRuleId = null
                    onMutationHandled()
                }
            },
            onSave = { keyword, category ->
                onSave(rule.id, keyword, category)
            },
        )
    }

    deletingRule?.let { rule ->
        val isDeleting = mutation == RuleMutationUiState.Deleting(rule.id)
        AlertDialog(
            onDismissRequest = {
                if (!isDeleting) {
                    deletingRuleId = null
                    onMutationHandled()
                }
            },
            title = {
                Text(stringResource(R.string.settings_rule_delete_title, rule.keyword))
            },
            text = {
                Text(stringResource(R.string.settings_rule_delete_explanation, rule.keyword))
            },
            confirmButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = { onDelete(rule.id) },
                ) {
                    Text(
                        text = stringResource(R.string.settings_rule_delete_confirm),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !isDeleting,
                    onClick = {
                        deletingRuleId = null
                        onMutationHandled()
                    },
                ) {
                    Text(stringResource(R.string.settings_rule_cancel))
                }
            },
        )
    }

    if (rules.isEmpty()) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.settings_rules_empty_title)) },
            supportingContent = { Text(stringResource(R.string.settings_rules_empty_detail)) },
        )
        return
    }

    Column {
        rules.forEachIndexed { index, rule ->
            ListItem(
                headlineContent = {
                    Text(stringResource(R.string.settings_rule_keyword, rule.keyword))
                },
                supportingContent = {
                    Column {
                        Text(
                            stringResource(
                                R.string.settings_rule_target,
                                stringResource(rule.category.labelRes),
                            ),
                        )
                        if (!rule.keywordValidation.isValid) {
                            Text(
                                text = stringResource(R.string.settings_rule_legacy_invalid),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
                trailingContent = {
                    val editDescription = stringResource(
                        R.string.settings_rule_edit_accessibility,
                        rule.keyword,
                    )
                    val deleteDescription = stringResource(
                        R.string.settings_rule_delete_accessibility,
                        rule.keyword,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                        TextButton(
                            modifier = Modifier.semantics {
                                contentDescription = editDescription
                            },
                            onClick = {
                                onMutationHandled()
                                editingRuleId = rule.id
                            },
                        ) {
                            Text(stringResource(R.string.settings_rule_edit))
                        }
                        TextButton(
                            modifier = Modifier.semantics {
                                contentDescription = deleteDescription
                            },
                            onClick = {
                                onMutationHandled()
                                deletingRuleId = rule.id
                            },
                        ) {
                            Text(
                                text = stringResource(R.string.settings_rule_delete),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                },
            )
            if (index != rules.lastIndex) HorizontalDivider()
        }
    }
}

@Composable
private fun RuleEditDialog(
    rule: UserRule,
    allRules: List<UserRule>,
    preview: SettingsRulePreviewState,
    isSaving: Boolean,
    onPreviewKeywordChanged: (String) -> Unit,
    onDismiss: () -> Unit,
    onSave: (String, ScreenshotCategory) -> Unit,
) {
    var keyword by rememberSaveable(rule.id) { mutableStateOf(rule.keyword) }
    var category by rememberSaveable(rule.id) { mutableStateOf(rule.category) }
    val validation = remember(keyword) { UserRuleKeyword.validate(keyword) }
    val isDuplicate = validation.isValid && allRules.any { other ->
        other.id != rule.id &&
            UserRuleKeyword.areEquivalent(other.keyword, validation.normalized)
    }

    LaunchedEffect(rule.id, keyword) {
        onPreviewKeywordChanged(keyword)
    }

    AlertDialog(
        onDismissRequest = { if (!isSaving) onDismiss() },
        title = { Text(stringResource(R.string.settings_rule_edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = keyword,
                    onValueChange = { keyword = it },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isSaving,
                    label = { Text(stringResource(R.string.settings_rule_keyword_label)) },
                    singleLine = true,
                    isError = !validation.isValid || isDuplicate,
                )

                Text(
                    text = stringResource(R.string.settings_rule_text_only_explanation),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                when {
                    !validation.isValid -> Text(
                        text = stringResource(R.string.settings_rule_invalid_detail),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )

                    isDuplicate -> Text(
                        text = stringResource(R.string.settings_rule_duplicate),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )

                    !UserRuleKeyword.areEquivalent(
                        preview.keyword,
                        validation.normalized,
                    ) || preview is SettingsRulePreviewState.Loading -> Text(
                        text = stringResource(R.string.settings_rule_preview_loading),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    preview is SettingsRulePreviewState.Ready -> {
                        val match = preview.preview
                        Text(
                            text = when {
                                match.isLimited -> pluralStringResource(
                                    R.plurals.settings_rule_preview_limited,
                                    match.matchingCount,
                                    match.matchingCount,
                                    match.scannedCount,
                                )
                                match.matchingCount == 0 ->
                                    stringResource(R.string.settings_rule_preview_none)
                                else -> pluralStringResource(
                                    R.plurals.settings_rule_preview,
                                    match.matchingCount,
                                    match.matchingCount,
                                )
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        if (match.isBroad) {
                            Text(
                                text = stringResource(R.string.settings_rule_broad_warning),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    preview is SettingsRulePreviewState.Unavailable -> Text(
                        text = stringResource(R.string.settings_rule_preview_unavailable),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    text = stringResource(R.string.settings_rule_category_label),
                    style = MaterialTheme.typography.labelLarge,
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .selectableGroup()
                        .verticalScroll(rememberScrollState()),
                ) {
                    ScreenshotCategory.entries.forEach { option ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = category == option,
                                    enabled = !isSaving,
                                    role = Role.RadioButton,
                                    onClick = { category = option },
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = category == option,
                                enabled = !isSaving,
                                onClick = null,
                            )
                            Text(stringResource(option.labelRes))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !isSaving && validation.isValid && !isDuplicate,
                onClick = { onSave(validation.normalized, category) },
            ) {
                Text(
                    stringResource(
                        if (isSaving) R.string.settings_rule_saving
                        else R.string.settings_rule_save,
                    ),
                )
            }
        },
        dismissButton = {
            TextButton(enabled = !isSaving, onClick = onDismiss) {
                Text(stringResource(R.string.settings_rule_cancel))
            }
        },
    )
}
