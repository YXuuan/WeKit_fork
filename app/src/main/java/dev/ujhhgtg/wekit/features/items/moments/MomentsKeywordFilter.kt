package dev.ujhhgtg.wekit.features.items.moments

import androidx.activity.ComponentActivity
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.toClass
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
import java.nio.charset.Charsets
import java.util.concurrent.ConcurrentHashMap

/**
 * 朋友圈关键词屏蔽: 在主信息流 SQL 层剔除命中关键词的 SnsInfo 行.
 *
 * 经典时间线的查询经 WeDatabaseListenerApi.IQueryListener 改写; 新 Improve 时间线
 * (ImproveSnsTimelineUI) 通过 SQL builder `SelectSql` 读取自己的 SnsInfo 表, 所以在
 * `SqlObj.toSql()` 返回值上改写 (类名直钩, 不新增 DexKit resolver). 命中行从查询结果中消失,
 * 列表中没有占位项, 因此没有空白, 也不需要滚动/定时重扫或视图隐藏.
 *
 * 只改写主信息流查询 (以 `(sourceType & 2 != 0 )` / `(SnsInfo.sourceType & 2) <> 0` 或
 * EnhanceQuery 改写后的 `(1=1)` 标记识别); 个人主页查询带 `SnsInfo.userName=` 条件的会被跳过,
 * 符合「进入单个人的朋友圈除外」. 规则按作者解析: GLOBAL 规则作用于所有未单独覆盖的作者,
 * CONTACT 规则覆盖对应作者.
 */
object MomentsKeywordFilter : ClickableFeature(), WeDatabaseListenerApi.IQueryListener {

    override val technicalId = "朋友圈关键词屏蔽"
    override val nameRes = R.string.feature_moments_keyword_filter_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_moments_keyword_filter_description

    private const val FEED_MARKER_ENHANCED = "(1=1)"
    private const val FILTER_MARKER = "/*wekit_moments_keyword*/"
    private const val TAG = "MomentsKeywordFilter"

    /** Classic SnsInfo query and the SQL-builder (Improve timeline) form. */
    private val sourceTypeMarkerRegex = Regex(
        """\(\s*(?:\w+\.)?sourceType\s*&\s*2\s*\)\s*(?:!=|<>)\s*0|\(\s*(?:\w+\.)?sourceType\s*&\s*2\s*(?:!=|<>)\s*0\s*\)""",
        RegexOption.IGNORE_CASE,
    )
    private val profileQueryRegex = Regex("""SnsInfo\.userName\s*=""", RegexOption.IGNORE_CASE)

    @Volatile
    private var sqlObjHookInstalled = false

    @Volatile
    private var cachedSnapshot: AutomationSnapshot? = null

    @Volatile
    private var cachedCondition: String? = null

    /** Cache for pre-built keyword expressions to avoid repeated string building. */
    private val keywordExprCache = ConcurrentHashMap<String, String>()

    /** Pre-compiled regex for sourceType markers (both classic and Improve timeline). */
    private val sourceTypeMarkerRegex = Regex(
        """\(\s*(?:\w+\.)?sourceType\s*&\s*2\s*\)\s*(?:!=|<>)\s*0|\(\s*(?:\w+\.)?sourceType\s*&\s*2\s*(?:!=|<>)\s*0\s*\)""",
        RegexOption.IGNORE_CASE,
    )
    private val profileQueryRegex = Regex("""SnsInfo\.userName\s*=""", RegexOption.IGNORE_CASE)

    override fun onEnable() {
        // Warm the snapshot cache so the query hook does not hit the database while WeChat runs a query.
        MomentsKeywordFilterAutomation.store.snapshot()
        WeDatabaseListenerApi.addListener(this)
        installSqlObjHook()
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun onClick(context: ComponentActivity) {
        AutomationSettingsActivity.start(context, MomentsKeywordFilterAutomation)
    }

    /**
     * The Improve timeline (ImproveSnsTimelineUI) reads its own SnsInfo table via WeChat's SQL
     * builder (`com.tencent.mm.sdk.storage.sql.SelectSql`) instead of the classic compat rawQuery,
     * so the IQueryListener above never sees it. `SelectSql` inherits `toSql()` from `SqlObj` and
     * `executeRawQuery` calls `toSql()` right before `rawQuery`, so rewriting its return value is
     * the data-level chokepoint for that list (same effect as RemoveMomentsAds removing ad items
     * before rendering, without any view hiding or re-scan).
     */
    private fun installSqlObjHook() {
        if (sqlObjHookInstalled) return
        sqlObjHookInstalled = true
        
        // Retry hook installation with exponential backoff - class may not be loaded yet
        val maxRetries = 8
        var delayMs = 200L
        var attempt = 0
        while (attempt <= maxRetries) {
            val success = runCatching {
                "com.tencent.mm.sdk.storage.sql.SqlObj".toClass()
                    .reflekt()
                    .firstMethod("toSql")
                    .hookAfter {
                        val sql = result as? String ?: return@hookAfter
                        rewriteSql(sql)?.let { result = it }
                    }
            }.isSuccess
            if (success) {
                WeLogger.i(TAG, "SqlObj.toSql hook installed successfully")
                return
            }
            attempt++
            if (attempt <= maxRetries) {
                WeLogger.w(TAG, "SqlObj hook attempt $attempt failed, retrying in ${delayMs}ms...")
                Thread.sleep(delayMs)
                delayMs *= 2
            }
        }
        WeLogger.e(TAG, "Failed to hook SqlObj.toSql after $maxRetries retries - improve timeline filtering disabled")
    }

    override fun onEnable() {
        // Warm the snapshot cache so the query hook does not hit the database while WeChat runs a query.
        MomentsKeywordFilterAutomation.store.snapshot()
        WeDatabaseListenerApi.addListener(this)
        installSqlObjHook()
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun onClick(context: ComponentActivity) {
        AutomationSettingsActivity.start(context, MomentsKeywordFilterAutomation)
    }

    override fun onQuery(sql: String): String? = rewriteSql(sql)

    private fun rewriteSql(sql: String): String? {
        if (sql.contains(FILTER_MARKER)) return null
        if (!sql.contains("from SnsInfo", ignoreCase = true)) return null

        val isProfile = profileQueryRegex.containsMatchIn(sql)
        if (isProfile) return null

        val markerMatch = sourceTypeMarkerRegex.find(sql)
        val enhanced = sql.contains(FEED_MARKER_ENHANCED)
        
        // Only log in DEBUG mode - avoid string concatenation in release
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "snsQuery len=${sql.length} profile=$isProfile marker=${markerMatch?.value} enhanced=$enhanced head=${sql.take(300)}")
        }
        if (isProfile) return null

        val condition = conditionFor(MomentsKeywordFilterAutomation.store.snapshot()) ?: return null
        val rewritten = when {
            markerMatch != null ->
                sql.replaceRange(markerMatch.range, markerMatch.value + " AND $FILTER_MARKER $condition")
            enhanced ->
                sql.replaceFirst(FEED_MARKER_ENHANCED, "$FEED_MARKER_ENHANCED AND $FILTER_MARKER $condition")
            else -> return null
        }
        if (BuildConfig.DEBUG) WeLogger.i(TAG, "rewrote moments query marker=${markerMatch?.value ?: "enhanced"}")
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
                keywords.joinToString(" OR ", "(", ")") { getCachedKeywordExpr(it, rule.ignoreCase, rule.mode) }
            AutomationKeywordMode.EXACT ->
                keywords.joinToString(" OR ", "(", ")") { getCachedKeywordExpr(it, rule.ignoreCase, rule.mode) }
            // Regex cannot be evaluated by SQLite without a host UDF; the editor does not offer it.
            AutomationKeywordMode.REGEX -> null
        }
    }

    private fun getCachedKeywordExpr(keyword: String, ignoreCase: Boolean, mode: AutomationKeywordMode): String {
        val cacheKey = "$keyword:$ignoreCase:$mode"
        return keywordExprCache.getOrPut(cacheKey) {
            // Pre-compute the byte array and hex representation for this keyword
            val bytes = keyword.toByteArray(Charsets.UTF_8)
            val encoded = encodeProtoStringField(5, keyword.toByteArray(Charsets.UTF_8))
            val lowerBytes = lowerAscii(bytes)
            
            val containsExpr = "instr(lower(content), X'${hex(lowerBytes)}') > 0"
            val exactExpr = "instr(lower(content), X'${hex(lowerAscii(encoded))}') > 0"
            val rawContainsExpr = "instr(content, X'${hex(bytes)}') > 0"
            val rawExactExpr = "instr(content, X'${hex(encoded)}') > 0"
            
            // Store all variants separated by |
            "$containsExpr|$exactExpr|$rawContainsExpr|$rawExactExpr"
        }
    }

    private fun getKeywordExpr(cached: String, mode: AutomationKeywordMode, ignoreCase: Boolean): String {
        val parts = cached.split("|")
        return when (mode) {
            AutomationKeywordMode.STRING_LIST -> if (ignoreCase) parts[0] else parts[2]
            AutomationKeywordMode.EXACT -> if (ignoreCase) parts[1] else parts[3]
            else -> ""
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