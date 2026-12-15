package dev.ujhhgtg.wekit.features.items.moments

import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.automation.AutomationCodecs
import dev.ujhhgtg.wekit.features.automation.AutomationKeywordMode
import dev.ujhhgtg.wekit.features.automation.AutomationKeywordRule
import dev.ujhhgtg.wekit.features.automation.AutomationRuleKey
import dev.ujhhgtg.wekit.features.automation.AutomationRules
import dev.ujhhgtg.wekit.features.automation.AutomationScopeType
import dev.ujhhgtg.wekit.features.automation.AutomationSection
import dev.ujhhgtg.wekit.features.automation.AutomationSpec
import dev.ujhhgtg.wekit.features.automation.AutomationToggleRule
import dev.ujhhgtg.wekit.features.automation.localizedAutomationString
import dev.ujhhgtg.wekit.ui.automation.keywordEditor
import dev.ujhhgtg.wekit.ui.automation.toggleEditor

/**
 * 朋友圈关键词屏蔽 rules: a global switch plus one keyword rule (包含/精确, 复用
 * 屏蔽消息-文本关键词 的 UI 与匹配语义). Storage rides the automation framework, so the
 * same editor screens work and per-friend (CONTACT) scopes are supported.
 */
object MomentsKeywordFilterAutomation : AutomationSpec("MOMENT_KEYWORD_FILTER") {
    val active = AutomationRuleKey("active", AutomationCodecs.toggle, AutomationToggleRule(true))
    val keyword = AutomationRuleKey("keyword", AutomationCodecs.keyword, AutomationKeywordRule(ignoreCase = true))

    override val keys = listOf(active, keyword)
    override val scopeTypes = setOf(AutomationScopeType.GLOBAL, AutomationScopeType.CONTACT)
    override val titleRes = R.string.feature_moments_keyword_filter_name
    override val globalSummaryRes = R.string.moments_keyword_filter_global_summary

    override val editors = listOf(
        toggleEditor(active, R.string.moments_keyword_filter_enabled, R.string.moments_keyword_filter_enabled_on, R.string.moments_keyword_filter_enabled_off),
        keywordEditor(
            keyword,
            R.string.moments_keyword_filter_keyword,
            R.string.moments_keyword_filter_keyword_off,
            // The feed is filtered in SQL at the SnsInfo row level; contains/exact map to SQL
            // predicates, while regex would need a host-side UDF and is not offered here.
            modes = listOf(AutomationKeywordMode.STRING_LIST, AutomationKeywordMode.EXACT),
        ),
    )

    override val sections = listOf(
        AutomationSection(R.string.moments_keyword_filter_section_block, listOf(active)),
        AutomationSection(R.string.moments_keyword_filter_section_match, listOf(keyword)),
    )

    override fun validate(rules: AutomationRules, keyIds: Set<String>?): String? {
        if (keyIds == null || keyword.id in keyIds) {
            return rules[keyword].validationError(localizedAutomationString(dev.ujhhgtg.wekit.R.string.moments_keyword_filter_keyword))
        }
        return null
    }
}
