# IT之家 APK 静态侦察报告

- 日期：2026-12-26
- 样本：`E:\androidapp\base.apk.1`（51,487,180 B）
  - SHA-256：`44b47b93a8257910f99c8ef3365c5096b1d03ba333f684839363196db94a6d90`
  - MD5：`2a1e67ee409ed73ca67590a0a1d10086`
- 方法：纯离线静态解析（自写 AXML 解析器 + DEX 头解析器），未用 aapt / apktool / jadx
- 产物：`docs/evidence/`（解码 manifest、依赖版本表、APK 全量文件清单），解析脚本在 `tools/`

## 1. 基本信息

| 项 | 值 |
| --- | --- |
| 包名 | `com.ruanmei.ithome` |
| versionName / versionCode | 9.56 / 20009561 |
| minSdk / targetSdk / compileSdk | 21 / 35 / 36 |
| 构建工具链 | AGP 8.7.3 · Gradle 8.12 · Kotlin 2.1.0（jvmTarget 21） |
| 构建元数据 | `META-INF/version-control-info.textproto` revision `b951de3def03dbf347cd8cd5ac61236e0d19540a` |
| 加固 | **网易易盾**（Application 入口 `com.netease.nis.wrapper.MyApplication`） |
| 组件 | Activity 158（app 自有 `com.ruanmei.ithome.*` 120）· Service 27 · Provider 12 · activity-alias 2 |
| 权限 | 41 个 `<uses-permission>`（含 `QUERY_ALL_PACKAGES`、`REQUEST_INSTALL_PACKAGES`、定位、日历、`GET_TASKS` 等，比较"大而全"） |
| 多进程 | 默认 + `:channel` + `:pushservice` + `:uploadLogProcess` + `:widgetProvider` |
| 资源 | `res/` 4489 个文件，其中 layout 1052（`res/layout` 960） |
| assets | 286 个文件（NewsTemplate 146） |
| native | arm64-v8a 19 · armeabi-v7a 19 · armeabi 5 · x86 13 |
| 依赖版本文件 | `META-INF/*.version` 100 个 |

### 1.1 加固判定（关键）

- manifest 的 `<application android:name="com.netease.nis.wrapper.MyApplication">`；配套 native：`libnesec.so`、`libCPS.so`、`libnrb.so`、`assets/nedata.db`。
- 唯一的 `classes.dex`（58,026,764 B）实际只是壳：
  - `class_defs_size=30`、`type_ids_size=133`、`string_ids_size=766`
  - `data_size=45612`、`data_off=12012`、`map_off=57428` → 有效 dex 结构约 57 KB
  - 其余约 57.97 MB 为加密载荷（原业务 dex 藏在其中，运行时解密加载）
- 结论：**业务代码不能直接静态反编译**（apktool/jadx 只能看到 30 个壳类）。但 manifest / 资源 / assets / META-INF 依赖版本 / .so / 抓包都不受加固影响，框架级信息可以完整取得。

## 2. 技术栈（`META-INF/*.version` 直接证据）

| 领域 | 组件与版本 |
| --- | --- |
| UI | Jetpack Compose 1.7.6（ui / foundation / animation / runtime），Material3 1.3.1，Material 1.9.0，AppCompat 1.7.1，ViewBinding / DataBinding（AGP 8.7.3），RecyclerView 1.4.0，ViewPager2，SwipeRefreshLayout |
| 架构 | Lifecycle 2.8.3（viewmodel / runtime-compose / process / service），Activity 1.10.0（含 activity-compose），Fragment 1.6.1，SavedState |
| 数据 | Room 2.2.5（runtime），SQLite 2.1.0，WorkManager 2.7.1 |
| 协程 | kotlinx-coroutines 1.8.1 |
| 相机 | CameraX 1.5.3（camera2 / core / lifecycle / video / view） |
| 启动 | androidx.startup 1.2.0 + manifest meta-data `com.ruanmei.ithome.base.AppStartup`（自有启动框架） |
| 其他 | Media 1.7.0，MediaRouter 1.8.1，ExifInterface 1.4.2，ProfileInstaller，Tracing |

> 混合栈：1052 个 layout（传统 XML）与 Compose 并存，是"老页面 XML + 新功能 Compose"的渐进式改造结构。

### 2.1 三方 SDK（从 manifest / .so / assets 可见）

- 视频：`libijkplayer` / `libijkffmpeg` / `libijksdl` / `librtmp-jni`（B 站 ijkplayer 系）
- 崩溃：`libBugly` / `libBugly_Native`（腾讯 Bugly）
- 统计 / 推送：`libumeng-spy`、`libum-utunnel`（友盟，manifest 有 `UmengMessageProvider`）、`libpns-2.14.19`（阿里云移动推送 PNS 系）、华为 HMS Push、小米 MiPush、OPPO / vivo / 荣耀 / 魅族 push（manifest 有 `com.ruanmei.pushunion.*` 接收器）、`assets/hms*`、`grs_sdk*`
- 分享 / 登录：微博 SDK（`com.sina.weibo.sdk`）、QQ / 微信 / 钉钉（`assets/config.json` 里的 client_ids、`ddshare` Activity）、`assets/passportapi_*.json`（ithome / lapin / yaozhi / zhm 四套 passport 配置）
- 图片：`libavif_android.so`、`libimage_processing_util_jni.so`；WebView meta 里声明 `rm-enable-webp-support / heic / avif`
- 图片选择：`com.luck.picture.lib`（PictureSelector）
- 工具：`com.blankj.utilcode`（AndroidUtilCode）、XPopup（`_xpopup_*` 布局）、Joda-Time（`org/joda/time` 时区数据 467 个文件放在 APK 根 `org/`）
- 其他：`org.chickenhook.restrictionbypass.BypassProvider`（绕过 Android 12 exported 限制的第三方库）、`libosmss3rd*`（厂商待确认）

## 3. 功能地图（manifest 组件视角）

- 入口：`com.ruanmei.ithome.ui.MainActivity`（MAIN / LAUNCHER；`com.ruanmei.ithome.core.Rect` 与 `com.ruanmei.ithome.core.Round` 两个 alias 为 disabled 状态）
- 底部 tab（`assets/json/bottom_nav_items.json`）：资讯(news) / 好物(lapin) / 圈子(quan) / 发现(find) / 我(me)
- 页面（120 个 app 自有 Activity，按域归类抽样）：
  - 资讯流 / 栏目：MainActivity、CommonContentListActivity、NewsTagPageActivity、NewsTopicActivity、NewsCalendarActivity、NewsListSettingActivity、OfflineDownloadActivity、FindActivity
  - 详情 / 阅读：NewsInfoV8Activity、NewsVideoActivity、AudioDetailActivity、LiveActivity、HDRLiveActivity、QuanDetailV8Activity、AIChatDetailActivity、ChatConversationActivity、CommentListV8Activity、CommentManageActivity
  - 图片：ImagesViewerActivity、NewsPicGalleryActivity、PictureActivity
  - 好物：LapinActivity、LapinInfoActivity、LapinProductListActivity、LapinWebBrowserActivity
  - 互动 / 创作：ContributePostNewActivity、DraftsPostActivity、EventAddModifyNewActivity、CheckInActivity、CommentForumActivity、MyFollowActivity、FollowedFansActivity
  - 账户 / 会员 / 金币：AccountSecurityActivity、GoldMallActivity、GoldTaskH5Activity、IncomeExpenditureActivity、MyLevelH5Activity
  - 设置：AdvanceSettingsActivity、DisplaySettingsActivity、NightModeSettingsActivity、FontSettingActivity、CustomFontActivity、FontTransferActivity、PrivacySettingActivity、PushSettingsActivity、MessageSetActivity、AboutActivity
  - 工具 / 其他：QRActivity、NetworkDiagnoseActivity、DeviceInfoActivity、DeviceTailActivity、ChameleonActivity（换肤）、JustATestPage
- Widget：`ui.appwidget.newslist / newsrank / newsevent` 各 Large/Medium/Small 3 档，共 9 个 `AppWidgetProvider`，跑在 `:widgetProvider` 进程（配合 `res/xml/app_widget_*.xml`）
- 深链：`ithome://`（host=*，如 `ithome://news?id=684010&type=news`、`ithome://newstag?id=49464`）；`http/https` 的 `www / m / wap / quan.ithome.com`；另有 `tbopen`、`agoo`、`tencent1101114500` 等三方 scheme；`shortcuts.xml` 提供 launcher 快捷方式
- 网络配置：`res/xml/network_security_config.xml` 只有 `<base-config cleartextTrafficPermitted=true>` + system 信任锚（**允许明文，未做 pinning**）
- 权限：`QUERY_ALL_PACKAGES`、`REQUEST_INSTALL_PACKAGES`、`READ/WRITE_CALENDAR`、定位、相机、`GET_TASKS` 等 —— 合规压力大，**不要照搬**

## 4. 混合渲染 / WebView 模板框架（最值得学的部分）

`assets/` 下的模板目录：

| 模板 | 文件数 | 用途推断 |
| --- | --- | --- |
| `NewsTemplate/` | 146 | 资讯正文详情主模板：`index.html` + `js/main.js`(93KB) + `js/components/*` + `js/injections/*` + `css/` + `imgs/` + `poster/` + `doodle/` |
| `NewsDetail/` | 9 | 正文片段模板（title / content / authorNormal / authorITAccount / authorRm / grade / reward / zebian / index） |
| `EventDetail/` | 1 | 活动详情 |
| `LinkCard/` | 6 | 链接卡片（news / post / topic / user / live / lapin 分类型 `template_*.html`） |
| `VideoParser/` | 1 | 视频解析 |
| `font-transfer/` | 9 | 字体相关 H5 |

关键机制（读 JS 源码可得）：

1. **入口**：WebView 载入 `assets/NewsTemplate/index.html`；`<head>` 用一组 `<meta name="rm-*">` 声明 WebView 能力/行为：
   `rm-auto-cache-image-files`、`rm-enable-webp-support`、`rm-enable-heic-support`、`rm-enable-avif-support`、`rm-can-rend-webp/heic/avif`、`rm-enable-img-host-whitelist`、`rm-enable-request-host-whitelist`、`rm-redirect-path-biliPlayer/wbPlayer`、`rm-js-fun-for-iframeVideoBridge` …
   → **"meta 声明 + 宿主读取"的配置协议**
2. **JS 侧桥**：`window.rm`；`rm.getEnv()`、`rm.sendMessage(data, callback)`、`rm.registerProxy(proxyObj)`。
   `jssdkProxy.js` 注册的代理方法：`setListWebviewHeight`、`getThemeColor`、`parseVideo`、`getNightMode`、`_sdk_init_ready`，其余透传 `rm.sendMessage(data, callback)` 给宿主原生；还支持 `rm.registerProxy("iframeCustomProxy", …)` 做 iframe 自定义代理。
3. **双向**：JS → 宿主 `rm.sendMessage({name: ...})`；宿主 → JS 通过回调 `callback(...)` / 类名切换。
4. **主题 / 夜间**：`document.body.classList` 挂 `night` / `amoled`；主色 `window._themeColor`（默认 `#d22222` 资讯红）→ `getCardBackgroundColors()` 推导卡片色 —— 一套 CSS class/变量换肤机制。
5. **视频**：`parseVideo(url)` → 宿主解析出直链；注入 `videoPlayer.min.js`、`videoPlayerWrapper.js`、`biliPlayer.html`、`wbPlayer.html`、`iframeVideoBridge.js`、`douyinLive.html`、`signalr.min.js`（直播）
6. **富文本组件**：`quoteCommentHelper.js`(54KB)、`linkHelper.js`、`vote.js`、`reward.js`、`followBtn.js`、`table.js`、`imgSupportChecker.js`、`thunderNewsHelper.js`（快讯）、`audioPlayer.js`、`aiMark.js`、`highlight.min.js`、`markdown-it.min.js`
7. **加密资产**：`assets/jslib.js`（60KB 纯 hex 字符串 = 加密/编码脚本）、`assets/cloud_config_default_1.xml`、`assets/cloud_config_134_encrypt.xml`（云端配置加密下发）

## 5. 配置化数据与 API 线索

### 5.1 频道配置 `assets/NewsColumn.xml`（`v="38"`，38 个频道）

```xml
<cg n="最新" id="101" s="1" lu="https://api.ithome.com/json/newslist/news" su="https://api.ithome.com/json/slide/index"/>
<cg n="热榜" id="102" s="1" lu="https://api.ithome.com/json/newslist/rank"  su="" tp="hotnews"/>
<cg n="精读" id="159" s="1" lu="https://api.ithome.com/json/newslist/jingdu" su=""/>
<cg n="原创" id="158" s="1" lu="https://api.ithome.com/json/newslist/original" su=""/>
<cg n="评测" id="105" s="1" lu="https://api.ithome.com/json/newslist/labs" su=""/> ...
```

→ 频道 = 一张配置表（id、名称、排序、列表 URL、轮播 URL），本地默认 + 云端可改。

### 5.2 新接口 `assets/json/news_column.json`（`napi.ithome.com`）

- 顶部菜单：`关注`(167) → `https://napi.ithome.com/api/topmenu/getfeeds?topmenuid=167`；`最新`(101) → `https://napi.ithome.com/api/news/index` …
- 搜索 `search_config_list.json`：文章 `https://napi.ithome.com/api/search/getithomenewssearchinfo`、好物 `https://s.lapin365.com/callback/getlapinsearchinfo`、帖子 `https://qapi.ithome.com/api/search/getquancontentsearchinfo`、话题、用户、IT号
- 说明 App **两代 API 域并存**：老 `api.ithome.com/json/*`（静态 JSON）与新 `napi.ithome.com/api/*`（动态接口）。

### 5.3 Feed 数据协议样例（`assets/json/feed_card_list.json` / `feed_full_list.json`）

```json
{"success": true, "data": {"pageStamp": "2023/12/14 11:17:57", "leftCount": 0, "pageType": 1,
  "list": [{"feedType": 10000, "feedContent": {
     "title": "...", "author": "渊博（实习）", "sourceName": "IT之家",
     "link": "ithome://news?id=684010&type=news",
     "shareUrl": "https://www.ithome.com/0/684/010.htm",
     "shareContent": "...",
     "tags": [{"id": 49464, "keyword": "B站", "link": "ithome://newstag?id=49464"}],
     "content": "<p data-vmark=\"94d6\">...HTML 正文..."}}]}}
```

→ 字段：`feedType`（卡片类型，多态）+ `feedContent`（标题 / 作者 / 来源 / 链接 / 分享 / 标签 / HTML 正文）；分页用 `pageStamp` + `leftCount`。

### 5.4 其他资产线索

- `assets/json/`：`app_info_data.json`、`appwidget_news_column.json`、`quan_column.json`、`search_config_list.json`、`find_tools_data.json`、`lapin_detail.json`、`passportapi.json`、`device_tail.json`
- `res/xml/`：`shortcuts.xml`、`app_widget_*.xml`（9 个）、`provider_paths.xml`、`main_split_config*.xml`、`nav_states.xml`、`wbsdk_filepaths.xml` 等
- `assets/NewsColumn.xml`、`assets/NewsColumnTest.xml`

## 6. 证据索引

- `docs/evidence/AndroidManifest.decoded.txt` — 解码后的完整 manifest（1402 行）
- `docs/evidence/deps-versions.txt` — META-INF 下 100 个依赖版本（name = version）
- `docs/evidence/apk-listing.txt` — APK 全量文件清单（5480 条）
- `tools/axml_dump.py` — 自写二进制 AXML（AndroidManifest / res/xml）解析器
- `tools/dex_stats.py` — DEX 头 + 类描述符统计器
