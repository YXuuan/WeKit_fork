package dev.ujhhgtg.wekit.activity.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Article
import com.composables.icons.materialsymbols.outlined.Block
import com.composables.icons.materialsymbols.outlined.Call
import com.composables.icons.materialsymbols.outlined.Check_circle
import com.composables.icons.materialsymbols.outlined.Chevron_right
import com.composables.icons.materialsymbols.outlined.Edit
import com.composables.icons.materialsymbols.outlined.Group
import com.composables.icons.materialsymbols.outlined.Mail
import com.composables.icons.materialsymbols.outlined.Newspaper
import com.composables.icons.materialsymbols.outlined.Notifications
import com.composables.icons.materialsymbols.outlined.Payments
import com.composables.icons.materialsymbols.outlined.Person
import com.composables.icons.materialsymbols.outlined.Person_search
import com.composables.icons.materialsymbols.outlined.Rule_settings
import com.composables.icons.materialsymbols.outlined.Send
import com.composables.icons.materialsymbols.outlined.Share
import com.composables.icons.materialsymbols.outlined.Shield
import com.composables.icons.materialsymbols.outlined.Smartphone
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
 * Full-page settings for the daily WeChat stats report. Uses the same M3 Expressive
 * scaffold, segmented cards, switches and row-driven input widgets as SettingsPager.
 */
@Composable
fun DailyStatsSettingsScreen(
    onBack: () -> Unit,
    onOpenLogs: () -> Unit,
) {
    val context = LocalContext.current
    var reportOn by remember { mutableStateOf(DailyStatsReport.reportEnabled) }
    var webhookOn by remember { mutableStateOf(DailyStatsReport.webhookEnabled) }
    var urlInput by remember { mutableStateOf(DailyStatsReport.webhookUrl) }
    var categories by remember {
        mutableStateOf(DailyStatsReport.ensureLegacyMigration().let { DailyStatsReport.activeCategories() })
    }
    var messageGroups by remember { mutableStateOf(DailyStatsReport.activeMessageGroups()) }
    var onlySent by remember { mutableStateOf(DailyStatsReport.onlySent) }
    var onlyReceived by remember { mutableStateOf(DailyStatsReport.onlyReceived) }
    var blacklistInput by remember { mutableStateOf(DailyStatsReport.blacklist) }

    val hintInvalidUrl = stringResource(R.string.daily_stats_webhook_hint)
    val msgSaved = stringResource(R.string.action_save)
    val msgCancel = stringResource(R.string.dialog_cancel)
    val msgBlacklistSaved = stringResource(R.string.daily_stats_toast_blacklist_saved)
    val blacklistCount = stringResource(R.string.daily_stats_blacklist_count, DailyStatsReport.parseBlacklist().size)

    fun toggleCategory(category: String, enabled: Boolean) {
        val updated = if (enabled) categories + category else categories - category
        categories = updated
        DailyStatsReport.excludeCategories = updated
    }

    fun toggleMessageGroup(group: String, enabled: Boolean) {
        val updated = if (enabled) messageGroups + group else messageGroups - group
        messageGroups = updated
        DailyStatsReport.excludeMessageGroups = updated
    }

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
                        onClick = { DailyStatsReport.shareLatestReport(context) },
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_view_log),
                        icon = MaterialSymbols.Outlined.Rule_settings,
                        onClick = onOpenLogs,
                    )
                }
            }
        }

        item {
            SegmentedColumn(title = stringResource(R.string.daily_stats_section_filter)) {
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_folded),
                        description = stringResource(R.string.daily_stats_exclude_folded_summary),
                        icon = MaterialSymbols.Outlined.Shield,
                        checked = DailyStatsReport.CATEGORY_FOLDED in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_FOLDED, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_group),
                        description = stringResource(R.string.daily_stats_exclude_group_summary),
                        icon = MaterialSymbols.Outlined.Group,
                        checked = DailyStatsReport.CATEGORY_GROUP in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_GROUP, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_official),
                        description = stringResource(R.string.daily_stats_exclude_official_summary),
                        icon = MaterialSymbols.Outlined.Newspaper,
                        checked = DailyStatsReport.CATEGORY_OFFICIAL in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_OFFICIAL, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_service),
                        description = stringResource(R.string.daily_stats_exclude_service_summary),
                        icon = MaterialSymbols.Outlined.Smartphone,
                        checked = DailyStatsReport.CATEGORY_SERVICE in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_SERVICE, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_single),
                        description = stringResource(R.string.daily_stats_exclude_single_summary),
                        icon = MaterialSymbols.Outlined.Person,
                        checked = DailyStatsReport.CATEGORY_SINGLE in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_SINGLE, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_exclude_non_friend),
                        description = stringResource(R.string.daily_stats_exclude_non_friend_summary),
                        icon = MaterialSymbols.Outlined.Block,
                        checked = DailyStatsReport.CATEGORY_NON_FRIEND in categories,
                        onCheckedChange = { toggleCategory(DailyStatsReport.CATEGORY_NON_FRIEND, it) },
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_blacklist_pick),
                        description = blacklistCount,
                        icon = MaterialSymbols.Outlined.Person_search,
                        onClick = {
                            DailyStatsReport.ensureLegacyMigration()
                            val known: List<IWeContact> =
                                listOf<IWeContact>() +
                                    WeDatabaseApi.getFriends() +
                                    WeDatabaseApi.getGroups() +
                                    WeDatabaseApi.getOfficialAccounts()
                            val selectedIds = DailyStatsReport.parseBlacklist()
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
                                    title = stringResource(R.string.daily_stats_blacklist_pick_title),
                                    contacts = contacts,
                                    initialSelectedWxIds = selectedIds,
                                    onDismiss = onDismiss,
                                ) { selected ->
                                    val normalized = selected.sorted().joinToString("\n")
                                    DailyStatsReport.blacklist = normalized
                                    blacklistInput = normalized
                                    showToast(context, msgBlacklistSaved.format(selected.size))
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
                item {
                    TextFieldDialogWidget(
                        title = stringResource(R.string.daily_stats_blacklist_manual),
                        value = blacklistInput,
                        onValueChange = { draft ->
                            val normalized = DailyStatsReport.parseBlacklist(draft)
                                .sorted()
                                .joinToString("\n")
                            DailyStatsReport.blacklist = normalized
                            blacklistInput = normalized
                            showToast(
                                context,
                                msgBlacklistSaved.format(normalized.lineSequence().count { it.isNotBlank() }),
                            )
                        },
                        dialogTitle = stringResource(R.string.daily_stats_blacklist_manual_title),
                        confirmLabel = msgSaved,
                        dismissLabel = msgCancel,
                        icon = MaterialSymbols.Outlined.Edit,
                        iconPlaceholder = true,
                        valueHint = stringResource(R.string.daily_stats_blacklist_hint),
                        singleLine = false,
                    )
                }
            }
        }

        item {
            SegmentedColumn(title = stringResource(R.string.daily_stats_section_message_filter)) {
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_filter_voip),
                        description = stringResource(R.string.daily_stats_filter_voip_summary),
                        icon = MaterialSymbols.Outlined.Call,
                        checked = DailyStatsReport.MSG_FILTER_VOIP in messageGroups,
                        onCheckedChange = { toggleMessageGroup(DailyStatsReport.MSG_FILTER_VOIP, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_filter_system),
                        description = stringResource(R.string.daily_stats_filter_system_summary),
                        icon = MaterialSymbols.Outlined.Notifications,
                        checked = DailyStatsReport.MSG_FILTER_SYSTEM in messageGroups,
                        onCheckedChange = { toggleMessageGroup(DailyStatsReport.MSG_FILTER_SYSTEM, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_filter_cards),
                        description = stringResource(R.string.daily_stats_filter_cards_summary),
                        icon = MaterialSymbols.Outlined.Share,
                        checked = DailyStatsReport.MSG_FILTER_CARDS in messageGroups,
                        onCheckedChange = { toggleMessageGroup(DailyStatsReport.MSG_FILTER_CARDS, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_filter_payments),
                        description = stringResource(R.string.daily_stats_filter_payments_summary),
                        icon = MaterialSymbols.Outlined.Payments,
                        checked = DailyStatsReport.MSG_FILTER_PAYMENTS in messageGroups,
                        onCheckedChange = { toggleMessageGroup(DailyStatsReport.MSG_FILTER_PAYMENTS, it) },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_only_sent),
                        description = stringResource(R.string.daily_stats_only_sent_summary),
                        icon = MaterialSymbols.Outlined.Send,
                        checked = onlySent,
                        onCheckedChange = {
                            onlySent = it
                            DailyStatsReport.onlySent = it
                            if (it) {
                                onlyReceived = false
                                DailyStatsReport.onlyReceived = false
                            }
                        },
                    )
                }
                item {
                    SwitchWidget(
                        title = stringResource(R.string.daily_stats_only_received),
                        description = stringResource(R.string.daily_stats_only_received_summary),
                        icon = MaterialSymbols.Outlined.Mail,
                        checked = onlyReceived,
                        onCheckedChange = {
                            onlyReceived = it
                            DailyStatsReport.onlyReceived = it
                            if (it) {
                                onlySent = false
                                DailyStatsReport.onlySent = false
                            }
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
            }
        }

        item { Spacer(Modifier.height(CONTENT_BOTTOM_INSET)) }
    }
}
