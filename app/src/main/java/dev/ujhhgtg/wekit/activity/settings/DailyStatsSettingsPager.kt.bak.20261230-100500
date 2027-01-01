package dev.ujhhgtg.wekit.activity.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import com.composables.icons.materialsymbols.outlined.Check_circle
import com.composables.icons.materialsymbols.outlined.Rule_settings
import com.composables.icons.materialsymbols.outlined.Send
import com.composables.icons.materialsymbols.outlined.Shield
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.items.system.DailyStatsReport
import dev.ujhhgtg.wekit.ui.content.m3.BaseWidget
import dev.ujhhgtg.wekit.ui.content.m3.ExpressiveBackButton
import dev.ujhhgtg.wekit.ui.content.m3.SegmentedColumn
import dev.ujhhgtg.wekit.ui.content.m3.SwitchWidget
import dev.ujhhgtg.wekit.utils.android.showToast

/**
 * Full-page settings for the daily WeChat stats report. Uses the same M3 Expressive
 * scaffold, segmented cards, switches and preference widgets as SettingsPager.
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
    var excludeFolded by remember { mutableStateOf(DailyStatsReport.excludeFolded) }
    var blacklistInput by remember { mutableStateOf(DailyStatsReport.blacklist) }

    val hintInvalidUrl = stringResource(R.string.daily_stats_webhook_hint)
    val msgSaved = stringResource(R.string.action_save)
    val msgBlacklistSaved = stringResource(R.string.daily_stats_toast_blacklist_saved)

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
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxWidth(),
                        label = { Text(stringResource(R.string.daily_stats_webhook_label)) },
                        placeholder = { Text(hintInvalidUrl) },
                        singleLine = true,
                        isError = urlInput.isNotBlank() &&
                            !DailyStatsReport.isValidWebhookUrl(urlInput.trim()),
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_save_webhook),
                        description = stringResource(R.string.daily_stats_save_webhook_summary),
                        icon = MaterialSymbols.Outlined.Check_circle,
                        onClick = {
                            val trimmed = urlInput.trim()
                            if (trimmed.isNotEmpty() && !DailyStatsReport.isValidWebhookUrl(trimmed)) {
                                showToast(context, hintInvalidUrl)
                            } else {
                                DailyStatsReport.webhookUrl = trimmed
                                urlInput = trimmed
                                showToast(context, msgSaved)
                            }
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
                        checked = excludeFolded,
                        onCheckedChange = {
                            excludeFolded = it
                            DailyStatsReport.excludeFolded = it
                        },
                    )
                }
                item {
                    OutlinedTextField(
                        value = blacklistInput,
                        onValueChange = { blacklistInput = it },
                        modifier = Modifier
                            .padding(horizontal = 16.dp)
                            .fillMaxWidth(),
                        label = { Text(stringResource(R.string.daily_stats_blacklist_label)) },
                        placeholder = { Text(stringResource(R.string.daily_stats_blacklist_hint)) },
                        minLines = 3,
                    )
                }
                item {
                    BaseWidget(
                        title = stringResource(R.string.daily_stats_save_blacklist),
                        description = stringResource(R.string.daily_stats_save_blacklist_summary),
                        icon = MaterialSymbols.Outlined.Check_circle,
                        onClick = {
                            val normalized = DailyStatsReport.parseBlacklist(blacklistInput)
                                .sorted()
                                .joinToString("\n")
                            DailyStatsReport.blacklist = normalized
                            blacklistInput = normalized
                            showToast(
                                context,
                                msgBlacklistSaved.format(normalized.lineSequence().count { it.isNotBlank() }),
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
            }
        }

        item { Spacer(Modifier.height(CONTENT_BOTTOM_INSET)) }
    }
}
