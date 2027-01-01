#!/usr/bin/env python3
"""Synthetic mock server for Android instrumentation tests (stdlib only).

Listens on loopback 127.0.0.1:18080 only. Override the port with `XMSB_MOCK_PORT`
when needed (then also update `adb reverse` and `-Pxmsb.apiBaseUrl`).

For CI or a local emulator run:
    python3 tools/android_mock_server.py
    adb reverse tcp:18080 tcp:18080
    ./gradlew :app:connectedDebugAndroidTest \
      "-Pxmsb.apiBaseUrl=http://127.0.0.1:18080/insight/api/"

All credentials, tokens, articles and notifications below are synthetic fixtures for
the acceptance tests. The server never contacts production, a real LLM, or the
network; no request bodies, credentials, tokens or article data are logged.
"""
from __future__ import annotations

import json
import os
import socket
import threading
import time
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

HOST = '127.0.0.1'
DEFAULT_PORT = 18080
PREFIX = '/insight/api'


def _port_from_env() -> int:
    raw = os.environ.get('XMSB_MOCK_PORT', str(DEFAULT_PORT)).strip()
    try:
        port = int(raw)
    except ValueError as exc:
        raise SystemExit(f'Invalid XMSB_MOCK_PORT value: {raw!r}') from exc
    if not 1 <= port <= 65535:
        raise SystemExit(f'XMSB_MOCK_PORT out of range (1-65535): {port}')
    return port


PORT = _port_from_env()

USERS = {
    'admin': {
        'id': 1, 'username': 'admin', 'display_name': '验收管理员', 'department': '信息中心',
        'role': 'admin', 'status': 'active', 'must_change_password': False,
        'last_login_at': '2026-12-30T01:00:00Z', 'created_at': '2026-01-01T00:00:00Z',
        'updated_at': '2026-12-30T01:00:00Z', 'is_admin': True,
    },
    'editor': {
        'id': 7, 'username': 'editor', 'display_name': '验收用户', 'department': '综合处',
        'role': 'user', 'status': 'active', 'must_change_password': False,
        'last_login_at': '2026-12-30T02:00:00Z', 'created_at': '2026-02-01T00:00:00Z',
        'updated_at': '2026-12-30T02:00:00Z', 'is_admin': False,
    },
}
CREDENTIALS = {'admin': 'admin12345', 'editor': 'editor12345'}
TOKENS = {'wp11-admin-token': 'admin', 'wp11-editor-token': 'editor', 'wp11-logout-token': 'editor'}

CATEGORIES = [
    {'id': 'project_application', 'name': '项目申报', 'description': '项目申报类公告', 'keywords': ['申报'], 'tags': ['apply'], 'article_count': 5},
    {'id': 'industry_policy', 'name': '行业政策', 'description': '行业政策', 'keywords': ['政策'], 'tags': ['policy'], 'article_count': 2},
    {'id': 'talent_application', 'name': '人才申报', 'description': '人才申报', 'keywords': ['人才'], 'tags': [], 'article_count': 1},
    {'id': 'enterprise_certification', 'name': '企业资质申报', 'description': '企业资质申报', 'keywords': ['资质'], 'tags': [], 'article_count': 1},
    {'id': 'funding_subsidy', 'name': '资金补贴', 'description': '资金补贴', 'keywords': ['补贴'], 'tags': [], 'article_count': 2},
    {'id': 'other', 'name': '其他', 'description': '其他', 'keywords': [], 'tags': [], 'article_count': 1},
]
SOURCES = [
    {'source': 'prov-sci-tech', 'source_filter': 'prov-sci-tech', 'count': 5, 'avg_confidence': 0.9, 'latest_published_at': '2026-12-30T01:00:00Z'},
    {'source': 'city-sme', 'source_filter': 'city-sme', 'count': 4, 'avg_confidence': 0.85, 'latest_published_at': '2026-12-29T01:00:00Z'},
    {'source': 'dev-reform', 'source_filter': 'dev-reform', 'count': 3, 'avg_confidence': 0.8, 'latest_published_at': '2026-12-28T01:00:00Z'},
]
INDUSTRIES = [
    {'id': 'next_gen_it', 'name': '新一代信息技术', 'description': '新一代信息技术产业', 'article_count': 5},
    {'id': 'new_energy', 'name': '新能源', 'description': '新能源产业', 'article_count': 4},
    {'id': 'advanced_mfg', 'name': '高端装备制造', 'description': '高端装备制造产业', 'article_count': 3},
]
TAGS = [
    {'id': 'policy_release', 'name': '政策发布', 'group': '政策', 'keywords': ['政策'], 'article_count': 8},
    {'id': 'apply_deadline', 'name': '申报截止', 'group': '申报', 'keywords': ['截止'], 'article_count': 4},
]
SCHEMAS = [
    {'schema_id': 'project_application', 'name': '项目申报', 'category': 'project_application', 'trigger_tags': ['apply'],
     'fields': ['program_name', 'issuing_authority', 'eligible_applicants', 'materials', 'deadline', 'deadline_raw', 'funding_amount', 'focus_areas', 'application_channel', 'contact']},
    {'schema_id': 'industry_policy', 'name': '行业政策', 'category': 'industry_policy', 'trigger_tags': ['policy'],
     'fields': ['policy_name', 'issuing_authority', 'document_number', 'policy_type', 'effective_date', 'validity_period', 'applicable_scope', 'key_measures', 'target_industries']},
]

CATS = ['project_application', 'project_application', 'industry_policy', 'project_application', 'funding_subsidy', 'talent_application', 'project_application', 'industry_policy', 'enterprise_certification', 'funding_subsidy', 'project_application', 'other']
TITLES = [
    '2026 年度重点研发计划项目申报通知', '2026 年制造业高质量发展专项资金申报指南',
    '关于促进中小企业数字化转型的若干政策', '省级企业技术中心认定申报通知',
    '2026 年工业节能降碳专项补贴申报', '高层次人才创新创业项目申报公告',
    '2026 年首台套重大技术装备申报通知', '新能源产业高质量发展行动计划',
    '专精特新中小企业认定申报通知', '2026 年设备更新贷款贴息申报',
    '2026 年科技型中小企业创新项目申报', '其他类公告示例',
]

def make_article(idx: int) -> dict:
    cat = CATS[idx]
    score = [0.92, 0.86, 0.58, 0.81, 0.72, 0.66, 0.88, 0.55, 0.63, 0.78, 0.84, 0.41][idx]
    band = 'high' if score >= 0.8 else ('medium' if score >= 0.6 else 'low')
    source = SOURCES[idx % len(SOURCES)]['source']
    industry = INDUSTRIES[idx % len(INDUSTRIES)]['id']
    day = 30 - idx
    return {
        'article_id': f'art-{idx + 1:03d}',
        'source': source,
        'url': f'https://example.invalid/articles/art-{idx + 1:03d}',
        'title': TITLES[idx],
        'published_at': f'2026-12-{day:02d} 09:00:00',
        'published_at_utc': f'2026-12-{day:02d}T01:00:00Z',
        'content_length': 900 + idx * 37,
        'category': cat,
        'category_confidence': 0.92,
        'category_engine': 'rules',
        'industry': industry,
        'industry_confidence': 0.8,
        'industry_engine': 'rules',
        'tag_engine': 'rules',
        'extract_engine': 'rules',
        'relevance_score': score,
        'relevance_engine': 'value-v2',
        'relevance_reason': '高价值：申报截止临近且资金额度明确' if band == 'high' else '一般关注价值',
        'value_score': score,
        'value_band': band,
        'category_fit': 0.9,
        'score_version': 'value-v2',
        'analyzed_at': '2026-12-30T02:00:00Z',
        'tags': [{'tag': 'policy_release' if cat == 'industry_policy' else 'apply_deadline', 'confidence': 0.88, 'engine': 'rules'}],
        'relevance': 0.6,
        'profile_reason': '匹配关注领域',
        'person_name': '不应出现在列表',
    }

ARTICLES = [make_article(i) for i in range(12)]
for a in ARTICLES:
    a.pop('person_name', None)

def search_item(article: dict) -> dict:
    item = dict(article)
    item['tags'] = [{'tag': t['tag'], 'confidence': t['confidence'], 'evidence': '合成依据片段', 'engine': 'rules'} for t in article['tags']]
    item['relevance'] = {
        'score': 0.9, 'tag_confidence': 0.8, 'title_hits': 2, 'body_hits': 1,
        'matched_tags': ['apply_deadline'], 'matched_terms': ['项目申报'],
    }
    return item

def detail_for(article: dict) -> dict:
    d = dict(article)
    d['body'] = '这是用于客户端验收的合成公告正文第一段。\n\n第二段说明申报条件、材料清单和截止时间，不包含任何真实公告或个人数据。'
    d['body_html'] = '<h2>申报条件</h2><p>合成公告正文第一段。</p><h3>材料清单</h3><p>营业执照复印件与项目申报书。</p>'
    d['is_favorite'] = False
    d['tags'] = [{'tag': t['tag'], 'confidence': t['confidence'], 'evidence': '合成依据片段', 'engine': 'rules'} for t in article['tags']]
    if article['category'] == 'project_application':
        d['extractions'] = {'project_application': {
            'program_name': {'value': '重点研发计划', 'raw_text': '重点研发计划', 'confidence': 0.92, 'verified': True},
            'issuing_authority': {'value': '省科学技术厅', 'raw_text': '省科学技术厅', 'confidence': 0.9, 'verified': True},
            'eligible_applicants': {'value': '省内注册企业', 'raw_text': '省内注册企业', 'confidence': 0.85, 'verified': False},
            'materials': {'value': ['营业执照复印件', '项目申报书'], 'raw_text': '营业执照复印件、项目申报书', 'confidence': 0.88, 'verified': True},
            'deadline': {'value': '2027-02-28', 'raw_text': '2027年2月28日', 'confidence': 0.9, 'verified': True},
            'deadline_raw': {'value': '2027年2月28日', 'raw_text': '2027年2月28日', 'confidence': 0.9, 'verified': True},
            'funding_amount': {'value': '最高 500 万元', 'raw_text': '最高 500 万元', 'confidence': 0.86, 'verified': True},
            'focus_areas': {'value': ['新一代信息技术', '高端装备'], 'raw_text': '新一代信息技术、高端装备', 'confidence': 0.8, 'verified': True},
            'application_channel': {'value': '在线申报系统', 'raw_text': '在线申报系统', 'confidence': 0.8, 'verified': True},
            'contact': {'value': '示例联系人 000-00000000', 'raw_text': '示例联系人 000-00000000', 'confidence': 0.8, 'verified': True},
        }}
    else:
        d['extractions'] = {}
    return d

JOBS = [
    {'id': 'job-lifecycle', 'status': 'queued'},
    {'id': 'job-failed', 'status': 'failed'},
    {'id': 'job-degraded', 'status': 'succeeded'},
    {'id': 'job-queued', 'status': 'queued'},
    {'id': 'job-running', 'status': 'running'},
]

DEFAULT_PREFS = {
    'admin': {'industries': ['next_gen_it'], 'push_enabled': True, 'digest_time': '09:00'},
    'editor': {'industries': [], 'push_enabled': True, 'digest_time': '09:00'},
}

LOCK = threading.Lock()
STATE = {
    'mode': 'normal',
    'requests': 0,
    'job_calls': {},
    'job_gets': {},
    'favorites': {'admin': set(), 'editor': set()},
    'history': {'admin': [], 'editor': []},
    'checklists': {},
    'prefs': {name: {'industries': list(defaults['industries']), 'push_enabled': defaults['push_enabled'], 'digest_time': defaults['digest_time']} for name, defaults in DEFAULT_PREFS.items()},
    'notifications': [
        {'id': 101, 'article_id': 'art-001', 'kind': 'new_article', 'title': '新项目申报公告', 'message': '重点研发计划项目申报通知已分析完成', 'created_at': '2026-12-30T02:00:00Z', 'read_at': None, 'read': False, 'url': 'https://example.invalid/articles/art-001', 'source': 'prov-sci-tech', 'category': 'project_application', 'published_at': '2026-12-30 09:00:00'},
        {'id': 102, 'article_id': 'art-003', 'kind': 'deadline', 'title': '申报截止提醒', 'message': '距离截止还有 5 天', 'created_at': '2026-12-29T02:00:00Z', 'read_at': '2026-12-30T01:00:00Z', 'read': True, 'url': 'https://example.invalid/articles/art-003', 'source': 'city-sme', 'category': 'project_application', 'published_at': '2026-12-29 09:00:00'},
    ],
}

def now_iso(delta_seconds: int = 0) -> str:
    return (datetime.now(timezone.utc) + timedelta(seconds=delta_seconds)).strftime('%Y-%m-%dT%H:%M:%SZ')

def job_payload(job_id: str) -> dict | None:
    base = {
        'id': job_id, 'payload': {'type': 'analyze', 'limit': 10}, 'result': None, 'error': None,
        'created_at': '2026-12-30T22:55:00Z', 'started_at': '2026-12-30T22:55:01Z', 'finished_at': None,
        'analysis_run_id': 'run-wp11', 'run_uid': 'uid-wp11', 'heartbeat_at': '2026-12-30T22:55:30Z',
        'progress': None, 'attempts': None, 'retry_after_at': None, 'retry_after_seconds': None,
        'partial': False, 'degraded': False, 'error_category': None,
        'cancel_requested_at': None, 'terminal_reason': None,
    }
    if job_id == 'job-queued':
        base.update({'status': 'queued', 'error': '预算延迟，等待配额恢复', 'retry_after_seconds': 30,
                     'retry_after_at': now_iso(30), 'attempts': {'max_attempts': 3, 'budget_deferrals': 2, 'total_retries': 0}})
        return base
    if job_id == 'job-running':
        base.update({'status': 'running', 'progress': {'total': 10, 'succeeded': 3, 'running': 1, 'queued': 6, 'retryable': 0, 'failed': 0, 'skipped': 0, 'percent': 30}})
        return base
    if job_id == 'job-failed':
        base.update({'status': 'failed', 'finished_at': '2026-12-30T22:56:00Z', 'error': '上游分析超时', 'error_category': 'upstream_timeout',
                     'attempts': {'max_attempts': 3, 'provider_attempts': 3, 'total_retries': 2},
                     'progress': {'total': 1, 'succeeded': 0, 'running': 0, 'queued': 0, 'retryable': 0, 'failed': 1, 'skipped': 0, 'percent': 100}, 'terminal_reason': 'failed'})
        return base
    if job_id == 'job-degraded':
        base.update({'status': 'succeeded', 'finished_at': '2026-12-30T22:57:00Z', 'degraded': True, 'result': {'ok': True},
                     'progress': {'total': 10, 'succeeded': 10, 'running': 0, 'queued': 0, 'retryable': 0, 'failed': 0, 'skipped': 0, 'percent': 100}, 'terminal_reason': 'ok'})
        return base
    if job_id == 'job-lifecycle':
        n = STATE['job_calls'].get(job_id, 0) + 1
        STATE['job_calls'][job_id] = n
        if n == 1:
            base.update({'status': 'queued', 'attempts': {'max_attempts': 3, 'budget_deferrals': 1}})
        elif n == 2:
            base.update({'status': 'running', 'progress': {'total': 10, 'succeeded': 2, 'running': 1, 'queued': 7, 'retryable': 0, 'failed': 0, 'skipped': 0, 'percent': 30}})
        elif n == 3:
            base.update({'status': 'running', 'progress': {'total': 10, 'succeeded': 5, 'running': 1, 'queued': 4, 'retryable': 0, 'failed': 0, 'skipped': 0, 'percent': 60},
                         'attempts': {'max_attempts': 3, 'provider_attempts': 4, 'total_retries': 1, 'budget_deferrals': 0}})
        else:
            base.update({'status': 'partial', 'partial': True, 'finished_at': '2026-12-30T22:58:00Z',
                         'error': '部分目标失败，请查看错误与进度', 'error_category': 'partial_failure',
                         'progress': {'total': 10, 'succeeded': 4, 'running': 0, 'queued': 0, 'retryable': 0, 'failed': 1, 'skipped': 5, 'percent': 100},
                         'attempts': {'max_attempts': 3, 'provider_attempts': 4, 'total_retries': 1, 'budget_deferrals': 0}, 'terminal_reason': 'partial'})
        return base
    return None

def ok(data, meta=None):
    out = {'code': 0, 'msg': 'ok', 'data': data}
    if meta is not None:
        out['meta'] = meta
    return out

def err(status: int, code: int, msg: str, machine: str | None = None):
    body = {'code': code, 'msg': msg, 'data': None}
    if machine:
        body['error'] = {'code': machine, 'message': msg}
    return status, body

class Handler(BaseHTTPRequestHandler):
    server_version = 'WP11Mock/1.0'

    def log_message(self, fmt, *args):
        return

    def _send_json(self, status: int, body: dict, extra_headers: dict | None = None):
        raw = json.dumps(body, ensure_ascii=False).encode('utf-8')
        self.send_response(status)
        self.send_header('Content-Type', 'application/json; charset=utf-8')
        self.send_header('Content-Length', str(len(raw)))
        self.send_header('Cache-Control', 'no-store')
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        try:
            self.wfile.write(raw)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def _read_json(self):
        length = int(self.headers.get('Content-Length') or 0)
        if length <= 0:
            return {}
        try:
            return json.loads(self.rfile.read(length).decode('utf-8'))
        except Exception:
            return {}

    def _bearer(self) -> str | None:
        auth = self.headers.get('Authorization') or ''
        if auth.lower().startswith('bearer '):
            return auth[7:].strip()
        return None

    def _user(self) -> dict | None:
        token = self._bearer()
        name = TOKENS.get(token or '')
        return USERS.get(name) if name else None

    def _handle(self):
        parsed = urlparse(self.path)
        path = parsed.path
        query = parse_qs(parsed.query)
        method = self.command
        if path.startswith('/__'):
            return self._control(path, query, method)
        if not path.startswith(PREFIX):
            print(f'{method} {path} -> 404', flush=True)
            return self._send_json(404, {'code': 40400, 'msg': 'not found', 'data': None})
        rel = path[len(PREFIX):] or '/'
        with LOCK:
            STATE['requests'] += 1
            mode = STATE['mode']
        status = 200
        body = {'code': 40400, 'msg': 'not found', 'data': None}
        headers = None
        try:
            if rel == '/v1/auth/login' and method == 'POST':
                data = self._read_json()
                username = str(data.get('username', ''))
                password = str(data.get('password', ''))
                if CREDENTIALS.get(username) == password:
                    token = 'wp11-admin-token' if username == 'admin' else 'wp11-editor-token'
                    with LOCK:
                        TOKENS[token] = username
                    body = ok({'token': token, 'expires_at': '2027-01-07T00:00:00Z', 'user': USERS[username]})
                else:
                    status, body = err(401, 40101, '用户名或密码错误')
            elif rel == '/v1/auth/me' and method == 'GET':
                user = self._user()
                if not user:
                    status, body = err(401, 40101, '未登录或登录已过期')
                else:
                    body = ok(user)
            elif rel == '/v1/auth/logout' and method == 'POST':
                token = self._bearer()
                with LOCK:
                    TOKENS.pop(token or '', None)
                body = ok({'logged_out': True})
            elif rel == '/v1/auth/change-password' and method == 'POST':
                body = ok({'changed': True})
            else:
                user = self._user()
                if not user and rel != '/v1/health':
                    status, body = err(401, 40101, '未登录或登录已过期')
                elif mode == 'expire_next' and not rel.startswith('/v1/auth/'):
                    with LOCK:
                        STATE['mode'] = 'normal'
                        TOKENS.clear()
                    status, body = err(401, 40101, '会话已过期，请重新登录')
                elif mode == 'slow_once' and (rel in ('/v1/articles', '/v1/search') or rel.startswith('/v1/articles/')):
                    with LOCK:
                        STATE['mode'] = 'normal'
                    time.sleep(35)
                    status = 504
                    body = {'code': 50401, 'msg': '上游超时', 'data': None}
                elif mode == 'offline' and not rel.startswith('/v1/auth/'):
                    print(f'{method} {rel} -> offline(connection reset)', flush=True)
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    return
                elif mode == 'timeout' and not rel.startswith('/v1/auth/'):
                    status = 504
                    body = {'code': 50401, 'msg': '上游超时', 'data': None}
                else:
                    status, body, headers = self._route(rel, method, query, user)
        except Exception as exc:  # keep the mock alive and never log request data
            print(f'{method} {rel} -> 500 exception={type(exc).__name__}', flush=True)
            status, body = err(500, 50001, 'mock server error')
        safe_path = rel.split('?')[0]
        print(f'{method} {safe_path} -> {status}', flush=True)
        return self._send_json(status, body, headers)

    def _route(self, rel: str, method: str, query: dict, user: dict):
        role = user['username']
        # ---- public-ish catalog endpoints ----
        if rel == '/v1/categories' and method == 'GET':
            return 200, ok(CATEGORIES), None
        if rel == '/v1/categories/stats' and method == 'GET':
            return 200, ok([{'category': c['id'], 'count': c['article_count'], 'avg_confidence': 0.86} for c in CATEGORIES]), None
        if rel == '/v1/sources' and method == 'GET':
            return 200, ok(SOURCES), None
        if rel == '/v1/industries' and method == 'GET':
            return 200, ok(INDUSTRIES), None
        if rel == '/v1/tags' and method == 'GET':
            return 200, ok(TAGS), None
        if rel == '/v1/schemas' and method == 'GET':
            return 200, ok(SCHEMAS), None
        if rel == '/v1/articles' and method == 'GET':
            items = list(ARTICLES)
            cats = query.get('category', [])
            if cats:
                cat_set = {c for group in cats for c in group.split(',') if c}
                items = [a for a in items if a['category'] in cat_set]
            industries = query.get('industry', [])
            if industries:
                ind_set = {i for group in industries for i in group.split(',') if i}
                items = [a for a in items if a['industry'] in ind_set]
            sources = query.get('source', [])
            if sources:
                src_set = {s for group in sources for s in group.split(',') if s}
                items = [a for a in items if a['source'] in src_set]
            bands = query.get('value_band', [])
            if bands:
                band_set = set(bands)
                items = [a for a in items if a['value_band'] in band_set]
            tag = (query.get('tag') or [''])[0]
            if tag:
                items = [a for a in items if any(t['tag'] == tag for t in a['tags'])]
            sort = (query.get('sort') or ['published_desc'])[0]
            if sort == 'published_asc':
                items.sort(key=lambda a: a['published_at'])
            elif sort in ('value_score_desc', 'relevance_score_desc', 'relevance_desc'):
                items.sort(key=lambda a: a['value_score'], reverse=True)
            elif sort in ('value_score_asc', 'relevance_score_asc', 'relevance_asc'):
                items.sort(key=lambda a: a['value_score'])
            else:
                items.sort(key=lambda a: a['published_at'], reverse=True)
            total = len(items)
            try:
                limit = max(1, min(200, int((query.get('limit') or ['20'])[0])))
            except ValueError:
                limit = 20
            try:
                offset = max(0, int((query.get('offset') or ['0'])[0]))
            except ValueError:
                offset = 0
            page = items[offset:offset + limit]
            return 200, ok(page, {'total': total, 'limit': limit, 'offset': offset, 'sort': sort, 'undated_excluded': 0}), None
        if rel == '/v1/recommendations' and method == 'GET':
            recs = [a for a in ARTICLES if a['value_band'] in ('high', 'medium')][:4]
            limit = int((query.get('limit') or ['10'])[0] or 10)
            recs = recs[:max(1, min(50, limit))]
            return 200, ok(recs, {'total': len(recs), 'limit': limit, 'personalized': True}), None
        if rel == '/v1/todos' and method == 'GET':
            todos = [
                {'article_id': 'art-001', 'deadline_raw': '2027-02-28', 'title': TITLES[0], 'source': 'prov-sci-tech', 'url': 'https://example.invalid/articles/art-001', 'published_at': '2026-12-30 09:00:00', 'category': 'project_application', 'category_confidence': 0.92, 'deadline': '2027-02-28 17:00:00', 'days_left': 59},
                {'article_id': 'art-004', 'deadline_raw': '2027-01-15', 'title': TITLES[3], 'source': 'city-sme', 'url': 'https://example.invalid/articles/art-004', 'published_at': '2026-12-27 09:00:00', 'category': 'project_application', 'category_confidence': 0.9, 'deadline': '2027-01-15 17:00:00', 'days_left': 15},
                {'article_id': 'art-007', 'deadline_raw': '2027-01-05', 'title': TITLES[6], 'source': 'dev-reform', 'url': 'https://example.invalid/articles/art-007', 'published_at': '2026-12-24 09:00:00', 'category': 'project_application', 'category_confidence': 0.9, 'deadline': '2027-01-05 17:00:00', 'days_left': 5},
            ]
            return 200, ok(todos, {'total': len(todos)}), None
        if rel == '/v1/search' and method == 'GET':
            q = (query.get('q') or [''])[0].strip()
            if not q or len(q) > 100:
                return (422, {'code': 42201, 'msg': '关键词长度需在 1-100 之间', 'data': None, 'details': [{'field': 'q', 'message': '必填'}]}), None
            items = [a for a in ARTICLES if a['category'] == 'project_application' or a['value_band'] == 'high']
            bands = query.get('value_band', [])
            if bands:
                items = [a for a in items if a['value_band'] in set(bands)]
            cats = query.get('category', [])
            if cats:
                cat_set = {c for group in cats for c in group.split(',') if c}
                items = [a for a in items if a['category'] in cat_set]
            groups = []
            for cat in ['project_application', 'industry_policy', 'funding_subsidy', 'talent_application']:
                group_items = [search_item(a) for a in items if a['category'] == cat][:3]
                if group_items:
                    groups.append({'category': cat, 'count': len(group_items), 'items': group_items})
            total = sum(g['count'] for g in groups)
            return 200, ok({'query': q, 'matched_tags': ['apply_deadline'], 'terms': [q], 'total': total, 'count': total, 'groups': groups, 'sort': (query.get('sort') or ['relevance'])[0], 'truncated': False, 'undated_excluded': 0}, {'search_history_id': 1}), None
        # ---- article detail / checklist ----
        if rel.startswith('/v1/articles/'):
            rest = rel[len('/v1/articles/'):]
            parts = rest.split('/')
            article_id = parts[0]
            article = next((a for a in ARTICLES if a['article_id'] == article_id), None)
            if article is None:
                return 404, {'code': 40401, 'msg': '文章不存在', 'data': None}, None
            if len(parts) == 1 and method == 'GET':
                d = detail_for(article)
                with LOCK:
                    d['is_favorite'] = article_id in STATE['favorites'][role]
                    hist = STATE['history'][role]
                    hist[:] = [h for h in hist if h['article_id'] != article_id]
                    hist.insert(0, {'article_id': article_id, 'viewed_at': now_iso(), 'title': article['title'], 'source': article['source'], 'url': article['url'], 'published_at': article['published_at'], 'published_at_utc': article['published_at_utc'], 'category': article['category'], 'category_confidence': article['category_confidence'], 'content_length': article['content_length']})
                return 200, ok(d), None
            if len(parts) == 2 and parts[1] == 'checklist':
                if article['category'] != 'project_application':
                    return 409, {'code': 40902, 'msg': '该文章不适用申报清单', 'data': None, 'error': {'code': 'checklist_not_applicable', 'message': '该文章不适用申报清单'}}, None
                key = (role, article_id)
                if method == 'GET':
                    with LOCK:
                        cl = STATE['checklists'].get(key)
                    if not cl:
                        return 404, {'code': 40402, 'msg': '清单不存在', 'data': None, 'error': {'code': 'checklist_not_found', 'message': '清单不存在'}}, None
                    return 200, ok(cl), None
                if method == 'POST':
                    cl = {
                        'article_id': article_id, 'title': article['title'], 'url': article['url'], 'engine': 'rules', 'generated_at': now_iso(),
                        'items': [
                            {'text': '准备营业执照复印件并加盖公章', 'basis': 'excerpt', 'source_text': '营业执照复印件', 'verified': True},
                            {'text': '登录申报系统填写项目基本信息', 'basis': 'suggested', 'source_text': None, 'verified': False},
                            {'text': '核对截止时间并提前提交', 'basis': 'excerpt', 'source_text': '2027年2月28日', 'verified': True},
                        ],
                    }
                    with LOCK:
                        STATE['checklists'][key] = cl
                    return 200, ok(cl), None
        # ---- me endpoints ----
        if rel == '/v1/me/favorites' and method == 'GET':
            with LOCK:
                fav_ids = list(STATE['favorites'][role])
            items = []
            for fid in fav_ids:
                a = next((x for x in ARTICLES if x['article_id'] == fid), None)
                if a:
                    items.append({'article_id': a['article_id'], 'favorited_at': '2026-12-30T01:00:00Z', 'title': a['title'], 'source': a['source'], 'url': a['url'], 'published_at': a['published_at'], 'published_at_utc': a['published_at_utc'], 'category': a['category'], 'category_confidence': a['category_confidence'], 'content_length': a['content_length']})
            try:
                limit = int((query.get('limit') or ['20'])[0] or 20)
                offset = int((query.get('offset') or ['0'])[0] or 0)
            except ValueError:
                limit, offset = 20, 0
            return 200, ok(items[offset:offset + limit], {'total': len(items), 'limit': limit, 'offset': offset}), None
        if rel == '/v1/me/favorites' and method == 'POST':
            data = self._read_json()
            aid = str(data.get('article_id', ''))
            if not any(a['article_id'] == aid for a in ARTICLES):
                return 404, {'code': 40401, 'msg': '文章不存在', 'data': None}, None
            with LOCK:
                STATE['favorites'][role].add(aid)
            return 200, ok({'article_id': aid, 'favorite': True}), None
        if rel.startswith('/v1/me/favorites/') and method == 'DELETE':
            aid = rel.rsplit('/', 1)[-1]
            with LOCK:
                STATE['favorites'][role].discard(aid)
            return 200, ok({'article_id': aid, 'favorite': False}), None
        if rel == '/v1/me/history' and method == 'GET':
            try:
                limit = int((query.get('limit') or ['20'])[0] or 20)
                offset = int((query.get('offset') or ['0'])[0] or 0)
            except ValueError:
                limit, offset = 20, 0
            with LOCK:
                items = list(STATE['history'][role])
            return 200, ok(items[offset:offset + limit], {'total': len(items), 'limit': limit, 'offset': offset}), None
        if rel == '/v1/me/history' and method == 'POST':
            data = self._read_json()
            aid = str(data.get('article_id', ''))
            article = next((a for a in ARTICLES if a['article_id'] == aid), None)
            if article:
                with LOCK:
                    hist = STATE['history'][role]
                    hist[:] = [h for h in hist if h['article_id'] != aid]
                    hist.insert(0, {'article_id': aid, 'viewed_at': now_iso(), 'title': article['title'], 'source': article['source'], 'url': article['url'], 'published_at': article['published_at'], 'published_at_utc': article['published_at_utc'], 'category': article['category'], 'category_confidence': article['category_confidence'], 'content_length': article['content_length']})
            return 200, ok({'article_id': aid, 'recorded': True}), None
        if rel == '/v1/me/history' and method == 'DELETE':
            with LOCK:
                cleared = len(STATE['history'][role])
                STATE['history'][role] = []
            return 200, ok({'cleared': cleared}), None
        if rel == '/v1/me/preferences' and method == 'GET':
            with LOCK:
                return 200, ok(dict(STATE['prefs'][role], user_id=user['id'], updated_at='2026-12-30T01:00:00Z')), None
        if rel == '/v1/me/preferences' and method == 'PUT':
            data = self._read_json()
            with LOCK:
                STATE['prefs'][role] = {'industries': data.get('industries', []), 'push_enabled': bool(data.get('push_enabled', True)), 'digest_time': str(data.get('digest_time', '09:00'))}
                p = dict(STATE['prefs'][role])
            p['user_id'] = user['id']
            p['updated_at'] = now_iso()
            return 200, ok(p), None
        # ---- notifications ----
        if rel == '/v1/notifications' and method == 'GET':
            with LOCK:
                items = [dict(n, read=(n['read_at'] is not None)) for n in STATE['notifications']]
            unread = sum(1 for n in items if not n['read'])
            return 200, ok(items, {'total': len(items), 'unread': unread, 'limit': 20, 'offset': 0}), None
        if rel == '/v1/notifications/read-all' and method == 'POST':
            with LOCK:
                changed = 0
                for n in STATE['notifications']:
                    if n['read_at'] is None:
                        n['read_at'] = now_iso(); n['read'] = True; changed += 1
            return 200, ok({'updated': changed, 'unread': 0}), None
        if rel.startswith('/v1/notifications/') and rel.endswith('/read') and method == 'POST':
            try:
                nid = int(rel.split('/')[-2])
            except ValueError:
                return 404, {'code': 40400, 'msg': '通知不存在', 'data': None}, None
            with LOCK:
                for n in STATE['notifications']:
                    if n['id'] == nid:
                        n['read_at'] = n['read_at'] or now_iso(); n['read'] = True
                        return 200, ok(dict(n, read=True)), None
            return 404, {'code': 40400, 'msg': '通知不存在', 'data': None}, None
        # ---- admin stats/jobs ----
        if rel == '/v1/jobs' and method == 'GET':
            if not user.get('is_admin'):
                return 403, {'code': 40301, 'msg': '无权限访问作业列表', 'data': None}, None
            with LOCK:
                jobs = []
                for meta in JOBS:
                    if meta['id'] == 'job-lifecycle':
                        # list must not advance the lifecycle counter
                        j = {'id': 'job-lifecycle', 'status': 'queued', 'payload': {'type': 'analyze'}, 'progress': None, 'attempts': None, 'partial': False, 'degraded': False, 'error': None, 'error_category': None, 'created_at': '2026-12-30T22:55:00Z'}
                    else:
                        j = job_payload(meta['id'])
                    if j:
                        jobs.append(j)
            status_filter = (query.get('status') or [''])[0]
            if status_filter:
                jobs = [j for j in jobs if j['status'] == status_filter]
            return 200, ok(jobs, {'total': len(jobs), 'limit': 20, 'offset': 0}), None
        if rel.startswith('/v1/jobs/') and method == 'GET':
            if not user.get('is_admin'):
                return 403, {'code': 40301, 'msg': '无权限查看作业', 'data': None}, None
            job_id = rel[len('/v1/jobs/'):].split('/')[0]
            if job_id == 'job-404':
                return 404, {'code': 40403, 'msg': '作业不存在或已过期', 'data': None, 'error': {'code': 'job_not_found', 'message': '作业不存在或已过期'}}, None
            with LOCK:
                STATE['job_gets'][job_id] = STATE['job_gets'].get(job_id, 0) + 1
                j = job_payload(job_id)
            if not j:
                return 404, {'code': 40403, 'msg': '作业不存在或已过期', 'data': None, 'error': {'code': 'job_not_found', 'message': '作业不存在或已过期'}}, None
            return 200, ok(j), None
        if rel.startswith('/v1/jobs/') and rel.endswith('/resume') and method == 'POST':
            if not user.get('is_admin'):
                return 403, {'code': 40301, 'msg': '无权限恢复作业', 'data': None}, None
            job_id = rel.split('/')[3]
            with LOCK:
                j = job_payload(job_id)
            if not j:
                return 404, {'code': 40403, 'msg': '作业不存在或已过期', 'data': None}, None
            return 200, ok(j), None
        if rel == '/v1/admin/stats':
            return 200, ok({'days': 7, 'range_start': '2026-12-24', 'totals': {'articles': len(ARTICLES), 'sources': len(SOURCES), 'users': len(USERS), 'active_users': 2}, 'daily': [{'day': '2026-12-30', 'count': 5}], 'categories': [{'category': c['id'], 'count': c['article_count']} for c in CATEGORIES], 'jobs': {'queued': 1, 'running': 1, 'succeeded': 1, 'partial': 1, 'failed': 1}, 'success_rate': 60.0}), None
        if rel == '/v1/admin/sites':
            return 200, ok([]), None
        if rel == '/v1/admin/users':
            return 200, ok(list(USERS.values()), {'total': len(USERS), 'limit': 20, 'offset': 0}), None
        if rel == '/v1/admin/operation-logs':
            return 200, ok([], {'total': 0, 'limit': 20, 'offset': 0}), None
        return 404, {'code': 40400, 'msg': '接口不存在', 'data': None}, None

    def _control(self, path: str, query: dict, method: str):
        if path == '/__control':
            mode = (query.get('mode') or ['normal'])[0]
            with LOCK:
                STATE['mode'] = mode
                if (query.get('reset') or ['0'])[0] == '1':
                    STATE['job_calls'].clear()
                    STATE['job_gets'].clear()
                    STATE['favorites']['admin'].clear(); STATE['favorites']['editor'].clear()
                    STATE['history']['admin'].clear(); STATE['history']['editor'].clear()
                    STATE['checklists'].clear()
                    for name, defaults in DEFAULT_PREFS.items():
                        STATE['prefs'][name] = {'industries': list(defaults['industries']), 'push_enabled': defaults['push_enabled'], 'digest_time': defaults['digest_time']}
                    for n in STATE['notifications']:
                        initial_read = n['id'] == 102
                        n['read'] = initial_read
                        n['read_at'] = '2026-12-30T01:00:00Z' if initial_read else None
                    TOKENS.clear(); TOKENS.update({'wp11-admin-token': 'admin', 'wp11-editor-token': 'editor', 'wp11-logout-token': 'editor'})
            return self._send_json(200, {'mode': mode})
        if path == '/__state':
            with LOCK:
                state = {
                    'mode': STATE['mode'], 'requests': STATE['requests'], 'job_calls': dict(STATE['job_calls']),
                    'job_gets': dict(STATE['job_gets']),
                    'favorites': {k: sorted(v) for k, v in STATE['favorites'].items()},
                    'history': {k: [h['article_id'] for h in v] for k, v in STATE['history'].items()},
                    'checklists': [f'{k[0]}:{k[1]}' for k in STATE['checklists'].keys()],
                    'prefs': {name: {'industries': list(p['industries']), 'push_enabled': p['push_enabled'], 'digest_time': p['digest_time']} for name, p in STATE['prefs'].items()},
                    'tokens': sorted(TOKENS.keys()),
                }
            return self._send_json(200, state)
        return self._send_json(404, {'error': 'unknown control'})

    do_GET = _handle
    do_POST = _handle
    do_PUT = _handle
    do_PATCH = _handle
    do_DELETE = _handle

def main():
    server = ThreadingHTTPServer((HOST, PORT), Handler)
    print(f'Android mock listening on {HOST}:{PORT} prefix {PREFIX}', flush=True)
    server.serve_forever()

if __name__ == '__main__':
    main()
