# WeKit Fork — 个人分支

本仓库 fork 自 [Ujhhgtg/WeKit](https://github.com/Ujhhgtg/WeKit)，基线为 **commit `e09e52aa`**（dev 分支，即官方 release `WeKit-1970-git+e09e52aa` 对应的源码）。官方 git 历史完整保留。

> 本 fork 版本号：**1970.2**（versionCode 19702），versionName 格式 `git+xxxx`（参照原版）。

## 相对官方基线的改动

| # | 文件 | 改动 |
|---|---|---|
| 1 | `features/items/notifications/MomentsNotify.kt`（新增） | **朋友圈通知**：「自动刷新」完成且 SnsInfo 落库后，检测指定好友（全屏多选、按 wxid 存储）的新朋友圈，合并为一条系统通知（独立渠道 `wekit_moments_notify`，点击打开微信朋友圈页）。**周期水位线**语义：每次刷新只比较上一次刷新之后新出现的圈，扫描窗口不随使用时间增长；首次开启不补历史；按 snsId 去重。复用 `AutoRefresh` 的公开刷新监听器，零新增 DexKit hook |
| 2 | `features/items/moments/MomentsKeywordFilter.kt` + `MomentsKeywordFilterAutomation.kt`（新增） | **朋友圈关键词屏蔽**：在 SQL 查询层过滤（经典时间线复用 `WeDatabaseListenerApi.IQueryListener`；Improve 时间线经其 SQL builder `SqlObj.toSql()` 类名直钩改写，不新增 DexKit resolver）——命中关键词的 SnsInfo 行直接不返回，列表无占位项，因此没有 View.GONE 的大块空白，也没有滚动/定时重扫开销；包含/精确两种匹配模式（正则无法用纯 SQLite 谓词表达，UI 不提供）、忽略大小写；GLOBAL 规则作用于所有作者，CONTACT 规则按作者覆盖，单好友页查询（带 `SnsInfo.userName=` 条件）不改写，符合「进入单个人的朋友圈除外」；规则存自动化框架 |
| 3 | `utils/AppUpdater.kt` | **移除更新检查网络通道**：`checkForUpdate()` 恒返回「已是最新」，`downloadAndInstall()` 空实现，删除 OkHttp/DownloadManager 下载代码。模块对作者分发基础设施零依赖 |
| 4 | `ui/content/DexResolver.kt` | **禁用云端 Dex 解析**：Dex 解析对话框不再从作者 GitHub release 下载云端缓存，恒走设备本地解析（失败兜底逻辑一并移除） |
| 5 | `res/values*/strings.xml`（三个语言目录） | 新增朋友圈通知相关 8 条字符串 + 朋友圈关键词屏蔽相关 10 条字符串 |
| 6 | `app/build.gradle.kts`、`gradle/libs.versions.toml` | 构建适配：固定 versionCode **19702**，versionName `git+<short-hash>`（从 git 读取）；release 禁用 lsparanoid 保护（`-Pprotect=false`，fork CI 不装原生工具链，构建与 debug 一致）；miuix 固定为 Maven Central 可解析版本（ui/nav/core/squircle/icons/material → 0.9.5-rc06，blur/shader → 0.9.4）；`material-color-utilities` 固定 5.0.1（6.1.0 移除了 `com.materialkolor.scheme.DynamicScheme`，会导致微信启动崩溃）；compileSdk minor=2；lint `abortOnError=false` |
| 7 | `.github/workflows/build.yml`（新增） | CI：JDK 21 + Android SDK（37.2）→ 构建 release APK（正常日志）+ debug APK（详细调试日志）→ 发布到 GitHub Release |
| 8 | `app/src/main/jniLibs/arm64-v8a/*`（7 个 .so 入库） | 原生库取自官方同 commit release，CI/本地构建均无需 Rust 工具链 |
| 9 | `README.md`（本文件） | — |

**未改动**：`AutoRefresh`、自动点赞、自动转发、自定义通知等全部现有功能一行未动；无 Manifest 改动；`EnvironmentHider` 等隐私保护代码完整保留。

## ⚠️ 注意事项（安装前必读）

1. **无自动更新**：更新检查网络通道已移除，模块不会检查/下载更新。升级由你手动管理（安装本 fork 构建的新 APK）。
2. **云端 Dex 解析已禁用**：首次安装、或微信大版本更新后首次启动时，模块会在**设备本地**解析 DexKit（弹窗显示进度，首次较慢、一次性）。两种加速办法：
   - 若之前装过官方版（同包名 `dev.ujhhgtg.wekit`），Dex 缓存存于微信私有目录 `filesDir/wekit/`，**可直接复用**，无需重新解析；
   - 或先安装一次官方版完成 Dex 解析，再安装本 fork（缓存即被共享）。
   解析完成后功能正常使用，与官方版一致。
3. **微信版本范围**：与官方版相同，仅支持微信 **8.0.65–8.0.79**。超出范围的微信版本模块可能不生效（这是上游限制，非本 fork 引入）。
4. **签名不同，无法覆盖安装**：本 fork 为 debug 签名，与官方 APK 安装冲突。切换需先 `adb uninstall dev.ujhhgtg.wekit`。**卸载会清除模块配置**（存于微信私有目录），建议切换前截图记录各功能开关状态。
5. **依赖版本差异**：miuix 使用 Maven Central 发布版（0.9.5-rc06 / blur-shader 0.9.4）替代官方的 GitHub Packages SNAPSHOT（`0.9.4-5c91d5e5-SNAPSHOT`），bytecode 有细微版本差，功能无影响；CI 构建因此无需 GitHub Packages 认证。
6. **KernelSU / Zygisk 安装**：将 release APK 改名为 `.zip` 后缀，用 KernelSU 安装模块 → WebUI 勾选注入目标（微信）→ 重启设备 → 重启微信。LSPosed 模式则照常安装 APK + 作用域勾微信。
7. **隐私**：无遥测、无云控、无远程开关；朋友圈通知功能纯本地（本地 SQLite 查询 + 系统通知，零网络）。`EnvironmentHider` 在微信环境上报前抹除 root/Xposed 痕迹，完整保留。

## 构建产物

CI（推荐）：push 到 `main` 分支自动触发 `.github/workflows/build.yml`（tag 从 versionCode 自动推导，当前 `1970.2`），产物发布到 GitHub Release：

| 文件 | 说明 |
|---|---|
| `WeKit_fork_git+<sha>.apk` | release 构建（正常日志），LSPosed 安装；将 APK 改名为 `.zip` 后缀可用 KernelSU 刷入 |
| `WeKit_fork_git+<sha>_debug.apk` | debug 构建（含 `BuildConfig.DEBUG` 详细日志），排查问题时用 |

本地：`JDK 21 + Android SDK（platform-37.2/build-tools）` 后 `./gradlew assembleRelease` 或 `./gradlew assembleDebug`。

## 致谢

- 上游：[Ujhhgtg/WeKit](https://github.com/Ujhhgtg/WeKit)（原作者 Ujhhgtg，GPL-3.0）
- 朋友圈通知复用上游「自动点赞」的 SnsInfo 查询与刷新监听模式
