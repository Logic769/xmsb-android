# IT之家 UI 设计令牌（从 base.apk 资源表抽取）

> 更新（2026-12-28）：下表保留 IT之家原始设计参数作为备查；2026-12-28 完成未使用资源清理，删除了当前代码未引用的历史 token 资源（57 个默认资源 + 8 个夜间色，清单与原因见 `docs/15` 第 33 节）。需要这些参数时可按表重新添加同名资源。

- 日期：2026-12-27
- 来源：`E:\androidapp\base.apk.1`（IT之家 9.56，com.ruanmei.ithome）的 `resources.arsc` 与 `res/layout/*.xml`
- 工具：`tools/arsc_dump.py`（资源表解析）、`tools/axml_resolve.py`（二进制布局 XML → 可读树，资源引用经 ARSC 还原）
- 用途：安卓端「申报助手」（com.xmsb.app）的**外观、版式、字号、间距、圆角、深浅色**按本文令牌实现，对齐 IT之家 App 内部观感
- 边界：**只学样式与版式**。不复制 IT之家 Logo、字体、图标 PNG、品牌名、文案；本项目的图标全部是自绘/开源 Material 矢量图，品牌名是「申报助手」

> 用户 2026-12-27 决策：「软件内部外观和样式以及其它细节直接复用 IT之家」——覆盖 04 文档 §3.5 中「色值不照抄、主色用 insight-web `#1890FF`」的旧口径，改为主色 `#D22222`、字体色、背景、字号、底栏、频道条、列表项均照 IT之家令牌。网页端配色不变。

## 1. 颜色（day / night）

ARSC 中原始条目名 → 本项目资源名（`res/values/colors.xml` 与 `res/values-night/colors.xml`）。

| IT之家条目 | 日间 | 夜间（values-night） | 本项目资源 | 用途 |
| --- | --- | --- | --- | --- |
| `colorAccent` / `colorPrimary` / `ithomeRed` | `#D22222` | `#D22222`（夜间 `colorPrimaryNight=#040404` 是状态栏类壳色，强调红不变） | `ithome_red` | 主色：选中态、按钮、指示器、徽标、品牌字 |
| `ithomeRedDark` / `colorPrimaryDark` | `#F95455` | — | `ithome_red_dark` | 主色亮阶（按压/次级强调） |
| `windowBackground` / `contentBackground` | `#FFFFFF` | `windowBackgroundNight=#191919` | `window_background` | 页面、卡片、顶栏、底栏底色 |
| `windowBackgroundGrey` / `line_divider` | `#F5F5F5` | `windowBackgroundGreyNight=#131313` | `window_background_grey` / `line_divider` | 8dp 区块分隔条、细分隔线 |
| `contentForeground` / `windowBackgroundGrey` | `#F5F5F5` | `contentForegroundNight=#242424` | `content_foreground` | 输入框底、搜索胶囊底、卡片软底、进度条底 |
| `contentForegroundCard` | `#F4F5F6` | `contentForegroundCardNight=#1C1C1E` | `content_foreground_card` | 卡片底（备用） |
| `cardBackground` | `#FFFFFF` | `cardBackgroundNight=#1C1C1D` | `card_background` | 通用卡片底（备用） |
| `core_text` | `#242424` | `core_text_night=#D1D1D1` | `core_text` | 标题、正文、选中频道字、图标 |
| `desc_text` | `#7F7F7F` | `desc_text_night=#8B8B8B` | `desc_text` | 描述、未选中频道字、提示、次按钮文字 |
| `additional_text` | `#A1A5AB` | `additional_text_night=#515151` | `additional_text` | 列表 meta（来源/时间/评论）、hint 小字 |
| `line` | `#F7F7F7` | `line_night=#242424` | `line` | 列表项 0.5dp 底线 |
| `btn_bg_light` | `#F2F3F4` | `btn_bg_night=#242424` | `btn_bg_light` | 浅灰按钮底 |
| `btn_text_light` | `#FFFFFF` | `btn_text_light_night=#C2C2C2` | `btn_text_light` | 按钮文字 |
| `thumb_border_color` | `#DDDDDD` | `thumb_border_color_night=#000000` | `thumb_border` | 缩略图边框 |
| `item_ripple` | `#CFD8DC` | `item_ripple_night=#1E1E1E` | `item_ripple` | 点击反馈（本项目用系统 ripple 代替） |
| —（推导） | `#999999` | `#777777` | `bottom_nav_unselected` | 底栏未选中图标/文字（IT之家底栏未选中为中性灰） |
| —（推导） | `#DDDDDD` | `#3A3A3A` | `chip_stroke` | 筛选胶囊描边（对齐 `BorderTextView` 1dp 描边风格） |
| —（推导） | `#A1A5AB` | `#777777` | `hint_text` | 输入框 placeholder（夜间对齐 `text_hint_color_night=#777777`） |
| —（语义，沿用网页端） | `#52C41A` / `#FAAD14` / `#FF4D4F` | 同 | `score_high` / `score_medium` / `score_low` + `*_bg` | 相关度徽标三级色（绿≥80 / 黄≥60 / 红<60） |
| — | `#D22222` | `#EB5254` | `error_text` | 错误提示（夜间用 IT之家 `comment_against_night`/红） |

> 夜间三档（`windowBackgroundDarkNight=#131313`、`windowBackgroundNightAmoled=#0F0F0F`、`windowBgNightAmoled=#000000`）已在 ARSC 中出现；本期只落到 `values-night` 的普通夜间档，AMOLED 开关留到 M7。

## 2. 字号与行距

| IT之家令牌 / 布局属性 | 值 | 用在哪 |
| --- | --- | --- |
| `news_detail_title_size` | `22sp`（`item_article_head` 实际 20sp bold） | 详情标题 |
| 登录页标题 `tv_login_type` | `23sp`、`#000000`，左右边距 30dp | 登录页 |
| `news_list_title_size`（列表布局实际） | `15sp`，`lineSpacingExtra=1.5dp`、`lineSpacingMultiplier=1.05`、`letterSpacing=0.05`，maxLines 3，`ellipsize=end` | 列表标题、首页推荐标题、待办标题 |
| `news_list_title_size_new_theme` | `16sp` | 分节标题（`item_feed_title` 16sp bold） |
| 列表 meta `tv_small_tags` / `tv_count_comment` | `11sp`，色 `additional_text` | 来源/分类/时间/相关度 |
| 摘要 `tv_content_for_article` | `14sp` core_text，maxLines 4，行距同列表（本项目用 13sp desc_text 的「AI 摘要」行） | 高相关摘要 |
| `comment_font_size` | `15sp` | 正文备用 |
| `news_list_title_default_font_size` | `14sp` | 备用 |
| 详情作者 `tv_username` / 时间 | `14sp` / `11sp` | M4 详情 |
| 登录输入框 | `15sp`，提示 `desc_text` | 登录页 |
| 登录主按钮 | `16sp` 白字 | 登录页 |
| 登录页说明 `tv_auto_create_account_tip` | `14sp` `desc_text` | 登录页副标题 |
| 登录协议小字 | `12sp` `additional_text` | 备用 |
| `setting_item_text_size` | `14sp` | 设置项（M5） |
| `chip_text_size` | `13dp` | 筛选胶囊（本项目 13sp） |
| 底栏选中/未选中 | `11.5sp` / `11sp`（`bottom_navigation_text_size_*`） | 底栏（本项目统一 11sp 防跳） |
| 相关度徽标 | `10sp`（对齐 IT之家 9sp 标签） | 列表右侧 |
| 快捷入口 label / desc | 14sp / 11sp（对齐 `item_feed_title` 与 meta） | 首页 |

字体族：系统默认 sans-serif（IT之家布局里 `fontFamily="sans-serif"`），不引入第三方字体。

## 3. 间距、尺寸、圆角

| IT之家令牌 / 属性 | 值 | 用在哪 |
| --- | --- | --- |
| `common_margin_left_right` | 16dp | 列表左右内边距、分节标题左右 |
| `common_margin_half` | 8dp | 图文间距、小间距 |
| `news_list_item_divider` | 8dp | 列表项上下内边距（`paddingTop/Bottom`） |
| `feed_list_item_space` / `_half` | 10dp / 5dp | 卡片内边距 |
| `news_list_img_width` × `news_list_img_height` | 110dp × 87dp | 右图缩略图（本期列表无图数据，令牌备 M4/M7） |
| `news_list_one_img_height` | 165dp | 大图缩略图 |
| `news_list_three_img_width` × `_height` | 105dp × 78dp | 三图 |
| `news_list_img_radius` / `feed_card_img_radius` | 4dp | 缩略图圆角 |
| `img_radius` / `feed_card_corner_radius` | 10dp | 卡片圆角（统计卡/快捷入口/软卡片） |
| `feed_card_corner_radius_half` | 5dp | 小卡片圆角 |
| `common_img_corner_radius` | 5dp | 通用图片圆角 |
| `common_tabLayout_height` / `tabLayout_height` | 50dp | 频道条、顶栏高度 |
| `common_toolbar_height` | 56dp | 备用工具栏 |
| `common_toolbar_search_height` | 35dp | 顶栏搜索胶囊高度 |
| `common_toolbar_icon_height` | 16dp | 搜索图标 |
| `search_bar_content_height` / `search_bar_radius` | 40dp / 15dp | 搜索框（顶栏取 35dp 高 + 15dp 圆角） |
| 频道 Tab（`SlidingTabLayout` 属性） | 指示器宽 `13dp`、高 `3dp`、圆角 `1dp`、距底 `7dp`；tab 左右 padding `12dp`；选中缩放 `1.2`；起始 padding `5dp` | 分类页频道条 |
| `tabLayout_tab_indicator_width` / `tabLayout_tab_padding` | 15dp / 10dp | 备用 Material Tab |
| `bottom_navigation_height` | 50dp（`_comp` 58dp） | 4 tab 底栏 |
| `bottom_navigation_icon` | 31dp（图像含留白；可见图形约 24dp） | 底栏图标（本项目 24dp 矢量） |
| `bottom_navigation_margin_bottom_text` / `margin_top_active` | 5dp 文本距底 / 选中项上边距 0dp | 底栏 |
| `bottom_navigation_notification_*` | 16dp 高、圆角 8dp、`9sp`、红色 | 铃铛/底栏角标 |
| 登录输入框（`ShadowLayout`） | 高 50dp、圆角 8dp、底 `contentForeground`、左右 30dp；间距 12–16dp | 登录页 |
| 登录主按钮（`shadow_login`） | 高 50dp、圆角 8dp、底 `colorAccent`、文字 16sp 白 | 登录页 / 筛选确定 |
| `setting_item_height` / `_padding` / `_radius` | 48dp / 16dp / 10dp | 设置项（M5） |
| `bottom_dialog_corner_radius` | 15dp | 底部筛选面板顶部圆角 |
| 列表项图标/缩略图间 | 8dp（左侧图 `marginEnd=8dp`） | 列表 |
| 分节标题（`item_feed_title`） | 左右 16dp、上 16dp、下 10dp，16sp bold；「更多」12sp | 首页分节 |

## 4. 关键组件结构（来自布局 XML）

### 4.1 首页顶栏（`layout_search_home.xml` + `fragment_news.xml`）
- 高 `common_tabLayout_height=50dp`，白色底；toolbar paddingEnd 8dp（`layout_search_home.xml` 9.56 实测）。
- 左：品牌 Logo（50dp 宽，左右各 16dp 外边距）→ 本项目换成红色品牌字「申报助手」（18sp bold，不复制 IT之家 Logo）。
- 中：搜索胶囊 `ll_search`，高 35dp，paddingStart 10 / paddingEnd 15 / marginEnd 8，浅灰实底 #F5F5F5 + 全圆角 28dp（`material_search_bar_bg_light`），内含 16dp 搜索图标 + 12sp `desc_text` 提示（marginStart 8）。
- 右：消息容器 35dp×35dp，图标 22dp + 红色未读角标（高 14dp、`minWidth` 14dp、9sp 白字、圆角 7dp、marginEnd 1dp）。
- 下方频道条：`rl_tab` 高 50dp；`SlidingTabLayout`：`tl_indicator_color=colorPrimary(#D22222)`、`tl_indicator_height=3dp`、`tl_indicator_corner_radius=1dp`、`tl_indicator_width=13dp`、`tl_indicator_margin_bottom=7dp`、`tl_tab_padding=12dp`、`tl_tab_scale=1.2`、`tl_textBold=false`、左 padding 5dp；右侧 50dp 编辑按钮。

### 4.2 底栏（`activity_main.xml`，9.56 悬浮玻璃底栏）
- 9.56 实测：`ll_main_bottom` 内 `LiquidBottomTabsView` 包裹 `BottomNavigation`；`common_bottom_bar_height=56dp`、`glass_bottom_horizontal_margin=24dp`、`common_bottom_bar_height_with_shadow=61dp`。
- 本项目落地：悬浮胶囊底栏 56dp 高、左右 24dp 边距、28dp 圆角、半透明底 + 0.5dp 描边 + elevation 6dp；内部等宽 3 项（首页/分类/我的）。
- 4 个等宽项：图标（底栏 PT 里 `bottom_navigation_icon=31dp` 含留白，实际可见约 24dp）+ 文字（选中 11.5sp 红、未选 11sp 灰），文本距底 5dp。
- 未读/角标：16dp 高、圆角 8dp、9sp。
- 本项目按已确认方案：底栏 3 tab「首页 / 分类 / 我的」+ 顶栏搜索胶囊 + 顶栏铃铛（检索页由顶栏胶囊打开，不占底栏）；不复制 IT之家「发帖 FAB」「金币」等品牌功能。

### 4.3 列表项（`list_news_item_*_v8.xml`、`item_feed_article_text_view.xml`）
- 行内边距：左右 16dp、上下 8dp；底部 0.5dp 细线（`line`）。
- 标题：15sp `core_text`，行距 1.5dp / 1.05x，字距 0.05，最多 3 行。
- meta 行：`marginTop=5dp`，11sp `additional_text`；右侧计数字段（IT之家评论数；本项目换成相关度徽标）。
- 支持右图（110×87，圆角 4dp）/ 左图 / 三图（105×78）/ 大图（165dp 高）四种形态；本项目列表数据暂无图片字段，先落「纯文字」形态，版式预留给 M4/M7。
- 纯文字 feed 卡（`item_feed_article_text_view`）：左右 16dp、上下 8dp，15sp core_text，行距 1.5dp / 1.05x。

### 4.4 分节标题 / 更多（`item_feed_title.xml`）
- 左右 16dp、上 16dp、下 10dp；标题 16sp bold `core_text`；右侧「更多」12sp。
- 卡片：`feed_card_corner_radius=10dp`、`cardElevation=0dp`。

### 4.5 列表页容器（`fragment_news_list.xml`）
- `MySwipeRefreshLayout` + `MyRecyclerView`（`paddingBottom=60dp`、`clipToPadding=false`）；失败重试容器覆盖；居中加载圈（45dp）。

### 4.6 登录页（`activity_login.xml`）
- 白底；返回/切换登录方式栏 56dp；标题 23sp；说明 14sp `desc_text`。
- 顶栏 56dp：返回 35dp（marginStart 10）；标题 23sp `core_text`，顶栏下 20dp、marginStart 30dp；提示 14sp `desc_text`。
- 输入框（`ShadowLayout`）：高 50dp、白底圆角 8dp + 轻投影、15sp；本项目以 `bg_login_input` + elevation 2dp 实现；密码框右侧眼睛按钮 30dp、`marginEnd 10dp`。
- 主按钮：高 50dp、底 `#D22222`、16sp 白字、左右边距 30dp；加载态在按钮内叠转圈。底部说明 12sp `additional_text`。

### 4.7 详情页（`item_article_head.xml`，M4 参考）
- 顶部大图 150dp（可无）；标题 20sp bold `core_text`，上边距 16dp、左右 16dp。
- 作者行：头像 30dp；用户名 14sp `core_text`；时间 11sp `additional_text`；关注按钮 58×24dp 圆角 12dp、底 `#F2F3F4`。
- 正文由 WebView 本地模板承载（整页 WebView 模板，见 04 文档 §3.4），模板 CSS 令牌按本文第 1、2 节同步。

### 4.8 「我的」页（`fragment_me.xml`，M5 样式重做参考）
- 证据：`res/layout/fragment_me.xml` 解码见 `docs/evidence/ithome-fragment_me-layout-dump.txt`。
- 顶部用户卡：`paddingStart 16dp / paddingTop 20dp / paddingBottom 15dp`；65dp 圆形头像（`marginTop 25dp`）；右侧昵称 15sp `core_text`；昵称下方 11sp 胶囊标签（底 #F4F5F6、全圆角，对应 `shape_me_level_bg`）；右上贴右缘操作胶囊（底 #F4F5F6、仅左圆角 180dp、主色文字，对应 `shape_me_check_in_btn_bg`）。
- 4 列快捷入口：等宽；每列上下 padding 15dp；20dp 灰图标（tint≈#666666）+ 12sp `core_text`（marginTop 3dp）。本项目换成「我的收藏 / 浏览历史 / 个性化设置 / 修改密码」，选中态转主色红。
- 列表行：高 50dp；左 16dp + 20dp 灰图标 + 16dp 间距 + 14sp `core_text`；行内 0.5dp `line` 分隔线左缩进 56dp；分组之间全宽 0.5dp `line`；设置行右侧可放 Switch 或 14sp 数值文本。
- 主按钮：红色胶囊（#D22222、22dp 圆角）；本项目「保存设置 / 提交修改」采用。
- 本项目差异：不复制「签到 / 金币 / 会员 / IT号」等品牌入口；「管理控制台」做成右上贴边胶囊（仅管理员）；「退出登录」做成底部 50dp 列表行。

## 5. 资源落地映射（本项目）

- `app/src/main/res/values/colors.xml` + `values-night/colors.xml`：第 1 节「本项目资源」列。
- `app/src/main/res/values/dimens.xml`：第 3 节尺寸（保留 IT之家命名，便于对照）。
- `app/src/main/res/values/styles.xml`：`Widget.Xmsb.ListTitle`、`Widget.Xmsb.SectionTitle`、`Widget.Xmsb.BottomTab*` 等。
- `app/src/main/res/values/themes.xml` + `values-night/themes.xml`：`Base.Theme.Xmsb`（M3 DayNight，colorPrimary=#D22222，窗口底=window_background，状态栏/导航栏跟随底色）。
- 自绘控件：`ui/widget/ChannelTabBar.kt`（SlidingTabLayout 简化版，按 §4.1 参数绘制）、`ui/widget/FlowLayout.kt`（筛选胶囊换行）。
- 全应用样式对齐记录见 `docs/11-开工记录-IT之家全应用样式对齐.md`（顶栏/悬浮玻璃底栏/登录页/筛选栏/空错态/正文头部与描边标签等 9.56 实测）。
- 图标：只保留自绘/开源 Material 矢量图标（`res/drawable/ic_*.xml`），不使用 IT之家 PNG 资源、Logo、启动图与 news_rank 图片。
- 字体：系统默认。

## 6. 与旧口径的差异

| 项 | 旧（04 §3.5） | 新（本次） |
| --- | --- | --- |
| 主色 | insight-web `#1890FF` | IT之家 `#D22222` |
| 背景 | `#F5F5F5` 页底 + 白卡 | 白底（夜间 `#191919`）+ 8dp 灰条分节（`#F5F5F5` / night `#131313`） |
| 文字 | `#262626/#595959/#8C8C8C` | `#242424/#7F7F7F/#A1A5AB`（night `#D1D1D1/#8B8B8B/#515151`） |
| 顶栏 | Material Toolbar | 50dp 品牌字 + 35dp 搜索胶囊 + 22dp 铃铛（红色角标） |
| 底栏 | Material BottomNavigationView（默认 M3 药丸指示） | 50dp 等宽 3 项（首页/分类/我的；检索页改由顶栏胶囊打开），红色选中态、无药丸，白色底 + 0.5dp 顶线 |
| 分类页标签 | 未定 | 50dp 频道条：选中放大 1.2 + 红色、13×3dp 圆角 1dp 红色指示器（距底 7dp） |
| 列表卡片 | 圆角卡片 + 右缩略图 | IT之家 v8 列表：左右 16dp、上下 8dp、15sp 标题、11sp meta、0.5dp 细线；相关度徽标替代评论数位 |
