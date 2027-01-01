# Android CI 门禁说明

本文档说明 `xmsb-android` 的 CI 门禁、如何本地复现，以及功能测试覆盖范围与残余风险。

## 1. PR 合并门槛

一个 PR 只有在以下条件**全部**满足后才允许合并：

1. GitHub Actions `Android CI` 工作流全部 job 成功：`build`、`instrumentation` 与 `rc-release`（见下节；PR 路径全部只读，`rc-release` 仅构建并上传诊断 artifact，不签名、不发布 Release；same-repo 与 fork-equivalent PR 一致）。
2. CodeRabbit 审查通过，且所有审查意见（review comments / review threads）已解决。未解决的评论不得合并；确认为误报的评论也应在 PR 中说明并标记解决。

其他约束：

- 触发条件：`push`、`pull_request`、`workflow_dispatch`；`push`/`pull_request` 分支白名单为 `main`、`ci/android-gate`、`repair/android-20270102-014149`、`fix/android-ci-20270102-014149`；fork PR 同样只运行只读诊断路径，不需要仓库 secrets。
- `build` 与 `instrumentation` job 只构建**未签名** Release APK；`rc-release` 仅产出 debug 可安装诊断包 + unsigned Release 诊断包，所有 PR 路径均为 `contents: read`、`persist-credentials: false`，不引用任何签名 secrets、不解码 keystore、不传签名参数、不创建/更新 GitHub Release。正式签名只属于受保护可信 ref/Environment 的独立流程，本轮不创建假签名流程。
- CI 与本地 instrumentation 测试只连接合成 mock，不访问生产环境，也不发起真实 LLM/付费调用。
- 无失败重试例外：功能测试失败、XML 校验失败或 logcat 出现应用崩溃/ANR 时 job 直接失败，必须修复后重新运行。

## 2. CI Jobs

工作流：[`.github/workflows/android-ci.yml`](../.github/workflows/android-ci.yml)。

| Job | Runner | 超时 | 作用 | 产物 |
| --- | --- | --- | --- | --- |
| `build` | `ubuntu-latest` | 30 分钟 | JDK 21 + Android SDK（platform 36、build-tools 34.0.0/35.0.0）；运行 `:app:testDebugUnitTest`、`:app:compileDebugAndroidTestKotlin`、`:app:lintRelease`、`:app:assembleRelease` | 成功：`app-release-unsigned`（未签名 Release APK）；失败：`android-failure-reports`（JUnit 报告、lint HTML/TXT） |
| `instrumentation` | `ubuntu-latest` | 60 分钟 | JDK 21 + Android SDK（platform 35/36、build-tools 34/35、platform-tools、emulator、`system-images;android-35;google_apis;x86_64`）；创建 `xmsb-api35` AVD；启动 headless API 35 x86_64 模拟器（`-no-window -no-audio -no-boot-anim -no-snapshot -gpu swiftshader_indirect`，关闭系统动画）；启动合成 mock；执行 connected 测试并校验结果/logcat | `android-instrumentation-results`（`if: always()`）：instrumentation JUnit XML、HTML 报告、Gradle 日志、logcat、mock-server 日志与状态、emulator 日志 |
| `rc-release` | `ubuntu-latest` | 45 分钟 | 仅 `pull_request` 事件：检出 PR head commit，编译 debug APK 与 unsigned Release APK（`unsigned-diagnostic`；不读取签名 secrets、无 keystore、无签名参数、无 Release 发布）；经 `redact_rc_log.py` 实时脱敏并生成 `SHA256SUMS`；只读且 same-repo/fork-equivalent 一致 | workflow artifact `android-rc-<tag>`（`if: always()`，白名单：debug APK、unsigned Release APK、`mapping.txt`、`SHA256SUMS`、脱敏日志 `rc-build.log`）；无 GitHub Release |

### instrumentation 门禁步骤

1. 安装 SDK 组件并创建 API 35 AVD；要求 `/dev/kvm` 可用，否则 job 失败（不做软件模拟降级）。
2. 启动模拟器并等待 `sys.boot_completed=1` 与 Package Manager 就绪；关闭窗口/过渡/动画缩放，保持亮屏并解除锁屏。
3. 启动 `python3 tools/android_mock_server.py`（仅监听 `127.0.0.1:18080`，合成数据），轮询 `http://127.0.0.1:18080/__state` 确认就绪。
4. `adb reverse tcp:18080 tcp:18080`，清空 logcat。
5. 执行：
   ```bash
   ./gradlew :app:connectedDebugAndroidTest \
     "-Pxmsb.apiBaseUrl=http://127.0.0.1:18080/insight/api/" \
     --no-daemon --stacktrace
   ```
6. 无论 Gradle 成败都抓取 `adb logcat -d -v threadtime` 与 mock `/__state`（best effort）。
7. 运行 `tools/verify_android_test_results.py`（`if: always()`）：
   - 结果目录：`app/build/outputs/androidTest-results/connected/debug`（递归扫描 JUnit XML）；
   - 必需套件：`com.xmsb.app.Wp11AcceptanceTest`，`tests >= 8`；
   - `failures=0`、`errors=0`、`skipped=0`（跳过用例同样门禁失败）；
   - 校验 XML 中声明的 `tests/failures/errors/skipped` 与 `<testcase>/<failure>/<error>/<skipped>` 节点一致，防止残缺或伪造报告；
   - logcat 不得出现 `FATAL EXCEPTION`，不得出现 `ANR in com.xmsb.app`；
   - 任一条件不满足输出清晰摘要并以 exit code 1 失败；通过为 exit code 0。
8. 上传 `android-instrumentation-results` 工件（失败时同样上传），然后停止模拟器与 mock。

第三方 action `android-actions/setup-android` 固定到完整 commit SHA `9fc6c4e9069bf8d3d10b2204b1fb8f6ef7065407`（v3 标签提交）；其余 GitHub 官方 action（`actions/checkout`、`actions/setup-java`、`actions/upload-artifact`）使用官方主版本标签。若升级第三方 action，必须同步更新完整 SHA 与注释。

## 3. PR 诊断构建与只读工件

工作流在 `pull_request` 的 `opened` / `synchronize` / `reopened` 事件上运行 `rc-release` job（`push` / `workflow_dispatch` 不运行此 job）。检出并构建的是 **PR head commit**（`github.event.pull_request.head.sha`），不是 merge commit。

### 3.1 权限与事件边界

- 顶层与每个 job 均显式声明 `permissions: contents: read`；PR 路径没有任何 `contents: write` 覆盖，也不使用 `pull_request_target`。
- 所有检出步骤（`checkout`）设置 `persist-credentials: false`，不把仓库令牌写入 git 配置。
- `rc-release` 只读取 PR 元数据与构建输入，不引用 `secrets.*`、`github.token` 或 `GH_TOKEN`，不执行 `gh release create/edit/upload`。
- 触发白名单：`push` 与 `pull_request` 的 `branches` 均为 `main`、`ci/android-gate`、`repair/android-20270102-014149`、`fix/android-ci-20270102-014149`；`pull_request` 类型为 `opened`/`synchronize`/`reopened`；保留 `workflow_dispatch`。
- 同仓 PR 与 fork-equivalent PR 走完全相同的只读诊断路径：`head.repo`/`base.repo` 不参与权限或签名分支，两者都拿不到签名凭证、不能创建 Release。

### 3.2 诊断构建与产物白名单

- `rc-release` 固定为 `unsigned-diagnostic`：构建 `app-debug.apk` 与 `app-release-unsigned.apk`，复制为 `xmsb-android-debug-<tag>.apk` 与 `xmsb-android-release-unsigned-<tag>.apk`。只有 debug APK 可安装；unsigned Release 仅作诊断，不是正式签名发布包。
- 构建输出统一经 `tools/redact_rc_log.py` 实时流式脱敏并写入 `rc-build.log`，同时检查 Gradle producer 与脱敏 reader 双方退出码；reader 异常非零退出且不回显缓冲区或 secret。
- `tools/write_rc_verification.py --mode unsigned-diagnostic` 仅用于校验诊断 APK 并生成 `SHA256SUMS`（`sha256sum -c` 兼容格式）。
- workflow artifact `android-rc-<tag>`（`if: always()`）上传白名单仅包括：debug APK、unsigned Release APK、`mapping.txt`、`SHA256SUMS`、脱敏日志 `rc-build.log`。不上传 `RELEASE_NOTES.md`、`apk-verification.json` 或整个 `dist/` 目录。
- PR 诊断构建不创建/更新 GitHub Pre-release；本地 RC 交付不依赖 GitHub Release。

### 3.3 正式签名边界

- 正式签名不得进入 PR 工作流。它必须属于受保护可信 ref / GitHub Environment 的独立流程，使用与该流程隔离的受控凭证，并校验既有正式证书指纹。
- 本轮没有正式签名资料，不创建假的签名流程或替代 keystore；`tools/write_rc_verification.py` 保留的 `signed-release` 能力仅用于本地/可信环境的离线元数据校验，PR job 一律 `unsigned-diagnostic`。
- 日志脱敏（`tools/redact_rc_log.py`）不能替代权限边界；PR 路径的安全保证来自只读权限、无凭证引用与无 Release 写操作。

### 3.4 策略测试

`tools/tests/test_ci_privilege_policy.py` 使用 PyYAML 逐 job 解析 workflow，验证只读权限、触发事件与分支白名单、`persist-credentials: false`、无签名凭证/keystore/签名参数/Release 命令、same-repo 与 fork-equivalent 路径一致，以及诊断 artifact 白名单。仅模糊字符串检查不能替代该结构化校验。CI 的 `build` job 在缺少 PyYAML 时才安装锁定版本 `PyYAML==6.0.3`。

## 4. 本地复现

前置条件：

- JDK 21（`JAVA_HOME`）；
- Android SDK 包含 platform 35/36、build-tools 34.0.0/35.0.0、platform-tools、emulator、`system-images;android-35;google_apis;x86_64`（`ANDROID_HOME`/`ANDROID_SDK_ROOT`）；
- 一个 API 35 x86_64 AVD（CI 用 `avdmanager` 创建 `xmsb-api35`；本地也可使用已有 `xmsb` AVD）。

```bash
# 1. 启动模拟器（有多个设备时后续命令加 adb -s <serial> 或设置 ANDROID_SERIAL）
$ANDROID_HOME/emulator/emulator -avd xmsb \
  -no-snapshot -no-boot-anim -no-audio -no-window -gpu swiftshader_indirect &
adb wait-for-device
until [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ]; do sleep 2; done
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0
adb shell svc power stayon true
adb shell wm dismiss-keyguard

# 2. 启动合成 mock（另开终端；默认 127.0.0.1:18080，可用 XMSB_MOCK_PORT 覆盖端口）
python3 tools/android_mock_server.py
# 等待就绪：curl -fsS http://127.0.0.1:18080/__state

# 3. 建立反向端口映射并运行功能测试
adb reverse tcp:18080 tcp:18080
adb logcat -c
./gradlew :app:connectedDebugAndroidTest \
  "-Pxmsb.apiBaseUrl=http://127.0.0.1:18080/insight/api/" \
  --no-daemon --stacktrace
adb logcat -d -v threadtime > logcat-connected.txt

# 4. 校验结果与 logcat（失败 exit 1）
python3 tools/verify_android_test_results.py \
  --results-dir app/build/outputs/androidTest-results/connected/debug \
  --suite com.xmsb.app.Wp11AcceptanceTest \
  --min-tests 8 \
  --logcat logcat-connected.txt
echo "verify exit: $?"
```

说明：

- Windows 下将 `./gradlew` 换成 `gradlew.bat`；PowerShell 中必须给 `-Pxmsb.apiBaseUrl=...` 参数加引号，否则会被拆成多个参数。
- 单次运行失败后若要在同一 mock 进程上重跑测试，先重置合成状态：`curl 'http://127.0.0.1:18080/__control?mode=normal&reset=1'`（或重启 mock）。
- 修改 mock 端口时，`adb reverse` 与 `-Pxmsb.apiBaseUrl` 必须使用相同端口。
- 也可以不用 `adb reverse`、直接让模拟器经 `http://10.0.2.2:18080/insight/api/` 访问宿主机 mock（仅模拟器可用；CI 统一用 `adb reverse`）。

### 本地等价门禁与工具自检

```bash
# 与 build job 等价的 Gradle 门禁
./gradlew :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:lintRelease :app:assembleRelease --no-daemon

# 工具语法与单测
python3 -m py_compile tools/android_mock_server.py tools/verify_android_test_results.py tools/write_rc_verification.py tools/redact_rc_log.py
PYTHONUTF8=1 python3 -m unittest discover -s tools/tests -p 'test_*.py' -v

# workflow YAML 可解析 + 权限策略结构化校验
python3 -c "import yaml; yaml.safe_load(open('.github/workflows/android-ci.yml', encoding='utf-8'))"
PYTHONUTF8=1 python3 -m unittest tools.tests.test_ci_privilege_policy -v
# Windows PowerShell 先执行 $env:PYTHONUTF8='1'
```

### 本地验证 RC 构建与元数据（可选，仅本地/可信离线环境）

```bash
# unsigned 诊断路径
./gradlew :app:assembleDebug :app:assembleRelease --no-daemon
TAG=android-rc-local-unsigned
mkdir -p dist-unsigned
cp app/build/outputs/apk/debug/app-debug.apk "dist-unsigned/xmsb-android-debug-${TAG}.apk"
cp app/build/outputs/apk/release/app-release-unsigned.apk "dist-unsigned/xmsb-android-release-unsigned-${TAG}.apk"
cp app/build/outputs/mapping/release/mapping.txt dist-unsigned/mapping.txt
APKSIGNER="$(find "$ANDROID_HOME/build-tools" -type f -name apksigner | sort -V | tail -n 1)"
python3 tools/write_rc_verification.py --dist-dir dist-unsigned \
  --mode unsigned-diagnostic --tag "$TAG" --head-sha local \
  --repository local/local --apksigner "$APKSIGNER"

# signed 路径（仅本地/可信离线环境验证；PR workflow 不读取签名资料，也不运行此路径；不要把 keystore/密码提交到仓库）
keytool -genkeypair -keystore /tmp/local-release.keystore -storepass "${LOCAL_STORE_PW}" \
  -keypass "${LOCAL_STORE_PW}" -alias local -keyalg RSA -keysize 2048 -validity 3650 \
  -dname 'CN=Local RC Test'
./gradlew :app:assembleRelease --no-daemon \
  -Pxmsb.releaseStoreFile=/tmp/local-release.keystore \
  -Pxmsb.releaseStorePassword="$LOCAL_STORE_PW" -Pxmsb.releaseKeyAlias=local \
  -Pxmsb.releaseKeyPassword="$LOCAL_STORE_PW"
TAG=android-rc-local-signed
mkdir -p dist-signed
cp app/build/outputs/apk/debug/app-debug.apk "dist-signed/xmsb-android-debug-${TAG}.apk"
cp app/build/outputs/apk/release/app-release.apk "dist-signed/xmsb-android-release-signed-${TAG}.apk"
cp app/build/outputs/mapping/release/mapping.txt dist-signed/mapping.txt
python3 tools/write_rc_verification.py --dist-dir dist-signed \
  --mode signed-release --tag "$TAG" --head-sha local \
  --repository local/local --apksigner "$APKSIGNER"
```

## 5. 合成 Mock Server

- 位置：`tools/android_mock_server.py`，仅使用 Python 标准库（Python 3.10+），不读取仓库外文件。
- 监听：固定绑定 `127.0.0.1`，默认端口 `18080`，可用环境变量 `XMSB_MOCK_PORT` 覆盖（1–65535）。不提供对外监听。
- 作用：为 `Wp11AcceptanceTest` 提供登录/会话、文章列表/详情/搜索、分类、收藏/历史、通知、个性化设置、Jobs 生命周期、管理员统计与申报清单等合成响应；所有账号、token、文章、通知与凭据均为测试夹具，不包含真实数据。
- 日志：仅打印 `METHOD path -> status`，不打印请求体、token、密码或文章正文。
- 控制端点（仅供测试/CI）：`GET /__state` 返回合成状态（含 prefs、favorites、history、checklists 等）；`GET /__control?mode=<normal|expire_next|slow_once|offline|timeout>&reset=1` 控制故障注入并重置可变状态（含 prefs、通知已读、favorite/history/checklist、token、job 计数）。不要部署到生产或暴露到公网。
- 不得在 mock、测试或 workflow 中加入真实凭据、生产地址或付费 API 调用。

## 6. 功能覆盖矩阵

### Espresso connected 测试（`com.xmsb.app.Wp11AcceptanceTest`，8 条）

| Espresso 用例 | 覆盖行为 |
| --- | --- |
| `adminLogin_AdminConsole` | 登录页普通入口拒绝管理员账号、管理员模式登录成功、进入管理控制台并展示统计（文章总数 12）、返回 |
| `editorHome_Category_Search_Detail_Favorite` | 编辑用户首页加载公告流、分类页列表加载、两段式搜索（输入关键词 → 结果列表）、点击搜索结果进入详情 WebView、收藏状态往返（收藏 → 取消收藏） |
| `adminArticle_ChecklistGenerate` | 管理员直接打开文章详情 WebView、页面渲染、通过 JSBridge 生成并展示申报清单 |
| `adminJobsPage_LifecycleAndStates` | 个人中心 → 软件设置 → Jobs 列表；`queued → running → partial` 生命周期、失败作业与错误分类、运行中停止轮询/手动刷新/再次停止、队列重试提示、降级成功标识、未知作业 ID 停止轮询 |
| `logout_clearsSessionAndSearchHistory` | 个人中心 → 软件设置 → 账户 → 退出确认 → 返回登录页，并清空 token、用户快照与搜索历史 |
| `unauthorized401_clearsSessionAndHistory` | 失效 token 启动首页，`/v1/auth/me` 返回 401 后跳转登录页并清理本地会话与搜索历史 |
| `notifications_ListAndMarkAllRead` | 消息通知列表加载两条合成通知、未读计数展示、点击“全部已读”后未读数归零且入口隐藏、登录态保持不变 |
| `profilePreferences_LoadToggleSavePersists` | 个人中心 → 软件设置 → 个性化设置：从 mock 加载设置（推送开启、行业胶囊），关闭消息推送并保存，mock 状态确认持久化；重新进入面板后刷新仍为关闭 |

这些用例通过仪器测试进程直接驱动 Activity/Fragment 与真实 OkHttp/Retrofit 网络栈，覆盖 UI 导航、异步加载、状态渲染与 mock 端交互；不连接生产后端。

### JVM 单元测试与静态门禁

`:app:testDebugUnitTest` 覆盖 ViewModel/Repository/网络拦截器/模型序列化/契约与无障碍静态断言，是 `build` job 的硬门禁（以 CI 实际运行结果为准；当前基线为 45 个测试文件、46 个 JUnit suite、255 个用例，全部通过）。

| 领域 | 代表测试 |
| --- | --- |
| 登录与会话 | `LoginViewModel*Test`、`PrefsSessionTest`、`AuthInterceptorTest`、`HttpTimeoutsTest` |
| 首页/分类/搜索/文章 | `HomeViewModelTest`、`CategoryViewModelTest`、`CategoryFilterTest`、`SearchViewModelTest`、`SearchQueryTest`、`ArticleViewModelWp8Test`、`ArticleScrollPositionTest`、`ArticlePayloadValueTest` |
| 收藏/历史/个人设置 | `ProfileViewModelFavoritesTest`、`ProfileViewModelBatchDeleteTest`、`ProfileViewModelStaleMutationTest`、`ProfileViewModelNullSafetyTest`、`PasswordRulesTest` |
| 通知 | `NotificationsViewModelTest`、`NotificationsScrollRestoreTest`、`NotificationsSavedStateTest` |
| Jobs | `JobsViewModelTest`、`JobsViewModelWp8Test`、`JobsResumeTest`、`JobsViewModelSubmitTest`、`JobPollingRunnerTest`、`JobPollingSessionTest`、`JobRepositoryTest` |
| 管理台 | `AdminAccessStateTest`、`AdminStaleGuardTest`、`AdminWriteRulesTest` |
| 契约/模型/工具 | `ContractV2Test`、`ApiCallContractTest`、`ApiServiceValueQueryTest`、`ValueModelSerializationTest`、`JobModelsContractTest`、`NullSafetyRepositoryTest`、`UiStateKitTest`、`UiStateUnifiedTest`、`FormatsTest`、`AppVocabTest`、`UiAccessibilityStaticTest` |
| 申报清单 | `ArticleRepositoryChecklistTest` |

### 未覆盖项与残余风险

- 场景类：离线/弱网/超时/慢响应（mock 支持 `offline`/`timeout`/`slow_once` 故障注入，但 Espresso 未覆盖）、会话中途过期、屏幕旋转/进程被杀后的状态恢复、通知单条点击进入详情与单条已读失败重试、下拉刷新交互。
- 页面类：我的收藏/浏览历史面板的 Espresso 端到端（含批量取消、分页、清空历史；JVM 有 ViewModel 级测试）、待办页、修改密码、关于/清除缓存、管理台站点/用户写入与操作日志、管理员文章清单之外的详情交互。
- 视觉/无障碍：深色模式、1.5× 大字号、TalkBack、多语言/多分辨率截图回归未做自动化；`UiAccessibilityStaticTest` 只做静态属性断言。
- 设备矩阵：CI 只跑 API 35 `google_apis` x86_64 模拟器；未覆盖真机、其他 API level、ARM、平板/折叠屏、低内存/慢设备。
- 发布链路：正式签名属于受保护可信 ref/Environment 的独立流程，当前 PR workflow 只产出 unsigned-diagnostic 诊断包；签名 APK 安装/升级、R8 产物运行验证、HTTPS-only 网络策略的真机验证均不在 CI（`build` 仅验证 unsigned Release 能编译）。
- 后端兼容：instrumentation 只验证合成 mock 契约；真实后端联调由后端测试/独立环境负责。
- 代码审查：CodeRabbit 是 PR 流程门禁，不是 GitHub Actions job；合并前需人工确认 review 状态与未解决评论数为 0。

## 7. 工件与排障

- `android-instrumentation-results`（`if: always()`）：
  - `app/build/outputs/androidTest-results/`（含 JUnit XML 与逐用例设备日志）；
  - `app/build/reports/androidTests/`（HTML 报告）；
  - `instrumentation-gradle.log`、`logcat-connected.txt`、`mock-server.log`、`mock-server-state.json`、`emulator.log`。
- `android-rc-<tag>`（`if: always()`，只读 PR 诊断）：仅上传 `dist/xmsb-android-debug-*.apk`、`dist/xmsb-android-release-unsigned-*.apk`、`dist/mapping.txt`、`dist/SHA256SUMS` 与脱敏日志 `rc-build.log`；不创建 GitHub Release。
- `build` 成功产物：`app-release-unsigned`；失败产物：`android-failure-reports`。
- 常见失败定位：
  - `verify_android_test_results.py` 报“no JUnit XML files found”：Gradle 在测试执行前失败（查看 `instrumentation-gradle.log`），或结果目录不在 `app/build/outputs/androidTest-results/connected/debug`。
  - 报 required suite missing / tests below minimum：套件未执行、用例被过滤或新增/删减用例后未同步 `--min-tests` 与 workflow。
  - 报 skipped/failures/errors：查看 HTML 报告与 XML 中的 `<failure>/<error>/<skipped>` 节点。
  - logcat 命中 `FATAL EXCEPTION` 或 `ANR in com.xmsb.app`：查看 `logcat-connected.txt` 与 instrumentation 逐用例日志。
  - 模拟器未就绪/超时：检查 job 日志中的 `/dev/kvm`、`emulator.log` 与 `adb devices -l`；本机多设备时设置 `ANDROID_SERIAL`。
  - mock 未就绪：检查 `mock-server.log` 与端口占用；容器/宿主机需允许绑定 `127.0.0.1:18080`，设备侧需 `adb reverse tcp:18080 tcp:18080`。
  - `rc-release` 报诊断 APK/apksigner 校验失败：确认 unsigned Release 未被意外签名、debug APK 可被 apksigner 校验，并检查 `$ANDROID_HOME/build-tools` 下 apksigner 是否存在。
  - `rc-release` 报 `redact_rc_log: downstream closed` 或 producer/reader 退出码非零：查看 `rc-build.log` 与 Gradle 输出，确认脱敏 reader 没有被下游关闭或编码异常中断。
  - 想确认权限/签名/Release 隔离：运行 `tools/tests/test_ci_privilege_policy.py`；正式签名问题不属于 PR workflow 排障范围。
