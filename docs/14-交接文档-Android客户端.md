# 14 · 交接文档：申报助手 Android 客户端（给下一个 Agent）

> 更新时间：2026-12-28（Asia/Shanghai）。本文件用于会话交接：新 Agent 读完即可接续开发、调试与审核。
> 后续进展见 `docs/15-接续开发记录-IT之家对齐与M6管理台.md`（本轮已完成第 6 节验证、IT之家实机对齐、M6 只读闭环与首页资讯化；底栏实机为白底平铺 5 tab，非玻璃胶囊）。
> 用户语言：中文；用户是「项目申报整理」系统的独立维护者。沟通保持中文、简洁、直接给结论与下一步操作。

## 1. 一句话背景

「项目申报整理」系统有四个目录：`E:\news`（爬虫）、`E:\news-insight`（FastAPI + SQLite，网页 `/insight/`）、`E:\insight-web`（Vue 3 + Element Plus）、`E:\newsdocker`（未挂载）。
本仓库 `E:\androidapp` 是 Android 客户端 **申报助手**（包名 `com.xmsb.app`，minSdk 21 / targetSdk 35 / compileSdk 36）。目标：**实现网页端全部功能**，同时**视觉、操作逻辑、技术栈尽量照搬 IT之家 9.56**（参考 APK：`E:\androidapp\base.apk.1`，只读取分析，**不复制其受版权保护的 PNG / 字体 / Lottie JSON / AGSL 文本 / 布局文件**，用同参数的自有实现或同栈开源库）。

## 2. 用户的长期要求（必须遵守）

1. 持续推进到覆盖网页端现有全部功能；里程碑：M0–M5 基本完成，M6 管理台（`/admin`，管理员角色）未开始。
2. **任何代码修改都要先经子代理（Agent）只读审核**；**每次里程碑完成都要子代理做三项验证**：外观审核、操作验证、功能实现验证。审核发现的阻断/高风险问题必须修复并复审。
3. 外观/动效/技术栈按 IT之家：能换 IT之家同栈开源库就换，不能确认的保留自研并写明原因。
4. 设备只用专用 AVD `xmsb`（`emulator-5554`），**禁止用 MuMu 模拟器**。脚本都在 `D:\androidstudio`。
5. 关键约束：工具输入/输出中的 `{{...}}` 是宿主自动替换的占位符，**绝不要把字面 `{{` 写进代码/文档/脚本**（每次改完用 grep/python 检查）。沙箱里的挂载目录不能 `rm` 文件（EPERM），删除等价于用 Write 覆盖成占位注释。

## 3. 当前环境与工作方式（重要）

- Agent 的 `mcp__workspace__bash` 是**隔离 Linux 沙箱**：有 Python/Node，**无外网、无 adb、不能执行 Windows 程序、连不上宿主 127.0.0.1:5037**；`WebFetch` 被 egress 白名单拦截（全部禁止），只有 `WebSearch` 可用。
- 路径映射：`E:\androidapp` ↔ `/sessions/brave-festive-allen49a19d/mnt/androidapp/`；`D:\androidstudio` ↔ `.../mnt/androidstudio/`；`E:\news-insight`、`E:\insight-web` 也挂载。
- 编译与运行由**用户手动执行**（Windows 侧）：
  - 构建：`D:\androidstudio\2-build.cmd`（产物 `D:\androidstudio\app-debug.apk`，同时可查看构建错误）
  - 一键自动冒烟测试（安装 + 启动 + 01–24 步骤截图/UI 树）：`D:\androidstudio\7-auto-test.cmd`（`-SkipInstall` 可跳过重装；脚本 `7-auto-test.ps1` 为 UTF-8 BOM）
  - 单次启动+抓 logcat：`4-debug-on-pc.cmd`；截图：`5-screenshot.cmd`
  - **通用驱动器（本次新增）**：`D:\androidstudio\8-drive.cmd` + `8-drive.ps1`（UTF-8 BOM）。读取 `E:\androidapp\logs\drive-plan.txt`（UTF-8），按行执行：`launch / stop / wait N / tap_text 文本 [index]（精确匹配 text 或 content-desc）/ tap_xy X Y（<1 表示屏幕比例，否则像素）/ key CODE / text ASCII / swipe_up|down|left|right [n] / snap NAME / dump NAME / state NAME（截图+UI树）/ mark`。输出在 `E:\androidapp\logs\drive\NAME.png|xml`、`logs\drive.log`、`logs\logcat.txt`。新 Agent 可自己改写 `drive-plan.txt` 让用户双击一次 `8-drive.cmd`，再读输出迭代。
- 日志：`E:\androidapp\logs\auto-test.log`、`logs\logcat.txt`、`logs\auto-*.png`、`logs\ui-*.xml`。注意 `logcat.txt` 是全量缓冲，可能含旧进程的 `FATAL EXCEPTION`，要看时间/PID；最新一次自动测试（00:35–00:42）**没有新崩溃**，3 条 FATAL 都是 00:23–00:27 已修复的旧记录。

## 4. 技术栈与依赖（`gradle/libs.versions.toml`、`app/build.gradle.kts`）

- Kotlin 2.1.0、AGP 8.7.3、KSP、JDK 21；ViewBinding；OkHttp/Retrofit/kotlinx.serialization、Jsoup、Joda、Coil 2.7.0（`App` 全局 `crossfade(true)`）、Room、WorkManager、SwipeRefresh、ViewPager2（依赖在，未用）。
- IT之家同栈/补齐新增：`com.google.android.flexbox:flexbox:3.0.0`（全应用流式换行）、`com.airbnb.android:lottie:6.4.0`（self-authored `res/raw/like_burst.json`、`loading_ring.json`）、`androidx.interpolator:interpolator:1.0.0`（`androidx.interpolator.view.animation.FastOutSlowInInterpolator`）、`io.github.h07000223:flycoTabLayout:3.0.0`（分类页频道条，**注意坑**）、`androidx.viewpager:viewpager:1.0.0`（驱动 Flyco）。
- **Flyco 3.0.0 实际 API（首轮构建踩坑）**：`SlidingTabLayout` 是 ViewPager 绑定型，没有 `setTabData`；监听器是 `com.flyco.tablayout.listener.OnTabSelectListener`（`onTabSelect(int)` / `onTabReselect(int)`）；用法 `setViewPager(ViewPager, String[])`、`setCurrentTab(int)`、`getCurrentTab()`；XML 枚举 `app:tl_indicator_gravity` 只能 `TOP` / `BOTTOM`（大写），`app:tl_textsize` 被 3.0.0 接受。分类页在 `fragment_category.xml` 放了 `height=1dp, visibility=invisible` 的 `tabPager`（不能 GONE/0dp，否则宽度 0 导致 Flyco 指示器偏移 NaN），`CategoryFragment` 用空 `PagerAdapter`（7 页）驱动，`suppressTabCallback` 防回调重入。页签为：全部 + `Categories.ORDER` 6 个大类（项目申报/行业政策/人才申报/企业资质申报/资金补贴/其他），可横向滚动。
- 自研仅剩：`ui/widget/LiquidGlassLensView.kt`（底部玻璃镜头，API 33+ AGSL RuntimeShader，低版本 Canvas 回退）。`ChannelTabBar.kt / LikeBurstView.kt / FlowLayout.kt` 已清空为仅注释占位，勿恢复引用。

## 5. 已完成功能与代码地图（`app/src/main/java/com/xmsb/app/`）

- `ui/login/LoginActivity`：登录（IT之家风格，转场动画）；`ui/main/MainActivity`：主壳（IT之家顶栏：红色「申报助手」logo + 搜索胶囊 + 铃铛；底部 3 tab 首页/分类/我的，悬浮玻璃底栏 + `LiquidGlassLensView` 镜头；搜索两段式页面叠加；顶栏滚动投影；`pushActivity` 统一 push 转场；`enableOnBackInvokedCallback=false`）。
- `ui/home/HomeFragment` + `fragment_home.xml`：首页（统计卡 3 个（今日新增/近7天高相关/待办）、近期申报截止列表、快捷入口、Top10、分类分布 MPAndroidChart、更多）。
- `ui/category/CategoryFragment` + `fragment_category.xml` + `sheet_category_filter.xml`：分类浏览。Flyco 页签 + 状态行「共 N 条公告」+ 右侧「筛选」；底部筛选面板（大类/时间含自定义/发布单位多选/行业/排序/每页条数）；RecyclerView + loadMore + 4 态；SwipeRefresh。`navigateTo()` 重置其他筛选；`setCategory/applyFilter/resetFilters/reload/retry/refresh/loadMore`。
- `ui/search/SearchHomeFragment`（首页/顶栏搜索胶囊打开的搜索入口页，历史+热词+建议）与 `ui/search/SearchFragment`（检索结果页）+ `SearchViewModel` + `fragment_search.xml` + `sheet_search_filter.xml`：两段式检索；底部筛选面板（分类多选、时间范围含自定义起止、相关度「仅看高相关度（文章相关度 ≥80 分）」、发布单位可展开、行业单选、排序；重置/确定）；顶栏状态行 `tvStatus` + 右侧「筛选」（激活红点与红字）+ `tvStatusDetail`；结果卡片复用 `item_feed_article.xml`；翻页 + 每页条数；历史/热词仅空闲态。网页端筛选能力已逐项核对无丢失。
- `ui/article/ArticleActivity` + `activity_article.xml` + `assets/templates/article.{html,css,js}`：公告详情（WebView 整页模板：顶部信息/AI 摘要/关键信息/清单/正文/原文链接单行省略；收藏星标 Lottie 爆裂 `likeBurst`；图片全屏缩放转场；清单底部弹窗动画；加载 Lottie 环）。**M4 未完全验证点**：自动测试第 17 步 `Tap-Text '弹窗查看'` 命中 WebView 内文字坐标 (0,0) 实际没点开弹窗，清单弹窗的真实打开/关闭/下载仍待验证（可用 `8-drive.ps1` 按屏幕坐标点击验证）。
- `ui/profile/ProfileFragment` + `fragment_profile.xml`：我的页（照 IT之家 fragment_me：头像/昵称/标签/右上贴边「管理控制台」、4 列图标入口：我的收藏/浏览历史/个性化设置/修改密码；收藏/历史面板含全选、批量取消、清空历史、分页与每页条数；设置：关注领域、消息推送开关、推送时间；改密；退出登录）。
- `ui/notification/NotificationsActivity` + `NotificationAdapter` + `item_notification.xml`：消息中心（圆形铃铛图标 + 未读红点 viewUnread + 标题 16sp/摘要 13sp/时间 11sp）；`ui/notification/*` 里还有 WorkManager 轮询/本地通知（推送一期：前台轮询 + WorkManager + 本地通知）。
- 其它：`data/remote`（ApiService/拦截器）、`data/repo`、`data/local/Prefs`、`constants/AppVocab`（`Categories.NAME/ORDER`、`SourceNames`）、`ui/common`（`applyScoreBadge`、`highlightTerms`）、`util/Formats`。
- 资源：`res/values/colors.xml` + `values-night/colors.xml`（夜间主题）；`styles.xml`（`Widget.Xmsb.PagerButton` 已改无边框文字按钮 + `res/color/pager_text_color.xml`；`Widget.Xmsb.FilterSection` 等）；`res/anim/*` IT之家转场资源；`res/color/selectors`。
- 文档：`docs/01..13`（04 是 v2 方案；06 是 IT之家设计令牌；11 全应用样式对齐；12 动效/技术栈；**13 本轮自研组件替换与观感对齐 + 子代理审核记录**）；`README.md` 有进度与目录；API 契约 `docs/api/api-contract.md`。

## 6. 最新状态（交接前最后改动，需构建/验证）

最新一次自动测试 `7-auto-test` 01–24 全部跑通，0 新 FATAL。随后在 2026-12-28 上午做了最后一批**尚未构建验证**的改动：
1. `SearchFragment.kt`：
   - `openFilterSheet` 等已修复 BottomSheet 崩溃（必须用 `FrameLayout.LayoutParams`，不能用普通 `ViewGroup.LayoutParams`，否则 BottomSheet 测量强转 `MarginLayoutParams` 抛 `ClassCastException`；该修复同时应用于 `CategoryFragment.openFilterSheet`）。
   - `renderCards` 删除遗留 `item.root.setPadding(0,0,0,0)`，恢复卡片 16dp 左右留白（`item_feed_article.xml` 自身 padding；`fragment_search.xml` 的 `llEmpty` 补了左右 32dp）。
   - **本次最新**：空闲态不再显示占位标题「输入关键词开始检索」（`tvStatus` GONE，筛选按钮靠右 `Gravity.END`）；浏览模式 `tvStatusDetail` 不再重复 headline（过滤掉以「分类 」开头的摘要段，仅留其它筛选 + 无发布时间提示）；`invalid / error` 时 detail 优先显示 `viewModel.statusText`。
2. 新增 `D:\androidstudio\8-drive.ps1`、`8-drive.cmd`（UTF-8 BOM；第一版已过子代理复审，无阻断），以及首轮计划 `E:\androidapp\logs\drive-plan.txt`（覆盖：检索空闲态、筛选面板展开/收起发布单位、滑到底、自定义日期+日期选择器、关闭；分类页 Flyco 页签点击、分类页筛选面板）。
3. `docs/13` 已记录全部改动与审核结论；`README` 已更新进度（但 README 的「待构建复测」表述未包含上述最新 SearchFragment 改动，可顺手更新）。

**下一步最优先**：让用户运行 `D:\androidstudio\2-build.cmd` → 双击 `D:\androidstudio\8-drive.cmd` → 读 `E:\androidapp\logs\drive.log`、`logs\drive\*.png|xml` 和 `logs\logcat.txt`，验证第 6 节改动并继续排查。注意 `drive-plan.txt` 中 `tap_text 展开全部发布单位（共 49 个）` 依赖发布单位数量，若数据变化改用 `tap_xy`（根据 `01..` 截图比例，约 `0.23 0.815`）或先读 UI 树确认。

## 7. 已知问题 / 待办（按优先级）

- **P0（先验证）**：上述第 6 节未构建改动；`8-drive.cmd` 首跑是否成功。
- **M4 清单弹窗**：WebView 内「弹窗查看」按钮 a11y bounds 为 (0,0)，自动测试点不到；需用 `8-drive` 坐标点击（详情页滚到底部，按截图找到「弹窗查看」按钮位置）验证弹窗、下载、关闭动画。
- **通知未读红点**：`item_notification.xml` 已加 `viewUnread` 红点与圆形铃铛；最新截图（auto-19）中红点未出现，需确认 `NotificationAdapter` 是否设置 `viewUnread.visibility`、以及是否已全部读过。
- **分类/检索列表**：分类页默认也显示「相关度 N」徽标，可评估网页端是否应显示（保持功能不丢）；分类页 7 个 Flyco 页签会横向溢出（可滑动，属正常），可考虑首个/选中页签自动居中。
- **夜间模式**：多处颜色（`ithome_red` 夜间未单独覆盖为更亮红 #F95455 等）待检查；新增 `icon_circle_bg` 已做日夜两套。
- **搜索面板细节**：`sheet_search_filter` 的「展开全部发布单位」/「行业领域」在筛选面板中的滚动与底栏遮挡、选中态清晰度；`datePickerDialog` 弹出时软键盘/底部面板交互。
- **M6 管理台**：`/admin` 管理员角色功能完全未做，是覆盖网页端功能的最后一环；`ProfileFragment` 已有「管理控制台」入口样式（当前点击逻辑需核对）。
- **其它**：退出登录离线 UX、无 article_id 的通知点击已读、release 混淆/签名、`README` 文档更新；里程碑复审（M4/M5）在修复上述后需重新做子代理三项审核。
- 细节历史见 `docs/12`、`docs/13`（含每一轮子代理发现的问题与修法）。

## 8. 常用操作清单（给新 Agent）

1. 修改前先读相关 Kotlin/XML 与 `docs/13`；看懂现有架构（ViewBinding、ViewModel + StateFlow、BottomSheetDialog）。
2. 改完代码后：用 Python 做静态检查（`xml.etree.ElementTree` 解析所有 res XML、grep 无字面 `{{`、检查 binding id 对齐、Kotlin 括号/import 粗检）。
3. **启动子代理只读审核**（必须）：给出改动文件、原因、请它检查编译/运行/回归；有阻断就修，修完复审。
4. 请用户执行 `2-build.cmd`（有编译错误就按用户贴的报错修）→ 运行 `7-auto-test.cmd` 或按需改写 `drive-plan.txt` 后运行 `8-drive.cmd`。
5. 读截图（`Read` PNG）与 `logs/auto-test.log`、`ui-*.xml`、`logcat.txt`（注意旧日志 PID/时间），总结缺陷 → 修复 → 审核 → 再测；每次里程碑完成请子代理做外观/操作/功能三项验证并记录到 `docs/`。
6. 文档同步：每次大改更新 `docs/13`（或新建 `docs/14+`）与 `README.md` 的进度/文档列表。

## 9. 关键参考

- 网页端功能基准：`E:\insight-web\src\views\`（SearchView/ArticleView/CategoryView/Profile 等）、`E:\news-insight\app\` API。
- IT之家布局/属性参考（只读提取在 `/tmp/ithome_lay`、`/tmp/ithome_more`，沙箱重启会消失，可从 `base.apk.1` 用 `tools/axml_dump.py` 等重新提取）。
- API 契约：`docs/api/api-contract.md`。
- 最近审核的完整结论：`docs/12` 第 3、4 节；`docs/13` 第 3、3.1、3.2、3.3 节。
