package dev.ujhhgtg.wekit.activity.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Article
import com.composables.icons.materialsymbols.outlined.Check_circle
import com.composables.icons.materialsymbols.outlined.Chevron_right
import com.composables.icons.materialsymbols.outlined.Person
import com.composables.icons.materialsymbols.outlined.Person_search
import com.composables.icons.materialsymbols.outlined.Send
import com.composables.icons.materialsymbols.outlined.Shield
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseApi
import dev.ujhhgtg.wekit.features.api.core.models.IWeContact
import dev.ujhhgtg.wekit.features.items.system.DailyStatsReport
import dev.ujhhgtg.wekit.ui.content.contacts.ContactsSelector
import dev.ujhhgtg.wekit.ui.content.m3.BaseWidget
import dev.ujhhgtg.wekit.ui.content.m3.ExpressiveBackButton
import dev.ujhhgtg.wekit.ui.content.m3.SegmentedColumn
import dev.ujhhgtg.wekit.ui.content.m3.SwitchWidget
import dev.ujhhgtg.wekit.ui.content.m3.TextFieldDialogWidget
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.android.showToast

/**
 * Full-page settings for the daily WeChat stats report.
 * Exports raw unfiltered data by default; persistent filtering is configured in WPS.
 */
@Composable
fun DailyStatsSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    var reportOn by remember { mutableStateOf(DailyStatsReport.reportEnabled) }
    var webhookOn by remember { mutableStateOf(DailyStatsReport.webhookEnabled) }
    var urlInput by remember { mutableStateOf(DailyStatsReport.webhookUrl) }
    var nicknameInput by remember { mutableStateOf(DailyStatsReport.reportNickname) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var draftHistoryStart by remember { mutableStateOf("") }
    var draftHistoryEnd by remember {
        mutableStateOf(java.time.LocalDate.now().minusDays(1).toString())
    }
    var draftHistoryInterval by remember {
        mutableStateOf(DailyStatsReport.historyIntervalSeconds.toString())
    }
    var useWhitelist by remember {
        mutableStateOf(DailyStatsReport.ensureLegacyMigration().let { DailyStatsReport.useWhitelist })
    }
    var filterCount by remember { mutableStateOf(DailyStatsReport.filterList.size) }

    val hintInvalidUrl = stringResource(R.string.daily_stats_webhook_hint)
    val msgSaved = stringResource(R.string.action_save)
    val msgCancel = stringResource(R.string.dialog_cancel)
    val msgSavedCount = stringResource(R.string.daily_stats_filter_saved, filterCount)

    M3ListScaffold(
        title = stringResource(R.string.daily_stats_dialog_title),
        navigationIcon = { ExpressiveBackButton(onClick = onBack) },
    ) {
        item { Spacer(Modifier.height(12.dp)) }

        item {
            SegmentedColumn(title = stringResource(R.string.daily_stats_section_report)) {
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_enable_report),
                        description = stringResource(R.string.daily_stats_enable_report_summary),
                        icon = MaterialSymbols.Outlined.Article,
                        checked = reportOn,
                        onCheckedChange = {
                            reportOn = it
                            DailyStatsReport.reportEnabled = it
                            if (it) DailyStatsReport.maybeGenerate()
                        },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_enable_webhook),
                        description = stringResource(R.string.daily_stats_enable_webhook_summary),
                        icon = MaterialSymbols.Outlined.Send,
                        checked = webhookOn,
                        onCheckedChange = {
                            webhookOn = it
                            DailyStatsReport.webhookEnabled = it
                        },
                    )
                }
                item {
                    TextFieldDialogWidget(
                        title = stringResource(R.string.daily_stats_webhook_label),
                        value = urlInput,
                        onValueChange = { draft ->
                            val trimmed = draft.trim()
                            if (trimmed.isNotEmpty() && !DailyStatsReport.isValidWebhookUrl(trimmed)) {
                                showToast(context, hintInvalidUrl)
                            } else {
                                DailyStatsReport.webhookUrl = trimmed
                                urlInput = trimmed
                                showToast(context, msgSaved)
                            }
                        },
                        dialogTitle = stringResource(R.string.daily_stats_webhook_label),
                        confirmLabel = msgSaved,
                        dismissLabel = msgCancel,
                        icon = MaterialSymbols.Outlined.Check_circle,
                        iconPlaceholder = true,
                        valueHint = stringResource(R.string.daily_stats_webhook_none),
                        singleLine = true,
                    )
                }
                item {
                    TextFieldDialogWidget(
                        title = stringResource(R.string.daily_stats_report_nickname),
                        value = nicknameInput,
                        onValueChange = { draft ->
                            val normalized = DailyStatsReport.normalizeNickname(draft)
                            DailyStatsReport.reportNickname = normalized
                            nicknameInput = normalized
                            showToast(context, msgSaved)
                        },
                        dialogTitle = stringResource(R.string.daily_stats_report_nickname),
                        confirmLabel = msgSaved,
                        dismissLabel = msgCancel,
                        icon = MaterialSymbols.Outlined.Person,
                        iconPlaceholder = true,
                        valueHint = stringResource(R.string.daily_stats_report_nickname_hint),
                        singleLine = true,
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_generate_history),
                        description = stringResource(R.string.daily_stats_generate_history_summary),
                        icon = MaterialSymbols.Outlined.Article,
                        onClick = {
                            draftHistoryStart = ""
                            draftHistoryEnd = java.time.LocalDate.now().minusDays(1).toString()
                            draftHistoryInterval = DailyStatsReport.historyIntervalSeconds.toString()
                            showHistoryDialog = true
                        },
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_generate_now),
                        description = stringResource(R.string.daily_stats_generate_now_summary),
                        icon = MaterialSymbols.Outlined.Article,
                        onClick = { DailyStatsReport.generateNow(context) },
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_share_report),
                        icon = MaterialSymbols.Outlined.Send,
                        onClick = { DailyStatsReport.shareLocalReports(context) },
                    )
                }
            }
        }

        item {
            SegmentedColumn(title = stringResource(R.string.daily_stats_section_filter)) {
                item {
                    SwitchWidget(
                        iconPlaceholder = false,
                        title = stringResource(
                            if (useWhitelist) R.string.filter_list_whitelist_selected
                            else R.string.filter_list_blacklist_selected
                        ),
                        description = stringResource(
                            if (useWhitelist) R.string.daily_stats_whitelist_description
                            else R.string.daily_stats_blacklist_description
                        ),
                        checked = useWhitelist,
                        onCheckedChange = {
                            useWhitelist = it
                            DailyStatsReport.useWhitelist = it
                        },
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(
                            if (useWhitelist) R.string.filter_list_configure_whitelist
                            else R.string.filter_list_configure_blacklist
                        ),
                        description = stringResource(R.string.filter_list_select_contacts_hint),
                        icon = MaterialSymbols.Outlined.Person_search,
                        onClick = {
                            DailyStatsReport.ensureLegacyMigration()
                            val known: List<IWeContact> =
                                listOf<IWeContact>() +
                                    WeDatabaseApi.getFriends() +
                                    WeDatabaseApi.getGroups() +
                                    WeDatabaseApi.getOfficialAccounts()
                            val selectedIds = DailyStatsReport.filterList
                            val knownIds = known.map { it.wxId }.toSet()
                            val extras = (selectedIds - knownIds).sorted().map { id ->
                                object : IWeContact {
                                    override val wxId: String = id
                                    override val nickname: String = id
                                    override val displayName: String = id
                                    override val avatarUrl: String = ""
                                }
                            }
                            val contacts = known + extras
                            showComposeDialog(context) {
                                ContactsSelector(
                                    title = stringResource(
                                        if (useWhitelist) R.string.filter_list_select_whitelist
                                        else R.string.filter_list_select_blacklist
                                    ),
                                    contacts = contacts,
                                    initialSelectedWxIds = selectedIds,
                                    onDismiss = onDismiss,
                                ) { selected ->
                                    val normalized = selected.toSet()
                                    DailyStatsReport.filterList = normalized
                                    filterCount = normalized.size
                                    showToast(context, msgSavedCount.format(normalized.size))
                                    onDismiss()
                                }
                            }
                        },
                        trailingContent = {
                            Icon(
                                MaterialSymbols.Outlined.Chevron_right,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )
                }
            }
        }

        item {
            SegmentedColumn(title = stringResource(R.string.daily_stats_section_status)) {
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_last_status),
                        description = DailyStatsReport.lastStatus
                            .ifEmpty { stringResource(R.string.daily_stats_none) },
                        descriptionStyle = MaterialTheme.typography.bodySmall,
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_filter_hint_title),
                        description = stringResource(R.string.daily_stats_filter_hint),
                        icon = MaterialSymbols.Outlined.Shield,
                        descriptionStyle = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }

        item { Spacer(Modifier.height(CONTENT_BOTTOM_INSET)) }
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text(stringResource(R.string.daily_stats_generate_history)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draftHistoryStart,
                        onValueChange = { draftHistoryStart = it.trim() },
                        singleLine = true,
                        label = { Text(stringResource(R.string.daily_stats_generate_history_start)) },
                        placeholder = { Text(stringResource(R.string.daily_stats_generate_history_start_hint)) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = KeyboardType.Date,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draftHistoryEnd,
                        onValueChange = { draftHistoryEnd = it.trim() },
                        singleLine = true,
                        label = { Text(stringResource(R.string.daily_stats_generate_history_end)) },
                        placeholder = { Text(stringResource(R.string.daily_stats_generate_history_end_hint)) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = KeyboardType.Date,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = draftHistoryInterval,
                        onValueChange = { draft -> draftHistoryInterval = draft.filter { it.isDigit() }.take(4) },
                        singleLine = true,
                        label = { Text(stringResource(R.string.daily_stats_generate_history_interval)) },
                        placeholder = { Text(stringResource(R.string.daily_stats_generate_history_interval_hint)) },
                        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                            keyboardType = KeyboardType.Number,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showHistoryDialog = false
                    draftHistoryInterval.toIntOrNull()?.let {
                        DailyStatsReport.historyIntervalSeconds = it.coerceIn(1, 600)
                    }
                    if (DailyStatsReport.startHistoryBackfill(draftHistoryStart, draftHistoryEnd)) {
                        showToast(context, context.getString(R.string.daily_stats_history_queued))
                    }
                }) { Text(stringResource(R.string.daily_stats_generate_history_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showHistoryDialog = false }) { Text(msgCancel) }
            },
        )
    }
}
