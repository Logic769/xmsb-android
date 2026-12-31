# Android 接口契约（M0 冻结版，2026-12-30 价值分 v2 更新）

- 冻结日期：2026-12-27；最近更新：2026-12-30（文章价值分 v2 / value_band 服务端筛选 / 分类价值排序）
- 来源：`E:\news-insight\app\main.py` · `wire.py` · `db.py` · `accounts.py` · `auth.py`；调用方对照 `E:\insight-web\src\api\*.ts`
- Base URL：`<host>/insight/api/`（Nginx `/insight/api/` → `news-insight:8020/`，前缀被剥）
  - 默认联调：`http://10.0.2.2:9443/insight/api/`（V2 web 9443）
  - Retrofit 相对路径形如 `v1/auth/login`（不带前导 `/`）
- 客户端：`Authorization: Bearer <token>`（登录后）；`X-API-Key` 只用于服务端间，**不进客户端**

## 1. 信封与业务码

- 成功：`{"code":0,"msg":"ok","data":…,"meta":{…}}`（`meta` 可选）
- 失败：`{"code":<5 位>,"msg":"…","data":null,"details":…}`；HTTP 状态保留（401/403/404/409/422/429/5xx）
- `/health`、`/docs`、`/redoc`、`/openapi.json` 不走信封

| code | 含义 | 客户端动作 |
| --- | --- | --- |
| 0 | 成功 | — |
| 40001 | 通用 400 | 提示 msg |
| 40101 | 未登录 / 会话过期 | 清会话 → LoginActivity |
| 40301 | 无权限 | 提示 / 403 页 |
| 40400 | 资源不存在 | 空态 |
| 40401 | 文章不存在 | 提示并返回 |
| 40402 | 清单不存在 | 无清单态 |
| 40501 | 方法不允许 | 提示 |
| 40801 / 50401 | 超时 | 重试提示 |
| 40901 | 冲突（锁 / 重复） | 提示 |
| 40902 | 清单不适用（非 project_application） | 隐藏/禁用清单 |
| 42201 | 参数校验失败（带 details） | 展示字段错误 |
| 42301 | 账号锁定（已定义、当前登录不返回） | 倒计时提示 |
| 42901 | 请求 / 登录 / 作业过多 | 稍后重试 |
| 50001 / 50201 / 50301 | 内部错误 / 上游不可用 / 库忙 | 稍后重试（503 带 Retry-After） |

> 解析规则：`code == 0 && data != null` 成功；HTTP 4xx/5xx 的错误响应体同样是信封，优先取信封里的 `code/msg`。
>
> **WP9 契约 v2 additive（2026-12-31.2）**：错误响应在保留上述顶层 `{code,msg,data,details?}` 的同时增加 `error:{code,status,message,details?,retryable,retry_after_seconds?,retry_after_at?}`；客户端消息优先级 `顶层 msg > error.message > detail > HTTP 状态兜底`，等待秒数优先响应头 `Retry-After`（其次 body），`error.retryable=false` 时即使 503/5xx 也不得自动重试（含 GET）。客户端按 `recovery_class` 映射用户动作：`reauth(401)/permission(403)/not_found(404)/conflict(409)/validation(400,422)/retry_wait(429,503,504 且 retryable=true 且有等待时间)/retry_later(其余 5xx/网络/超时或 retryable=false)/none(2xx)`。页面只展示 user-safe 文案，不透出 traceback/SQL/provider/内部 URL。旧形状（仅顶层、仅 error 对象、仅 FastAPI detail）继续兼容。

## 2. 鉴权与用户

| 方法 | 路径 | 参数 | 返回 `data` |
| --- | --- | --- | --- |
| POST | `v1/auth/login` | `{username, password}` | `{token, expires_at, user}` |
| GET | `v1/auth/me` | — | `user` |
| POST | `v1/auth/logout` | — | `{logged_out:true}` |
| POST | `v1/auth/password` | `{current_password, new_password}` | `{changed:true}` |
| PATCH | `v1/me/profile` | `{display_name?, department?}` | `user` |

- `user`：`id, username, display_name, department, role("admin"|"user"), status, must_change_password, last_login_at, created_at, updated_at, is_admin`
- 会话 TTL：`INSIGHT_SESSION_TTL_DAYS` 默认 **7 天**，无 refresh；过期 → 40101
- 登录失败：401 统一 `用户名或密码错误`；连续 5 次失败锁 15 分钟；同 IP 限速 → 429
- `must_change_password=true`：只放行 `v1/auth/me`、`v1/auth/password`、`v1/auth/logout`，其余 403
- 新密码规则：≥8 位，含大写、小写、数字、特殊字符

## 3. 安卓用到的端点

| 域 | 方法与路径 | 关键参数 | 返回要点 |
| --- | --- | --- | --- |
| 收藏 | GET `v1/me/favorites` | `limit(≤200,50), offset` | 列表 `{article_id, favorited_at, title, source, url, published_at, published_at_utc, category, category_confidence, content_length}` + `meta{total,…}` |
| 收藏 | POST `v1/me/favorites` | `{article_id}` | `{article_id, favorite:true}` |
| 收藏 | DELETE `v1/me/favorites/{article_id}` | — | `{article_id, favorite:false, removed}`；仅 `removed===true` 才扣减 |
| 收藏 | POST `v1/me/favorites/batch-delete` | `{article_ids:[...]}`（1..100，按首次出现去重），头 `Idempotency-Key` | `{requested_count,unique_count,removed_count,not_removed_count,failed_count,favorite_total,idempotent_replay,results[{article_id,status,removed,removed_count,code,retryable}]}`；单事务整批回滚；404/405 灰度回退逐条 DELETE |
| 历史 | GET `v1/me/history` | `limit, offset` | 同收藏项 + `viewed_at` |
| 历史 | POST `v1/me/history` / DELETE `v1/me/history` | `{article_id}` / — | 详情 GET 已自动记历史；DELETE 清空 |
| 偏好 | GET / PUT `v1/me/preferences` | PUT `{industries[]≤20, push_enabled, digest_time "HH:MM"}` | `{user_id, industries, push_enabled, digest_time, updated_at}` |
| 文章列表 | GET `v1/articles` | `category*/industry*/source*`（多值）、`tag`、`published_from/to`、`value_band(high\|medium\|low)`、`min_relevance(0-1，兼容旧客户端，作用当前激活价值分)`、`sort`、`limit(1-200,20)`、`offset` | 列表项 + `meta{total,limit,offset,sort,undated_excluded}` |
| 文章详情 | GET `v1/articles/{id}` | — | 详情（见 §4）；登录会自动记浏览历史并带 `is_favorite` |
| 清单 | GET `v1/articles/{id}/checklist` | — | 清单；404 → 无（40402） |
| 清单 | POST `v1/articles/{id}/checklist` | `{force?:bool}`（管理员/operator 可 force） | 清单；40901 锁、40902 不适用 |
| 搜索 | GET `v1/search` | `q`（必填 1–100）、`per_category(1-100,20)`、`category*/industry*/source*`、`published_from/to`、`value_band(high\|medium\|low)`、`min_relevance`（兼容）、`sort(relevance|published_desc|published_asc)`、`include_body` | `{query, matched_tags, terms, sort, groups[{category,count,items}], total, truncated, undated_excluded}`；`meta.search_history_id`；类内排序仍由查询相关度 `item.relevance.score` 决定 |
| 词表 | GET `v1/categories` · `v1/industries` · `v1/sources` · `v1/tags` | — | 分类 / 行业 / 来源 / 标签（列表；来源空值 `__unlabeled__`） |
| Schema | GET `v1/schemas` | — | `[{schema_id, name, category, trigger_tags, fields[]}]`（渲染关键信息字段名） |
| 首页 | GET `v1/recommendations` | `limit(1-50,10)` | 列表项 + `meta{total,limit,personalized}` |
| 首页 | GET `v1/todos` | `limit(1-50,5)` | `[{article_id, deadline_raw, title, source, url, published_at, category, category_confidence, deadline, days_left}]` |
| 通知 | GET `v1/notifications` | `limit(1-100,20), unread_only` | `[{id, article_id, kind, title, message, created_at, read, url, source, category, published_at}]` + `meta{total, unread}` |
| 通知 | POST `v1/notifications/{id}/read` · `v1/notifications/read-all` | — | 已读项 / `{updated, unread:0}` |
| 管理 | GET `v1/admin/users` · POST · PATCH `v1/admin/users/{id}` · POST `…/{id}/reset-password` | `q, role, status, limit, offset`… | 账号列表 / 临时密码只返回一次 |
| 管理 | GET/POST/PATCH/DELETE `v1/admin/sites…` | XPath 字段（`name, list_url, category, region, timezone, enabled, render, item_xpath, title_xpath, url_xpath, date_xpath`） | 站点 CRUD（代理 crawler） |
| 管理 | GET `v1/admin/stats` | `days(1-90,7)` | `{totals{articles,sources,users,active_users}, daily[], categories[], jobs{}, success_rate}` |
| 管理 | GET `v1/admin/operation-logs` | `action, username, date_from, date_to, limit, offset` | 日志行 `{id, user_id, username, action, target, detail, ip, created_at}` |

## 4. 关键数据模型

**列表项（`v1/articles` 项、`v1/recommendations` 项）**

`article_id, source, url, title, published_at, published_at_utc, content_length, category, category_confidence, category_engine, industry, industry_confidence, industry_engine, relevance_score, relevance_engine, relevance_reason, value_score, value_band, category_fit, score_version, tag_engine, extract_engine, analyzed_at, tags[{tag, confidence, engine}], relevance, profile_reason`

> 价值分 v2 激活（`VALUE_SCORE_ACTIVE=v2`）时：`relevance_score` 在响应中兼容映射为 `value_score`，`relevance_reason` 映射为价值理由；`score_version=value-v2`。回滚 legacy 时 `value_score/value_band/category_fit` 为 `null`、`score_version=legacy-v1`，客户端回退旧 `relevance_score`。
>
> `include_highlights=true` 且（v2 下 `value_band=high`，legacy 下 `relevance_score ≥ 0.8`）时可能附带 `highlights[{key, label, value}]`（≤6）；列表**不含**正文。

**文章详情（`v1/articles/{id}`）**

- 列表字段 + `body`（纯文本，可 null）+ `body_html`（服务端白名单清洗，可 null，仅详情返回）+ `is_favorite` + `tags[{tag, confidence, evidence, engine}]`
- `extractions`：`{schema_id: {field: {value, raw_text, confidence, verified}}}`；`value` 为解析后的 JSON（string/array/null）
- **无 `summary`**：网页「AI 要素摘要」= `relevance_reason`（v2 下优先 `value_band=high`，legacy 下按 `relevance_score ≥ 0.8` 展示）
- 价值分 v2 详情额外返回 `value_dimensions`（六维 0–100 分与权重结果）和 `value_evidence`（LLM 原文证据/门槛/嵌入辅助/分类贴合分项）；列表不返回这两个大对象
- `deadline` 不在顶层：申报截止在 `extractions.project_application.deadline.value`（`YYYY-MM-DD`）与 `deadline_raw`；`/v1/todos` 才平铺 `deadline / days_left`

**5 个 schema 的字段**（`GET v1/schemas`）

- `project_application`(10)：program_name, issuing_authority, eligible_applicants, materials[], deadline, deadline_raw, funding_amount, focus_areas[], application_channel, contact
- `industry_policy`(9)：policy_name, issuing_authority, document_number, policy_type, effective_date, validity_period, applicable_scope, key_measures[], target_industries[]
- `talent_application`(11)：talent_program_name, issuing_authority, talent_targets, talent_eligibility, benefits, funding_amount, deadline, deadline_raw, materials[], application_channel, contact
- `enterprise_certification`(12)：certification_name, issuing_authority, certification_level, eligible_entities, certification_conditions, materials[], deadline, deadline_raw, validity_period, review_requirement, benefits, application_channel
- `funding_subsidy`(12)：subsidy_name, issuing_authority, funding_type, funding_amount, funding_standard, eligible_entities, subsidy_conditions, deadline, deadline_raw, materials[], application_channel, contact

**清单（checklist）**：`{article_id, title, url, engine("llm"|"rules"), generated_at, items[{text, basis("excerpt"|"suggested"), source_text, verified}]}`，最多 20 项；**无 status/due**；仅 `category=project_application` 可生成（否则 40902）

**待办（`v1/todos`）**：`{article_id, deadline_raw, title, source, url, published_at, category, category_confidence, deadline, days_left}`

**通知（`v1/notifications`）**：`{id, article_id, kind, title, message, created_at, read, url, source, category, published_at}`；`read` 按当前用户（`notification_reads`）

## 5. 约定与坑

- 分页只有 `limit / offset`（**无 page**）；多值参数可重复 key 或逗号分隔
- `v1/articles` 的 `sort` 白名单：`published_desc`（默认）/ `published_asc` / `confidence_desc` / `confidence_asc` / `value_score_desc` / `value_score_asc` / `relevance_score_desc` / `relevance_score_asc` / `relevance_desc` / `relevance_asc`（**`updated_desc` 不支持，会 422**）
- 价值分 v2 下客户端分类排序使用 `value_score_*`；“仅高价值”客户端发送 `value_band=high`，不再发送 `min_relevance`。旧 `relevance_score_*` 在 v2 激活时映射到价值分排序；`relevance_desc/asc` 仍为旧个性化混合分。
- 搜索接口的 `relevance_score` 为文章价值分，`relevance.score` 才是本次查询匹配分（用于类内排序）；客户端搜索卡片显示价值徽标，不显示查询匹配百分比。
- 搜索 `sort`：`relevance`（默认）/ `published_desc` / `published_asc`
- 日期过滤按墙钟日（`published_from/to` 为日期字符串）；排序按 `published_at_utc`
- 40101 / 403 的判定照 §1；`must_change_password` 拦截见 §2
- 列表接口无正文；详情才有 `body`/`body_html`
- 登录失败与锁定都返回同一个 401；连续 5 次失败后 15 分钟锁定（前端倒计时）
- `X-API-Key` 不具备用户身份（`/v1/me/*`、`/v1/auth/me` 只认会话）

## 6. WP9 契约 v2 增量（2026-12-31.2）

- **共享 fixture**：权威目录 `E:\news\docs\implementation-reports\wp9-contract-v2`；Android 测试镜像 `app/src/test/resources/contract-v2`（逐字节一致，JVM 测试先校验 `manifest.sha256`，再以 `expectations.json` 为单一事实来源）。授权 manifest SHA-256：`5ec14584d5baacee8d6f4d58922197c2eeee1eb74628003fd927e03a3963477c`。
- **错误恢复**：Android 侧 `parseApiError` 解析顶层/嵌套 `error`/`retry_after_seconds`/`retry_after_at`/响应头，`classifyRecovery`/`recoveryClassOf` 输出冻结分类；`UiCopy.userSafeMessage` 过滤内部细节。
- **分页 meta**：列表返回 `total,count,limit,offset,has_more,total_scope(exact|lower_bound),as_of?`（`/v1/articles`、`/v1/me/favorites`、`/v1/me/history` 及分类浏览模式统一消费）。仅显式 `exact` 可显示“共 N 条”；`lower_bound`、未知口径、旧 `candidate` 别名以及旧服务缺失 `total_scope` 均按保守口径显示“至少 N 条 / 至少 N 条（总数未确认）”，不宣称精确总数；`lower_bound`/缺失 + `has_more=true` 至少允许多翻一页且已显示页不因下界 total 收缩。搜索 `data` 增加 `semantic_status,fallback_reason,fallback_message,embedding_coverage,semantic_candidates_truncated,semantic.*,retrieval`；回退是可用结果、索引更新中/补集项须明示。
- **收藏批量删除**：优先 `POST /v1/me/favorites/batch-delete`（每块 ≤100、每块独立 `Idempotency-Key`，同块 503 重试复用同 key；409 `idempotency_key_conflict` 不自动重试且不扣减；200 仅 `results[].removed===true` 本地移除并计为已删，用 `data.favorite_total` 覆盖总数；`already_absent` 不计本次删除、`invalid` 逐项提示、`failed` 仅 retryable 可重试；results 缺失不猜测成功）。端点未部署（404/405）回退逐条 DELETE，仍只按 `removed===true` 扣减并刷新对账。
- **作业**：`JobInfo` 增加 additive `recovery`（state/paused/reason_code/next_action/resume_available/auto_resume*）与 `idempotent_replay`，`analysis_run_id` 兼容数字/字符串。客户端 `deriveJobViewState` 按冻结优先级派生 `cancelled/failed/partial/degraded/succeeded/paused/queued/running/unknown`；paused 不写入旧 `status`，冷却已过需手动恢复时不得显示虚假自动倒计时；停止轮询绝不生成 `cancelled`。**手动恢复**：仅当 view_state=paused 且 `recovery.next_action=manual_resume` 或 `resume_available=true` 时显示“恢复作业”按钮，调用 `POST /v1/jobs/{id}/resume`，在途防重复；403 提示联系管理员、409 提示不可恢复并刷新对账、401/404/其他错误 user-safe 提示且不伪造状态；成功后以返回 JobInfo 继续轮询。Jobs 页错误/原因经 user-safe 过滤（不透出 raw `error_category`/provider/SQL/堆栈）。`changeFingerprint` 包含 recovery 关键字段。
- **历史单写**：`GET /v1/articles/{article_id}` 为已登录用户历史唯一正常写者；`POST /v1/me/history` 仅兼容/显式回补；Android `ArticleViewModel` 不再额外 POST。
- **写请求幂等**：`Idempotency-Key` 按 `(actor, method, route template, key)` 作用，同 key 同 body 重放原响应/同 job_id，不同 body 409 `idempotency_key_conflict`；写请求默认不自动重试，超时/503 不确定时复用同 key，新动作换新 key。
