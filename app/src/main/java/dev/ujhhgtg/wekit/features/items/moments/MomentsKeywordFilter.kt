package dev.ujhhgtg.wekit.features.items.moments

import android.os.Handler
import android.os.Looper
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
import dev.ujhhgtg.wekit.utils.TargetProcesses
import dev.ujhhgtg.wekit.utils.WeLogger
import java.io.ByteArrayOutputStream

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

    /** TimeLineObject protobuf field carrying the Moments text (SnsInfo.content blob). */
    private const val CONTENT_DESC_FIELD = 5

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

    override fun onEnable() {
        // Warm the snapshot cache so the query hook does not hit the database while WeChat runs a query.
        val snapshot = MomentsKeywordFilterAutomation.store.snapshot()
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "onEnable: process=${TargetProcesses.currentName} thread=${Thread.currentThread().name} " +
                    "scopes=${describeSnapshot(snapshot)}"
            )
        }
        WeDatabaseListenerApi.addListener(this)
        installSqlObjHook()
    }

    override fun onDisable() {
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "onDisable: process=${TargetProcesses.currentName} thread=${Thread.currentThread().name}")
        }
        WeDatabaseListenerApi.removeListener(this)
    }

    private fun describeSnapshot(snapshot: AutomationSnapshot): String =
        snapshot.scopes.values.joinToString(prefix = "[", postfix = "]") { stored ->
            "${stored.scope.type}:${stored.scope.scopeId}:presets=${stored.presets}"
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
        // SqlObj may not be loaded yet when onEnable() runs (WeChat lazy-loads the sns stack),
        // so retry asynchronously with exponential backoff instead of blocking the main thread.
        var attempt = 0
        var delayMs = 200L
        fun attemptHook() {
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "SqlObj.toSql hook attempt ${attempt + 1} (delay=$delayMs)")
            }
            val ok = runCatching {
                "com.tencent.mm.sdk.storage.sql.SqlObj".toClass()
                    .reflekt()
                    .firstMethod("toSql")
                    .hookAfter {
                        val sql = result as? String ?: return@hookAfter
                        rewriteSql(sql)?.let { result = it }
                    }
            }.onFailure {
                if (BuildConfig.DEBUG) WeLogger.w(TAG, "SqlObj.toSql hook attempt ${attempt + 1} failed", it)
            }.isSuccess
            if (ok) {
                if (BuildConfig.DEBUG) WeLogger.i(TAG, "SqlObj.toSql hook installed")
                return
            }
            attempt++
            if (attempt >= 8) {
                WeLogger.e(TAG, "failed to hook SqlObj.toSql after 8 attempts; improve timeline filter disabled")
                return
            }
            Handler(Looper.getMainLooper()).postDelayed({ attemptHook() }, delayMs)
            delayMs *= 2
        }
        attemptHook()
    }

    override fun onQuery(sql: String): String? {
        if (BuildConfig.DEBUG && sql.contains("from SnsInfo", ignoreCase = true)) {
            WeLogger.d(
                TAG,
                "onQuery SnsInfo: thread=${Thread.currentThread().name} len=${sql.length}\n${WeLogger.currentStackTrace}"
            )
        }
        return rewriteSql(sql)
    }

    /**
     * Whether [owner]'s Moments text (extracted from the SnsInfo.content protobuf blob) is hidden
     * by the keyword rules, using the same GLOBAL → CONTACT overlay and active/keyword gating as
     * the feed rewrite. Feature switch off means no filtering (reminder consumers treat this as
     * "rules only apply while the filter feature runs").
     */
    fun isContentHidden(owner: String, contentBlob: ByteArray?): Boolean {
        if (!isEnabled) return false
        if (contentBlob == null || contentBlob.isEmpty()) return false
        val text = decodeContentDesc(contentBlob) ?: return false
        val rules = MomentsKeywordFilterAutomation.store.snapshot().resolve(owner)
        if (!rules[MomentsKeywordFilterAutomation.active].enabled) return false
        val rule = rules[MomentsKeywordFilterAutomation.keyword]
        if (!rule.enabled) return false
        val keywords = rule.strings.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (keywords.isEmpty()) return false
        return when (rule.mode) {
            AutomationKeywordMode.STRING_LIST -> keywords.any { text.contains(it, rule.ignoreCase) }
            AutomationKeywordMode.EXACT -> keywords.any { text.equals(it, rule.ignoreCase) }
            // Same as the feed rewrite: regex is not offered by the moments keyword editor.
            AutomationKeywordMode.REGEX -> false
        }
    }

    /** Extracts the contentDesc string (field 5) from the SnsInfo.content protobuf blob. */
    private fun decodeContentDesc(blob: ByteArray): String? {
        var i = 0
        fun varint(): Int {
            var result = 0
            var shift = 0
            while (i < blob.size) {
                val b = blob[i++].toInt() and 0xFF
                result = result or ((b and 0x7F) shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
            throw IndexOutOfBoundsException("truncated varint at $i")
        }
        return try {
            while (i < blob.size) {
                val tag = varint()
                when (tag and 0x7) {
                    0 -> varint()
                    1 -> i += 8
                    2 -> {
                        val len = varint()
                        if (tag ushr 3 == CONTENT_DESC_FIELD && i + len <= blob.size) {
                            return String(blob, i, len, Charsets.UTF_8)
                        }
                        i += len
                    }
                    5 -> i += 4
                    else -> return null
                }
            }
            null
        } catch (e: IndexOutOfBoundsException) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "decodeContentDesc: malformed blob len=${blob.size}")
            null
        }
    }

    private fun rewriteSql(sql: String): String? {
        if (sql.contains(FILTER_MARKER)) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "rewriteSql: already marked, skip len=${sql.length}")
            return null
        }
        if (!sql.contains("from SnsInfo", ignoreCase = true)) return null

        val isProfile = profileQueryRegex.containsMatchIn(sql)
        val markerMatch = sourceTypeMarkerRegex.find(sql)
        val enhanced = sql.contains(FEED_MARKER_ENHANCED)
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "snsQuery len=${sql.length} profile=$isProfile marker=${markerMatch?.value} enhanced=$enhanced head=${sql.take(300)}")
            WeLogger.logChunkedD(TAG, "snsQuery full:\n$sql")
            WeLogger.d(TAG, "snsQuery thread=${Thread.currentThread().name}\n${WeLogger.currentStackTrace}")
        }
        if (isProfile) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "rewriteSql: profile query, skip")
            return null
        }

        val condition = conditionFor(MomentsKeywordFilterAutomation.store.snapshot())
        if (condition == null) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "rewriteSql: no active condition, skip")
            return null
        }
        val rewritten = when {
            markerMatch != null ->
                sql.replaceRange(markerMatch.range, markerMatch.value + " AND $FILTER_MARKER $condition")
            enhanced ->
                sql.replaceFirst(FEED_MARKER_ENHANCED, "$FEED_MARKER_ENHANCED AND $FILTER_MARKER $condition")
            else -> return null
        }
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "rewrote moments query marker=${markerMatch?.value ?: "enhanced"} condition=$condition")
            WeLogger.logChunkedD(TAG, "rewritten sql:\n$rewritten")
        }
        return rewritten
    }

    private fun conditionFor(snapshot: AutomationSnapshot): String? {
        if (snapshot === cachedSnapshot) {
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "conditionFor: cache hit condition=${cachedCondition?.take(600)}")
            }
            return cachedCondition
        }
        val condition = buildCondition(snapshot)
        cachedSnapshot = snapshot
        cachedCondition = condition
        if (condition != null) {
            WeLogger.i(TAG, "moments feed keyword filter active")
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "condition=${condition.take(600)}")
        } else if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "conditionFor: rebuilt with no condition (filter inactive)")
        }
        return condition
    }

    /**
     * Builds `NOT ((author not overridden AND global match) OR (author = c1 AND c1 match) ...)`,
     * mirroring `AutomationSnapshot.resolve(talker)`'s GLOBAL → CONTACT overlay semantics.
     */
    private fun buildCondition(snapshot: AutomationSnapshot): String? {
        val contactScopes = snapshot.scopes.values.filter { it.scope.type == AutomationScopeType.CONTACT }
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "buildCondition: scopes=${describeSnapshot(snapshot)} " +
                    "contactScopes=${contactScopes.joinToString { it.scope.scopeId }}"
            )
        }
        val globalHide = hideExpression(snapshot.resolve(null))
        if (BuildConfig.DEBUG) WeLogger.d(TAG, "buildCondition: globalHide=${globalHide?.take(600)}")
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
            val hide = hideExpression(snapshot.resolve(stored.scope.scopeId))
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "buildCondition: contact=${stored.scope.scopeId} hide=${hide?.take(600)}")
            }
            if (hide == null) continue
            parts += "(SnsInfo.userName = ${sqlString(stored.scope.scopeId)} AND ($hide))"
        }
        if (parts.isEmpty()) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "buildCondition: no parts, filter inactive")
            return null
        }
        val condition = "NOT (" + parts.joinToString(" OR ") + ")"
        if (BuildConfig.DEBUG) WeLogger.d(TAG, "buildCondition: parts=${parts.size} condition=${condition.take(600)}")
        return condition
    }

    /** Active scope switch plus the keyword rule, both resolved for one author (or global). */
    private fun hideExpression(rules: AutomationRules): String? {
        if (!rules[MomentsKeywordFilterAutomation.active].enabled) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "hideExpression: active switch off")
            return null
        }
        return keywordExpression(rules[MomentsKeywordFilterAutomation.keyword])
    }

    private fun keywordExpression(rule: AutomationKeywordRule): String? {
        if (!rule.enabled) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "keywordExpression: keyword rule disabled")
            return null
        }
        val keywords = rule.strings.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (keywords.isEmpty()) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "keywordExpression: no keywords configured")
            return null
        }
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "keywordExpression: mode=${rule.mode} ignoreCase=${rule.ignoreCase} keywords=$keywords")
        }
        return when (rule.mode) {
            AutomationKeywordMode.STRING_LIST ->
                keywords.joinToString(" OR ", "(", ")") { containsSql(it, rule.ignoreCase) }
            AutomationKeywordMode.EXACT ->
                keywords.joinToString(" OR ", "(", ")") { exactSql(it, rule.ignoreCase) }
            // Regex cannot be evaluated by SQLite without a host UDF; the editor does not offer it.
            AutomationKeywordMode.REGEX -> {
                if (BuildConfig.DEBUG) WeLogger.w(TAG, "keywordExpression: regex mode unsupported in SQL, ignored")
                null
            }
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
