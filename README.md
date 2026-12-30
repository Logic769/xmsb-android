# 申报助手 · Android 客户端（xmsb-android）

![Android CI](https://github.com/Logic769/xmsb-android/actions/workflows/android-ci.yml/badge.svg)

「项目申报整理」系统的原生 Android 客户端。应用包名 `com.xmsb.app`，围绕企业申报、产业政策与资金补贴信息，提供资讯浏览、分类检索、申报待办、收藏历史、站内通知与管理台。

## 功能

- **首页**：最新公告流、推荐 Top10、统计概览/待办三个频道，支持下拉刷新与进程重建后恢复上次频道。
- **分类与检索**：按一级分类浏览、按价值/时间排序；关键词检索支持分类多选、来源多选、行业、时间区间与“仅高价值”筛选，结果按类别分组展示。
- **文章价值分 v2**：列表卡片统一展示 **“价值 N”**；高价值档由服务端 `value_band=high` 决定。搜索仍按查询相关度排序，不展示查询匹配百分比；“仅看高相关”已统一改为“仅看高价值”。
- **文章详情**：正文渲染、关键信息/申报清单、AI 摘要、相关公告、收藏，以及正文暗色/字号适配。
- **待办与申报**：近期申报截止、待办事项与准备清单。
- **我的**：收藏、浏览历史、消息通知、个性化设置、软件设置、修改密码与退出登录。
- **管理台**：统计、站点管理、账号管理（新增/启停/重置密码/一次性临时密码）、操作日志；写入操作带表单校验与临时密码弹窗。
- **安全与体验**：登录态本地缓存 + 后台会话复核、401 会话守卫、仅向 API 主机发送 Bearer、Release HTTPS-only、独立无鉴权图片客户端、Android 12+ 云备份/迁移排除；支持深色模式、1.5× 大字号与全列表 `ListAdapter + DiffUtil`。

## 技术栈

- 语言/构建：Kotlin 2.1.0、Android Gradle Plugin 8.7.3、JDK 21、Gradle Wrapper、ViewBinding
- 最低/目标/编译 SDK：minSdk 21 / targetSdk 35 / compileSdk 36
- UI：AndroidX AppCompat、Material 1.9、Fragment、Lifecycle/ViewModel、RecyclerView、SwipeRefreshLayout、Flexbox、Lottie、FlycoTabLayout
- 网络/序列化：OkHttp 4.12、Retrofit 2.11、kotlinx.serialization 1.8
- 其他：Coil 2.7、Joda-Time 2.12、WorkManager、Coroutines 1.8
- 测试：JUnit 4、AndroidX Test / Espresso

## 目录结构

```text
androidapp/
├── app/
│   └── src/
│       ├── main/java/com/xmsb/app/   # data / ui / util / constants / AppContainer
│       ├── main/res/                 # 布局、主题、颜色、drawable、network_security_config
│       ├── debug/                    # Debug 本地明文联调覆盖与 Manifest 覆盖
│       └── test/                     # JVM 单元测试
├── docs/                             # 设计、开发记录、里程碑验证与接口契约
├── gradle/                           # Version Catalog 与 Wrapper
├── tools/                            # 只读 APK/资源分析脚本
├── .github/workflows/android-ci.yml  # GitHub Actions CI
├── build.gradle.kts · settings.gradle.kts · gradle.properties
└── README.md
```

## 构建

环境要求：

- JDK 21（`JAVA_HOME` 指向 JDK 21）
- Android SDK：Platform 36、Build-Tools 34.0.0 / 35.0.0
- 无需在仓库中放置 `local.properties`；CI 使用 `ANDROID_HOME`，本地由 Android Studio/Gradle 生成且已被忽略

```bash
# 调试包
./gradlew :app:assembleDebug --no-daemon

# JVM 单元测试
./gradlew :app:testDebugUnitTest --no-daemon

# 完整 lint 与 Release 构建
./gradlew :app:lintRelease :app:assembleRelease --no-daemon
```

Windows 下把 `./gradlew` 换成 `gradlew.bat`。

### API 地址

默认 API 基地址由 `gradle.properties` 的 `xmsb.apiBaseUrl` 决定（必须以 `/` 结尾，需为 HTTPS）；可通过 Gradle 属性覆盖：

```bash
./gradlew :app:assembleDebug -Pxmsb.apiBaseUrl=https://your-host/insight/api/
```

Debug 构建允许 `10.0.2.2` / `localhost` / `127.0.0.1` 的本地明文联调（Android 8+ 由 Network Security Config 限制，Android 5–6 仅用于本地调试）；Release 构建拒绝明文网络请求，并由独立网络策略与拦截器兜底。

### Release 签名

Release 支持四项 Gradle 属性注入签名，必须同时提供或全部不提供：

```text
xmsb.releaseStoreFile
xmsb.releaseStorePassword
xmsb.releaseKeyAlias
xmsb.releaseKeyPassword
```

建议写入用户级 `~/.gradle/gradle.properties` 或由 CI 受信任的 Secret 注入，不要提交到仓库。未提供四项属性时构建产出未签名 Release APK。

## 服务端契约

客户端对接 [news-insight](https://github.com/Logic769/news-insight) 的 `/v1` API，主要接口包括 `POST /v1/auth/login`、`GET /v1/auth/me`、`GET /v1/articles`、`GET /v1/articles/{id}`、`GET /v1/search`、`GET /v1/recommendations`、`GET /v1/todos`、收藏/历史/通知/管理台接口等。

文章价值分 v2 响应字段（服务端兼容旧 `relevance_score`）：

- `value_score`：0–1 文章价值分；客户端四舍五入显示为 `价值 N`（无百分号）
- `value_band`：`high` / `medium` / `low`；优先按该字段着色与筛选
- `category_fit`：0–1 分类贴合度（当前仅用于服务端复核/降权，默认不在 UI 展示）
- `score_version`：`value-v2` 或回滚后的 `legacy-v1`

列表/检索使用 `value_band=high` 进行“仅高价值”筛选；分类页排序使用 `value_score_desc` / `value_score_asc`。搜索仍按 `relevance`（查询相关度）排序，不在客户端显示查询匹配百分比。接口细节见 [docs/api/api-contract.md](docs/api/api-contract.md) 与 [docs/15-接续开发记录-IT之家对齐与M6管理台.md](docs/15-接续开发记录-IT之家对齐与M6管理台.md)。

## 测试与 CI

- 本地运行：`./gradlew :app:testDebugUnitTest :app:lintRelease --no-daemon`
- GitHub Actions 工作流：`.github/workflows/android-ci.yml`
  - 触发：`push`、`pull_request`、`workflow_dispatch`
  - 环境：Ubuntu + JDK 21 + Android SDK（platforms;android-36、build-tools 34.0.0 / 35.0.0）
  - 步骤：Gradle Wrapper 校验 → JVM 单测 → `lintRelease` + `assembleRelease` → 上传未签名 Release APK 与失败报告
- 模拟器/真机回归覆盖首页三频道、分类筛选、搜索、收藏/历史、通知、详情、管理台、深色模式、1.5× 字号、进程重建与离线退出；历史验证记录见 `docs/16-里程碑验证记录.md`。

## 设计文档

- [实现方案 v2](docs/04-安卓端实现方案-v2.md)
- [UI 设计令牌](docs/06-IT之家UI设计令牌.md)
- [接续开发记录](docs/15-接续开发记录-IT之家对齐与M6管理台.md)
- [里程碑验证记录](docs/16-里程碑验证记录.md)
- [接口契约](docs/api/api-contract.md)

## 安全说明

- 不向客户端内置服务端 API Key / LLM 密钥；仅使用登录会话 Bearer Token。
- 登出立即清理本地会话与搜索历史；401 仅在当前 token/会话代数仍匹配时使会话失效。
- Release APK 不包含签名密钥或生产凭据；请使用未签名产物并注入自己的签名。
- 本项目仅用于个人/内部项目申报信息整理；第三方网站内容与数据归原发布单位所有。
