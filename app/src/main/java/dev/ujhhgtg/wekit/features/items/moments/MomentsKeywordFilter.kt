package dev.ujhhgtg.wekit.features.items.moments

import androidx.activity.ComponentActivity
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.activity.automation.AutomationSettingsActivity
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseListenerApi
import dev.ujhhgtg.wekit.features.automation.AutomationKeywordMode
import dev.ujhhgtg.wekit.features.automation.AutomationKeywordRule
import dev.ujhhgtg.wekit.features.automation.AutomationRules
import dev.ujhhgtg.wekit.features.automation.AutomationScopeType
import dev.ujhhgtg.wekit.features.automation.AutomationSnapshot
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.utils.WeLogger
import java.io.ByteArrayOutputStream

/**
 * 朋友圈关键词屏蔽: 在主信息流 SQL 层剔除命中关键词的 SnsInfo 行.
 *
 * 复用 WeDatabaseListenerApi.IQueryListener (EnhanceQuery / HideContacts 已使用同一查询改写点),
 * 不新增微信 hook. 命中行从查询结果中消失, 列表中没有占位项, 因此不会出现 View.GONE 留下的大块
 * 空白, 也不需要滚动/定时重扫, 无额外布局或闪烁开销.
 *
 * 只改写主信息流查询 (以 `(sourceType & 2 != 0 )` 标记或 EnhanceQuery 改写后的 `(1=1)` 标记识别);
 * 个人主页查询带 `SnsInfo.userName=` 条件的会被跳过, 符合「进入单个人的朋友圈除外」.
 * 规则按作者解析: GLOBAL 规则作用于所有未单独覆盖的作者, CONTACT 规则覆盖对应作者.
 */
object MomentsKeywordFilter : ClickableFeature(), WeDatabaseListenerApi.IQueryListener {

    override val technicalId = "朋友圈关键词屏蔽"
    override val nameRes = R.string.feature_moments_keyword_filter_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_moments_keyword_filter_description

    private const val FEED_MARKER_RAW = "(sourceType & 2 != 0 )"
    private const val FEED_MARKER_ENHANCED = "(1=1)"
    private const val FILTER_MARKER = "/*wekit_moments_keyword*/"
    private const val TAG = "MomentsKeywordFilter"

    private val profileQueryRegex = Regex("""\bWHERE\s+SnsInfo\.userName\s*=""", RegexOption.IGNORE_CASE)
    private val rawMarkerRegex = Regex("""\(\s*sourceType\s*&\s*2\s*!=\s*0\s*\)""")

    @Volatile
    private var cachedSnapshot: AutomationSnapshot? = null

    @Volatile
    private var cachedCondition: String? = null

    override fun onEnable() {
        // Warm the snapshot cache so the query hook does not hit the database while WeChat runs a query.
        MomentsKeywordFilterAutomation.store.snapshot()
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun onClick(context: ComponentActivity) {
        AutomationSettingsActivity.start(context, MomentsKeywordFilterAutomation)
    }

    override fun onQuery(sql: String): String? {
        if (sql.contains(FILTER_MARKER)) return null
        if (!sql.contains("from SnsInfo", ignoreCase = true)) return null

        val isProfile = profileQueryRegex.containsMatchIn(sql)
        val rawMatch = rawMarkerRegex.find(sql)
        val enhanced = sql.contains(FEED_MARKER_ENHANCED)
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "snsQuery len=${sql.length} profile=$isProfile raw=${rawMatch != null} enhanced=$enhanced head=${sql.take(300)}")
        }
        if (isProfile) return null

        val condition = conditionFor(MomentsKeywordFilterAutomation.store.snapshot()) ?: return null
        val rewritten = when {
            rawMatch != null ->
                sql.replaceRange(rawMatch.range, rawMatch.value + " AND $FILTER_MARKER $condition")
            enhanced ->
                sql.replaceFirst(FEED_MARKER_ENHANCED, "$FEED_MARKER_ENHANCED AND $FILTER_MARKER $condition")
            else -> return null
        }
        if (BuildConfig.DEBUG) WeLogger.i(TAG, "rewrote moments query marker=${if (rawMatch != null) "raw" else "enhanced"}")
        return rewritten
    }

    private fun conditionFor(snapshot: AutomationSnapshot): String? {
        if (snapshot === cachedSnapshot) return cachedCondition
        val condition = buildCondition(snapshot)
        cachedSnapshot = snapshot
        cachedCondition = condition
        if (condition != null) {
            WeLogger.i(TAG, "moments feed keyword filter active")
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "condition=${condition.take(600)}")
        }
        return condition
    }

    /**
     * Builds `NOT ((author not overridden AND global match) OR (author = c1 AND c1 match) ...)`,
     * mirroring `AutomationSnapshot.resolve(talker)`'s GLOBAL → CONTACT overlay semantics.
     */
    private fun buildCondition(snapshot: AutomationSnapshot): String? {
        val contactScopes = snapshot.scopes.values.filter { it.scope.type == AutomationScopeType.CONTACT }
        val globalHide = hideExpression(snapshot.resolve(null))
        val parts = ArrayList<String>()
        if (globalHide != null) {
            if (contactScopes.isEmpty()) {
                parts += "($globalHide)"
            } else {
                val overridden = contactScopes.joinToString(",") { sqlString(it.scope.scopeId) }
                // Deliberately `NOT (userName IN (...))` rather than `userName NOT IN (...)`:
                // HideContacts' feed rewrite bails out when it sees `SnsInfo.userName not in` in
                // the query, and must still get its own chance to append its hidden-contact filter.
                parts += "(NOT (SnsInfo.userName IN ($overridden)) AND ($globalHide))"
            }
        }
        for (stored in contactScopes) {
            val hide = hideExpression(snapshot.resolve(stored.scope.scopeId)) ?: continue
            parts += "(SnsInfo.userName = ${sqlString(stored.scope.scopeId)} AND ($hide))"
        }
        if (parts.isEmpty()) return null
        return "NOT (" + parts.joinToString(" OR ") + ")"
    }

    /** Active scope switch plus the keyword rule, both resolved for one author (or global). */
    private fun hideExpression(rules: AutomationRules): String? {
        if (!rules[MomentsKeywordFilterAutomation.active].enabled) return null
        return keywordExpression(rules[MomentsKeywordFilterAutomation.keyword])
    }

    private fun keywordExpression(rule: AutomationKeywordRule): String? {
        if (!rule.enabled) return null
        val keywords = rule.strings.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (keywords.isEmpty()) return null
        return when (rule.mode) {
            AutomationKeywordMode.STRING_LIST ->
                keywords.joinToString(" OR ", "(", ")") { containsSql(it, rule.ignoreCase) }
            AutomationKeywordMode.EXACT ->
                keywords.joinToString(" OR ", "(", ")") { exactSql(it, rule.ignoreCase) }
            // Regex cannot be evaluated by SQLite without a host UDF; the editor does not offer it.
            AutomationKeywordMode.REGEX -> null
        }
    }

    private fun containsSql(keyword: String, ignoreCase: Boolean): String {
        val bytes = keyword.toByteArray(Charsets.UTF_8)
        return if (ignoreCase) {
            "instr(lower(content), X'${hex(lowerAscii(bytes))}') > 0"
        } else {
            "instr(content, X'${hex(bytes)}') > 0"
        }
    }

    /**
     * Exact match on `TimeLineObject.contentDesc` (protobuf field 5, string). The blob always
     * contains tag 0x2A + varint length + UTF-8 text for that field, which identifies an exact value
     * without decoding the protobuf in SQLite.
     */
    private fun exactSql(keyword: String, ignoreCase: Boolean): String {
        val encoded = encodeProtoStringField(5, keyword.toByteArray(Charsets.UTF_8))
        return if (ignoreCase) {
            "instr(lower(content), X'${hex(lowerAscii(encoded))}') > 0"
        } else {
            "instr(content, X'${hex(encoded)}') > 0"
        }
    }

    private fun encodeProtoStringField(fieldNumber: Int, value: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((fieldNumber shl 3) or 2)
        var n = value.size
        while (true) {
            val b = n and 0x7F
            n = n ushr 7
            if (n != 0) out.write(b or 0x80) else { out.write(b); break }
        }
        out.write(value)
        return out.toByteArray()
    }

    private fun lowerAscii(bytes: ByteArray): ByteArray = ByteArray(bytes.size) { i ->
        val b = bytes[i].toInt() and 0xFF
        if (b in 0x41..0x5A) (b + 0x20).toByte() else b.toByte()
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun sqlString(value: String): String = "'" + value.replace("'", "''") + "'"
}
