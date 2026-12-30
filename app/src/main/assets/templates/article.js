/* 公告详情模板脚本（ES5，兼容旧 WebView）。
 * 原生调用：window.XmsbArticle.render(payload) / setChecklist(obj) / setTags(list) / setRelated(list) / setTheme(theme)
 * 回调原生：window.XmsbBridge.openArticle / openExternal / toggleFavorite / toggleChecklist / downloadChecklist /
 *          openImage / copyText / share / openInBrowser
 */
(function () {
  'use strict';

  var state = {
    payload: null,
    checklist: { checklist: null, applicable: false, canGenerate: false, has: false, fetching: false, loading: false, error: '', isAdmin: false, justGenerated: false }
  };

  function byId(id) { return document.getElementById(id); }
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined && text !== null) e.textContent = String(text);
    return e;
  }
  function clear(node) { while (node && node.firstChild) node.removeChild(node.firstChild); }
  function closest(node, selector) {
    if (node && node.nodeType !== 1) node = node.parentElement;
    while (node && node.nodeType === 1) {
      var matcher = node.matches || node.webkitMatchesSelector || node.msMatchesSelector;
      if (matcher && matcher.call(node, selector)) return node;
      node = node.parentElement;
    }
    return null;
  }
  function fmtNumber(n) {
    var v = Number(n || 0);
    return String(v).replace(/\B(?=(\d{3})+(?!\d))/g, ',');
  }
  function bridge() { return window.XmsbBridge || null; }
  function scoreClass(percent, band) {
    var b = String(band || '').replace(/^\s+|\s+$/g, '').toLowerCase();
    if (b === 'high' || b === 'medium' || b === 'low') return b === 'medium' ? 'mid' : b;
    if (percent >= 80) return 'high';
    if (percent >= 60) return 'mid';
    return 'low';
  }
  function makeButton(label, cls, action) {
    var b = el('button', cls, label);
    b.type = 'button';
    b.setAttribute('data-action', action);
    return b;
  }

  // ---------------- 头部 / 卡片 ----------------

  function renderOrigin(p) {
    var row = byId('origRow');
    var link = byId('origLink');
    var url = (p.url || '').trim();
    if (!url) {
      link.textContent = '';
      link.removeAttribute('href');
      row.hidden = true;
      return;
    }
    link.textContent = url;
    link.setAttribute('href', url);
    row.hidden = false;
  }

  function renderMeta(p) {
    var box = byId('meta');
    clear(box);
    if (p.categoryName) box.appendChild(el('span', 'pill pill--cat', p.categoryName));
    if (p.sourceName) box.appendChild(el('span', 'meta-text', p.sourceName));
    if (p.publishedText) box.appendChild(el('span', 'meta-text', p.publishedText));
    if (p.wordCount !== null && p.wordCount !== undefined) box.appendChild(el('span', 'meta-text', '约 ' + fmtNumber(p.wordCount) + ' 字'));
    if (p.scorePercent !== null && p.scorePercent !== undefined) {
      box.appendChild(el('span', 'pill pill--score pill--' + scoreClass(p.scorePercent, p.valueBand), '价值 ' + p.scorePercent));
    }
    if (p.categoryConfidencePercent !== null && p.categoryConfidencePercent !== undefined) {
      box.appendChild(el('span', 'pill pill--conf', '分类置信度 ' + p.categoryConfidencePercent));
    }
  }

  function renderFields(fields) {
    var card = byId('fieldsCard');
    var dl = byId('fields');
    clear(dl);
    if (!fields || !fields.length) { card.hidden = true; return; }
    for (var i = 0; i < fields.length; i++) {
      var f = fields[i];
      var row = el('div', 'field');
      row.appendChild(el('dt', 'field__label', f.label));
      var dd = el('dd', 'field__value');
      if (f.value) {
        var span = el('span', '', f.displayValue);
        if (f.truncated) {
          // 触摸端 title 提示看不到：点文本或「展开全文/收起」切换显示完整原文。
          // 用 IIFE 捕获本行的节点，避免 var 在 for 循环里共享导致所有截断行都切换到最后一行。
          span.title = f.value;
          dd.appendChild(span);
          var toggle = el('span', 'field__toggle', '展开全文');
          (function (spanEl, toggleEl, shortText, fullText) {
            var onToggle = function () {
              var expanded = spanEl.getAttribute('data-expanded') === '1';
              spanEl.textContent = expanded ? shortText : fullText;
              spanEl.setAttribute('data-expanded', expanded ? '0' : '1');
              toggleEl.textContent = expanded ? '展开全文' : '收起';
            };
            spanEl.addEventListener('click', onToggle);
            toggleEl.addEventListener('click', onToggle);
          })(span, toggle, f.displayValue, f.value);
          dd.appendChild(toggle);
        } else {
          dd.appendChild(span);
        }
        dd.appendChild(el('span',
          f.verified ? 'field__badge field__badge--ok' : 'field__badge field__badge--warn',
          (f.verified ? '已核验 ' : '待核验 ') + f.confidencePercent + '%'));
      } else {
        dd.appendChild(el('span', 'field__empty', '未提取到'));
      }
      row.appendChild(dd);
      dl.appendChild(row);
    }
    card.hidden = false;
  }

  function renderTags(tags) {
    var card = byId('tagsCard');
    var box = byId('tags');
    clear(box);
    if (!tags || !tags.length) { card.hidden = true; return; }
    for (var i = 0; i < tags.length; i++) {
      var t = tags[i];
      var chip = el('span', 'tag');
      if (t.evidence) chip.title = t.evidence;
      chip.appendChild(document.createTextNode(t.name));
      chip.appendChild(el('span', 'tag__score', t.percent + '%'));
      box.appendChild(chip);
    }
    card.hidden = false;
  }

  function renderRelated(list) {
    var card = byId('relatedCard');
    var box = byId('related');
    clear(box);
    if (!list || !list.length) { card.hidden = true; return; }
    for (var i = 0; i < list.length; i++) {
      var it = list[i];
      var item = el('div', 'related__item');
      item.setAttribute('data-action', 'open-related');
      item.setAttribute('data-id', it.articleId || '');
      item.appendChild(el('p', 'related__title', it.title));
      item.appendChild(el('p', 'related__meta', it.meta));
      box.appendChild(item);
    }
    card.hidden = false;
  }

  // ---------------- 申报准备清单 ----------------

  function buildChecklistItem(item, index) {
    var li = el('li', 'checklist__item');
    li.appendChild(el('span', 'checklist__index', String(index + 1)));
    var body = el('div', 'checklist__body');
    body.appendChild(el('p', 'checklist__text', item.text));
    var sourceText = item.source_text !== undefined ? item.source_text : item.sourceText;
    if (sourceText) body.appendChild(el('p', 'checklist__source', '依据：' + sourceText));
    var badges = el('div', 'checklist__badges');
    badges.appendChild(el('span',
      'basis ' + (item.basis === 'excerpt' ? 'basis--excerpt' : 'basis--suggested'),
      item.basis === 'excerpt' ? '原文依据' : '建议步骤'));
    badges.appendChild(el('span',
      'basis ' + (item.verified ? 'basis--excerpt' : 'basis--suggested'),
      item.verified ? '已核验' : '待核验'));
    body.appendChild(badges);
    li.appendChild(body);
    return li;
  }

  function fillChecklistList(node, items) {
    clear(node);
    for (var i = 0; i < items.length; i++) node.appendChild(buildChecklistItem(items[i], i));
  }

  function renderChecklist() {
    var c = state.checklist || {};
    var items = (c.checklist && c.checklist.items) ? c.checklist.items : [];
    var hasItems = items.length > 0;
    var card = byId('checklistCard');
    card.hidden = !(c.has || c.applicable);

    var actions = byId('checklistActions');
    clear(actions);
    if (hasItems) {
      actions.appendChild(makeButton('弹窗查看', 'btn', 'open-modal'));
      if (c.isAdmin) {
        var rb = makeButton(c.loading ? '生成中…' : '重新生成', 'btn', 'generate-checklist');
        rb.setAttribute('data-force', '1');
        rb.disabled = !!c.loading;
        actions.appendChild(rb);
      }
      actions.appendChild(makeButton('下载清单', 'btn btn--primary', 'download-checklist'));
    } else if (c.isAdmin && c.canGenerate) {
      var gb = makeButton(c.loading ? '生成中…' : (c.has ? '重新生成' : '生成申报清单'), 'btn btn--primary', 'generate-checklist');
      gb.setAttribute('data-force', c.has ? '1' : '0');
      gb.disabled = !!c.loading;
      actions.appendChild(gb);
    }

    var errNode = byId('checklistError');
    if (c.error) { errNode.textContent = c.error; errNode.hidden = false; } else { errNode.textContent = ''; errNode.hidden = true; }

    var noteNode = byId('checklistNote');
    var listNode = byId('checklistList');
    if (c.fetching && !c.loading) {
      noteNode.textContent = '正在读取清单…';
      noteNode.hidden = false;
      listNode.hidden = true;
      clear(listNode);
    } else if (hasItems) {
      // 卡片内只给条数提示，完整清单在「弹窗查看」的底部弹层里展示（避免 20 条清单把详情页拉得很长）
      listNode.hidden = true;
      clear(listNode);
      noteNode.textContent = '共 ' + items.length + ' 条准备步骤，点击「弹窗查看」查看完整清单。';
      noteNode.hidden = false;
    } else {
      listNode.hidden = true;
      clear(listNode);
      var note;
      if (c.has) {
        note = '该公告的申报清单为空，' + (c.isAdmin ? '可点「重新生成」重试。' : '请联系管理员重新生成。');
      } else if (c.canGenerate && c.isAdmin) {
        note = '该公告已抽取到申报要素，可按需生成可执行的准备清单。';
      } else if (c.canGenerate) {
        note = '该公告已抽取到申报要素，可由管理员生成申报准备清单。';
      } else {
        note = '该公告命中申报类但未抽取到可用的申报要素，暂无法生成清单，请查看原文核对。';
      }
      noteNode.textContent = note;
      noteNode.hidden = false;
    }

    var modal = byId('modal');
    if (!hasItems) {
      if (!modal.hidden) closeModal();
    } else if ((!modal.hidden && !modal.classList.contains('modal--closing')) || c.justGenerated) {
      openModal();
    }
  }

  var modalCloseTimer = null;

  function openModal() {
    var c = state.checklist || {};
    var items = (c.checklist && c.checklist.items) ? c.checklist.items : [];
    if (!items.length) return;
    var title = state.payload ? state.payload.title : '';
    byId('modalSub').textContent = '共 ' + items.length + ' 条' + (title ? ' · ' + title : '');
    fillChecklistList(byId('modalList'), items);
    var modal = byId('modal');
    if (modalCloseTimer) { clearTimeout(modalCloseTimer); modalCloseTimer = null; }
    modal.classList.remove('modal--closing');
    modal.hidden = false;
    document.body.classList.add('modal-open');
  }

  function closeModal() {
    var modal = byId('modal');
    if (!modal || modal.hidden || modal.classList.contains('modal--closing')) return;
    document.body.classList.remove('modal-open');
    // 先播放底部下滑 + 遮罩淡出，再真正隐藏
    modal.classList.add('modal--closing');
    if (modalCloseTimer) clearTimeout(modalCloseTimer);
    modalCloseTimer = setTimeout(function () {
      modalCloseTimer = null;
      modal.hidden = true;
      modal.classList.remove('modal--closing');
    }, 200);
  }

  // ---------------- 正文 / 目录 ----------------

  function buildToc(body) {
    var toc = byId('toc');
    clear(toc);
    var all = body.querySelectorAll('h2, h3');
    var headings = [];
    for (var i = 0; i < all.length; i++) {
      var text = (all[i].textContent || '').replace(/\s+/g, ' ').trim();
      if (text) headings.push({ node: all[i], text: text });
    }
    if (headings.length < 2) { toc.hidden = true; return; }
    toc.appendChild(el('span', 'toc__label', '目录'));
    for (var k = 0; k < headings.length; k++) {
      var h = headings[k].node;
      var id = 'section-' + (k + 1);
      h.id = id;
      var btn = el('button', 'toc__item' + (h.tagName === 'H3' ? ' toc__item--sub' : ''), headings[k].text);
      btn.type = 'button';
      btn.setAttribute('data-action', 'toc');
      btn.setAttribute('data-target', id);
      toc.appendChild(btn);
    }
    toc.hidden = false;
  }

  function jumpTo(id) {
    var node = byId(id);
    if (!node) return;
    try { node.scrollIntoView({ behavior: 'smooth', block: 'start' }); } catch (e) { node.scrollIntoView(true); }
  }

  /** 抓取网页正文的移动端适配：懒加载图提升、去写死宽高、宽表格包横向滚动层、清理空段落与尾部换行。 */
  function adaptScrapedBody(body) {
    var imgs = body.querySelectorAll('img');
    for (var i = 0; i < imgs.length; i++) {
      var img = imgs[i];
      var lazy = img.getAttribute('data-src') || img.getAttribute('data-original') ||
        img.getAttribute('data-lazy-src') || img.getAttribute('data-actualsrc') || img.getAttribute('data-url');
      var src = img.getAttribute('src') || '';
      if (lazy && (!src || src.indexOf('data:') === 0 || /blank|loading|lazy|placeholder|spacer/i.test(src))) {
        img.setAttribute('src', lazy);
        src = lazy;
      }
      if (!src) {
        // 懒加载属性被服务端清洗掉、只剩空 <img>：直接移除，避免显示破图标
        if (img.parentNode) img.parentNode.removeChild(img);
        continue;
      }
      img.removeAttribute('width');
      img.removeAttribute('height');
      img.style.width = '';
      img.style.height = '';
    }
    var tables = body.querySelectorAll('table');
    for (var j = 0; j < tables.length; j++) {
      var t = tables[j];
      var parent = t.parentNode;
      if (!parent) continue;
      if (parent.className && (' ' + parent.className + ' ').indexOf(' table-wrap ') >= 0) continue;
      var wrap = el('div', 'table-wrap');
      parent.insertBefore(wrap, t);
      wrap.appendChild(t);
    }
    // 段落末尾的 <br> 会多出一整行空白（政府网站抓取很常见）：去掉
    var trailing = body.querySelectorAll('p > br:last-child');
    for (var m = 0; m < trailing.length; m++) {
      var br = trailing[m];
      if (br.parentNode) br.parentNode.removeChild(br);
    }
    // 只含空白 / 全角空格 / 换行的段落与标题（网页拿它们当空行）在手机上会变成大段空白：去掉
    var blocks = body.querySelectorAll('p, div, h1, h2, h3, h4, h5, h6');
    for (var k = blocks.length - 1; k >= 0; k--) {
      var bk = blocks[k];
      if (!bk.parentNode) continue;
      if (bk.querySelector('img, video, iframe, table, hr')) continue;
      var plain = (bk.textContent || '').replace(/[\s\u00a0\u3000]+/g, '');
      if (!plain) bk.parentNode.removeChild(bk);
    }
  }

  function renderBody(p) {
    var body = byId('body');
    var empty = byId('bodyEmpty');
    if (p.bodyEmpty || !p.bodyHtml) {
      body.innerHTML = '';
      empty.hidden = false;
    } else {
      // 服务端已白名单清洗 body_html；纯文本回退分支在原生侧已做 HTML 转义
      body.innerHTML = p.bodyHtml;
      adaptScrapedBody(body);
      empty.hidden = true;
    }
    buildToc(body);
  }

  // ---------------- 对外 API（原生调用） ----------------

  window.XmsbArticle = {
    render: function (payload) {
      if (!payload) return;
      state.payload = payload;
      state.checklist = payload.checklist || state.checklist;
      byId('title').textContent = payload.title || '';
      renderMeta(payload);
      renderOrigin(payload);
      if (payload.aiSummary) {
        byId('aiText').textContent = payload.aiSummary;
        byId('aiCard').hidden = false;
      } else {
        byId('aiCard').hidden = true;
      }
      renderFields(payload.fields || []);
      renderTags(payload.tags || []);
      renderChecklist();
      renderBody(payload);
      renderRelated(payload.related || []);
      // 刚生成成功（justGenerated）时上面的 renderChecklist 会自动打开弹窗，不能在这里无条件关掉
      if (!(payload.checklist && payload.checklist.justGenerated)) closeModal();
      byId('content').hidden = false;
      window.scrollTo(0, 0);
    },
    setChecklist: function (obj) {
      state.checklist = obj || {};
      renderChecklist();
    },
    setTags: function (tags) {
      if (state.payload) state.payload.tags = tags || [];
      renderTags(tags || []);
    },
    setRelated: function (list) {
      if (state.payload) state.payload.related = list || [];
      renderRelated(list || []);
    },
    setTheme: function (theme) {
      document.documentElement.setAttribute('data-theme', theme === 'dark' ? 'dark' : 'light');
    },
    /** 原生返回键先问这里：弹窗开着就关掉并返回 true，否则返回 false 让原生关页面。 */
    closeModalIfOpen: function () {
      var modal = byId('modal');
      if (modal && !modal.hidden) {
        closeModal();
        return true;
      }
      return false;
    }
  };

  // ---------------- 点击委托 ----------------

  document.addEventListener('click', function (ev) {
    var target = ev.target;
    var actionEl = closest(target, '[data-action]');
    if (actionEl) {
      var action = actionEl.getAttribute('data-action');
      var br = bridge();
      if (action === 'close-modal') { closeModal(); return; }
      if (action === 'open-modal') { openModal(); return; }
      if (action === 'download-checklist') { if (br) br.downloadChecklist(); return; }
      if (action === 'generate-checklist') {
        if (actionEl.disabled) return;
        if (br) br.toggleChecklist(actionEl.getAttribute('data-force') === '1');
        return;
      }
      if (action === 'open-related') {
        var id = actionEl.getAttribute('data-id');
        if (br && id) br.openArticle(id);
        return;
      }
      if (action === 'toc') { jumpTo(actionEl.getAttribute('data-target')); return; }
    }
    var img = closest(target, '#body img');
    if (img) {
      var src = img.getAttribute('src') || img.src || '';
      if (src) {
        var brImg = bridge();
        if (brImg) brImg.openImage(src);
      }
      return;
    }
    var a = closest(target, 'a[href]');
    if (a) {
      var href = a.getAttribute('href') || '';
      if (href.charAt(0) === '#') return;
      ev.preventDefault();
      var brA = bridge();
      if (brA && /^(https?:|mailto:)/i.test(href)) brA.openExternal(href);
    }
  }, false);
})();
