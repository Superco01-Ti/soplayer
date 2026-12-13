(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  var page = B.page();

  /* index.html（搜索首页）不再有「继续观看」回访卡 ——
     但搜索框下方的操作小提示轮换在这一页（入口页最常停留，
     隐藏交互靠它被人发现）。启动后收尾，不走搜索页逻辑。 */
  if (page === 'index.html') {
    B.cleanFakes();
    startHomeTipRotate();
    return;
  }

  if (page !== 'search.html') {
    B.cleanFakes();
    return;
  }

  var root = document.documentElement;
  var resHost = B.q('.results-only');
  var field = B.q('.searchfield');
  var clearBtn = B.q('.clear-btn', field);
  var realInput = B.q('.search-real-input', field);
  var histKey = 'so_search_hist';

  /*
   * 搜索框下方的操作小提示轮换（有 logo 的搜索主页 index.html）。
   *
   * ## 为什么需要
   *
   * 长按等隐藏交互如果没人告诉，用户永远发现不了。
   * 入口页是用户最常停留的地方，放一行轮换 tips
   * 是成本最低的发现方式（不弹窗、不打断操作）。
   */
  function startHomeTipRotate() {
    /* 数组放在函数内：index 分支会提前 return，
       外层的 var 赋值到不了，回调里取 .length 会直接抛错，
       画面就永远停在骨架写死的第一条。 */
    var HOME_TIPS = [
      '长按海报可以打开操作菜单',
      '长按网盘里的文件可以重命名',
      '在网盘里长按，可以把文件改个好记的名字',
      '播放时按住画面可以临时加速',
      '点「刮削」让系统自动认片、补海报'
    ];
    var host = B.q('[data-slot="home-tip"]');
    if (!host) return;
    var txt = B.q('.tip-text', host);
    if (!txt || txt.dataset.bound) return;
    txt.dataset.bound = '1';
    var idx = 0;
    setInterval(function () {
      idx = (idx + 1) % HOME_TIPS.length;
      txt.style.opacity = '0';
      setTimeout(function () {
        txt.textContent = HOME_TIPS[idx];
        txt.style.opacity = '1';
      }, 220);
    }, 4000);
  }

  /*
   * 搜索源：drive（网盘源，kuakeku 分享链接）/ online（在线源，荐片直链）。
   * 网盘源保持原交互；在线源搜索走另一套 API，剧集可展开选集，
   * 电影点击直接播 m3u8。切换状态存 sessionStorage。
   */
  var sourceKey = 'so_search_source';
  var curSource = 'drive';
  function loadSource() {
    try { return sessionStorage.getItem(sourceKey) === 'online' ? 'online' : 'drive'; }
    catch (e) { return 'drive'; }
  }
  function setSource(s) {
    curSource = s;
    try { sessionStorage.setItem(sourceKey, s); } catch (e) {}
    root.setAttribute('data-source', s);
    B.qa('[data-source-seg]').forEach(function (b) {
      b.classList.toggle('on', b.getAttribute('data-source-seg') === s);
    });
    var tip = B.q('[data-slot="source-tip"]');
    if (tip) tip.textContent = s === 'online'
      ? '荐片在线 · 可直接播放' : '夸克网盘 · 需转存后播放';
  }
  /*
   * 搜索页状态缓存：切到别的页 / App 退后台再唤醒，WebView 会重建
   * （WebUiHost 每次 loadDataWithBaseURL），JS 内存里的关键词、结果、
   * 当前 Tab 全丢 —— 用户得重新搜。这里把必要状态存 sessionStorage，
   * 页面重建时恢复，不用重搜。
   *
   * 只缓存搜索主页下的状态：关键词 + 结果列表 + 当前 Tab。
   * 搜索历史另有 histKey，二者互不干扰。
   */
  var stateKey = 'so_search_state';
  var currentTab = 'results';

  /*
   * 资源有效性检测开关：用户主动勾上后，搜索结果逐条送 kuakeku.com
   * 检测，明确失效的（valid=false）流式隐藏。开关状态存 sessionStorage，
   * 切页/后台回来不丢。
   */
  var checkKey = 'so_check_valid';
  var checkToggle = B.q('#check-valid-toggle');
  var checking = false;
  var checkGen = 0;       /* 检测代次：关开关/重搜递增，旧批次回调作废 */
  var currentHits = [];   /* 当前展示的结果，检测时按 shareId 定位 */

  function loadCheckEnabled() {
    try { return sessionStorage.getItem(checkKey) === '1'; } catch (e) { return false; }
  }
  function setCheckEnabled(on) {
    try { sessionStorage.setItem(checkKey, on ? '1' : '0'); } catch (e) {}
    if (checkToggle) checkToggle.checked = on;
  }
  /* 源切换 */
  B.qa('[data-source-seg]').forEach(function (btn) {
    btn.setAttribute('data-bridge-manual', '1');
    btn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var s = btn.getAttribute('data-source-seg');
      if (s === curSource) return;
      setSource(s);
      /* 切换源后：若当前有关键词，用新源重搜 */
      var kw = realInput ? realInput.value.trim() : '';
      if (kw) runSearch(kw);
      else if (resHost) resHost.innerHTML = '';
    });
  });
  setSource(loadSource());

  if (checkToggle) {
    checkToggle.checked = loadCheckEnabled();
    checkToggle.addEventListener('change', function () {
      setCheckEnabled(checkToggle.checked);
      if (checkToggle.checked) {
        /* 开关刚打开：对当前已有结果补检一次 */
        startLinkCheck();
      } else {
        /*
         * 关开关 = 用户主动中断：
         * 立即收起「正在检测」UI，并让原生停掉正在跑的检测循环，
         * 旧批次的回调全部作废（否则关了还在隐藏结果）。
         */
        checkGen++;
        setCheckingUI(false);
        try { AndroidBridge.cancelCheck(); } catch (e) {}
      }
    });
  }

  /* 已检测过的 shareId，避免流式批次重复送检 */
  var checkedIds = {};

  function setCheckingUI(on) {
    checking = on;
    root.setAttribute('data-checking', on ? '1' : '0');
  }

  /* 把当前结果逐条送检；开关没开 / 没结果 / 已在检测时跳过 */
  function startLinkCheck() {
    if (!loadCheckEnabled() || checking || !currentHits.length) return;
    var pending = currentHits.filter(function (h) {
      return h.shareUrl && h.shareId && !checkedIds[h.shareId];
    });
    if (!pending.length) return;
    pending.forEach(function (h) { checkedIds[h.shareId] = 1; });
    setCheckingUI(true);
    try {
      AndroidBridge.checkLinks(JSON.stringify(pending.map(function (h) {
        return { url: h.shareUrl, shareId: h.shareId };
      })));
    } catch (e) {
      setCheckingUI(false);
    }
  }

  /* 原生逐条推回检测结果：只有明确失效才隐藏，未知不动 */
  window.__onLinkChecked = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d.done) {
      setCheckingUI(false);
      return;
    }
    if (d.valid === false && d.shareId) {
      var el = resHost ? resHost.querySelector('[data-share-id="' + d.shareId + '"]') : null;
      if (el) {
        el.style.display = 'none';
        /* 紧跟其后的分隔线也一起隐藏（对齐 kuakeku 站点做法） */
        var hr = el.nextElementSibling;
        if (hr && hr.tagName === 'HR') hr.style.display = 'none';
      }
    }
  };

  function saveSearchState(keyword, hits, tab, searching) {
    try {
      sessionStorage.setItem(stateKey, JSON.stringify({
        keyword: keyword || '',
        hits: hits || [],
        tab: tab || 'results',
        /* 搜索中也要缓存 —— 切页回来必须仍是「搜索中」，不能变回主页 */
        searching: !!searching,
      }));
    } catch (e) {}
  }

  function loadSearchState() {
    try {
      var raw = sessionStorage.getItem(stateKey);
      if (!raw) return null;
      var s = JSON.parse(raw);
      /*
       * 有效缓存两种：
       * · 搜索中（searching=true）：哪怕还没结果也要认，回来继续等
       * · 已完成（有 hits）：直接恢复列表
       */
      if (!s || !s.keyword) return null;
      /* 在线源缓存的是 works，网盘源缓存的是 hits/searching */
      if (!s.searching && s.source !== 'online' && (!Array.isArray(s.hits) || !s.hits.length)) return null;
      if (s.source === 'online' && (!Array.isArray(s.works) || !s.works.length) && !s.searching) return null;
      if (!Array.isArray(s.hits)) s.hits = [];
      return s;
    } catch (e) { return null; }
  }

  function clearSearchState() {
    try { sessionStorage.removeItem(stateKey); } catch (e) {}
  }

  function loadHistory() {
    try {
      /*
       * 搜索历史必须用 localStorage，不能用 sessionStorage。
       *
       * ## 真机 bug（Master 报「用这么久了搜索历史一直是空的」）
       *
       * 上面 stateKey 那套用 sessionStorage 是对的 —— 它存的是"页面重建时
       * 恢复现场"的临时状态，生命周期就该跟着会话走。
       *
       * 但搜索历史是**跨会话**的东西：用户今天搜过的词，明天打开还要在。
       * 存 sessionStorage 的后果是切个 tab、退个后台、重启 App 就全没了，
       * 表现就是"永远是空的"。
       *
       * 判据：这份数据该不该在 App 重启后还在？该 → localStorage。
       */
      var raw = localStorage.getItem(histKey);
      if (raw) {
        var parsed = JSON.parse(raw);
        if (Array.isArray(parsed)) return parsed;
      }
    } catch (e) {}
    return [];
  }

  function saveHistory(kw) {
    if (!kw) return;
    var list = loadHistory().filter(function (item) { return item !== kw; });
    list.unshift(kw);
    if (list.length > 8) list = list.slice(0, 8);
    try { localStorage.setItem(histKey, JSON.stringify(list)); } catch (e) {}
    renderHistory(list);
  }

  function renderHistory(list) {
    var box = B.q('.hist');
    var emptyMsg = B.q('.hist-empty');
    if (!box) return;
    box.innerHTML = '';
    if (!list.length) {
      if (emptyMsg) emptyMsg.style.display = 'block';
      return;
    }
    if (emptyMsg) emptyMsg.style.display = 'none';
    list.forEach(function (word, idx) {
      var chip = document.createElement('div');
      chip.className = 'hist-chip';
      var a = document.createElement('a');
      a.className = 'hist-word';
      a.href = 'search.html?q=' + encodeURIComponent(word);
      a.setAttribute('data-bridge-manual', '1');
      a.textContent = word;
      a.addEventListener('click', function (ev) {
        ev.preventDefault();
        runSearch(word);
      });
      var del = document.createElement('span');
      del.className = 'x';
      del.setAttribute('role', 'button');
      del.setAttribute('aria-label', '\u5220\u9664\u641c\u7d22\u5386\u53f2 ' + word);
      del.textContent = '\u00d7';
      del.addEventListener('click', function () {
        var next = loadHistory().filter(function (_, i) { return i !== idx; });
        try { localStorage.setItem(histKey, JSON.stringify(next)); } catch (e) {}
        renderHistory(next);
      });
      chip.appendChild(a);
      chip.appendChild(del);
      box.appendChild(chip);
    });
  }

  /*
   * 「清空」最近搜索。
   *
   * 设计稿用 #hist-clear checkbox + CSS 切换（.hist 隐藏、.hist-empty 显示），
   * 但**没有真的清数据** —— 之前那个 checkbox 只切了样式，历史还在。
   *
   * 这里补上真清：前端 localStorage + 后端搜索结果缓存。
   * 两者都清 —— 用户点了「清空」，下次搜同一个词就不该再秒出旧结果。
   */
  var histClearChk = document.getElementById('hist-clear');
  if (histClearChk) {
    histClearChk.addEventListener('change', function () {
      if (!histClearChk.checked) return;
      try { localStorage.removeItem(histKey); } catch (e) {}
      try { AndroidBridge.clearSearchHistory(); } catch (e) {}
      renderHistory([]);
    });
  }

  var searchTimer = null;
  var searchStartedAt = 0;

  function stopSearchTimer() {
    if (searchTimer) {
      clearInterval(searchTimer);
      searchTimer = null;
    }
  }

  function showStatus(text) {
    if (!resHost) return;
    stopSearchTimer();
    /* 状态文案都是搜索终态（失败 / 无结果），结束「搜索中」缓存 */
    clearSearchState();
    resHost.innerHTML = '';
    var div = document.createElement('div');
    div.className = 'so-empty';
    div.style.display = 'block';
    div.textContent = text;
    resHost.appendChild(div);
  }

  /*
   * 搜索中状态：省略号用三个点做伸缩动画（CSS），
   * 下面挂一行实时计时，每 100ms 更新 —— 上游首帧要 8~20 秒，
   * 用户能看到「真的在搜、已经等了多久」，而不是干瞪静态文案。
   */
  function showSearching(term) {
    if (!resHost) return;
    stopSearchTimer();
    resHost.innerHTML = '';
    var startedAt = Date.now();
    var div = document.createElement('div');
    div.className = 'so-empty so-searching';
    div.innerHTML =
      '\u6b63\u5728\u641c\u7d22\u300c' + term + '\u300d' +
      '<span class="so-loading-dots"><i></i><i></i><i></i></span>' +
      '<span class="so-elapsed"></span>';
    resHost.appendChild(div);
    var elapsedEl = div.querySelector('.so-elapsed');
    function tick() {
      if (elapsedEl) {
        elapsedEl.textContent = '\u5df2\u7528 ' + ((Date.now() - startedAt) / 1000).toFixed(1) + ' \u79d2';
      }
    }
    tick();
    searchTimer = setInterval(tick, 100);
  }

  function setTabCounts(total, works, files, online) {
    var map = { results: total, works: works, files: files, online: online };
    B.qa('.tabbtn').forEach(function (btn) {
      var k = btn.getAttribute('data-tab');
      var c = B.q('.c', btn);
      if (c && map[k] !== undefined) c.textContent = String(map[k]);
    });
  }

  function enterDefault() {
    stopSearchTimer();
    clearSearchState();
    currentTab = 'results';
    if (realInput) realInput.value = '';
    if (clearBtn) clearBtn.style.display = 'none';
    if (resHost) resHost.innerHTML = '';
    root.setAttribute('data-state', 'default');
    if (realInput) realInput.focus();
  }

  function runSearch(kw) {
    var term = String(kw || '').trim();
    /* 新搜索：取消上一轮还在跑的检测，重置检测集合 */
    checkGen++;
    checkedIds = {};
    setCheckingUI(false);
    try { AndroidBridge.cancelCheck(); } catch (e) {}
    if (!term) {
      enterDefault();
      return;
    }
    if (realInput) realInput.value = term;
    if (clearBtn) clearBtn.style.display = 'inline-flex';
    root.setAttribute('data-state', 'results');
    saveHistory(term);
    /* 搜索一开始就存「搜索中」—— 切页/后台回来必须保持这个状态 */
    saveSearchState(term, [], currentTab, true);
    setTabCounts('...', 0, 0, '...');
    showSearching(term);
    try {
      if (curSource === 'online') AndroidBridge.onlineSearch(term);
      else AndroidBridge.search(term);
    } catch (e) {
      showStatus('\u641c\u7d22\u8c03\u7528\u5931\u8d25');
    }
  }

  if (field && !realInput) {
    var oldQ = B.q('.q', field);
    var oldCaret = B.q('.caret', field);
    if (oldQ) oldQ.style.display = 'none';
    if (oldCaret) oldCaret.style.display = 'none';
    realInput = document.createElement('input');
    realInput.type = 'search';
    realInput.className = 'search-real-input';
    realInput.placeholder = '\u641c\u7d22\u7247\u540d';
    realInput.setAttribute('enterkeyhint', 'search');
    field.insertBefore(realInput, clearBtn || null);

    realInput.addEventListener('input', function () {
      if (clearBtn) clearBtn.style.display = realInput.value ? 'inline-flex' : 'none';
    });
    realInput.addEventListener('keydown', function (ev) {
      if (ev.key === 'Enter') {
        ev.preventDefault();
        runSearch(realInput.value);
      }
    });
  }

  if (clearBtn) {
    clearBtn.setAttribute('data-bridge-manual', '1');
    clearBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      enterDefault();
    });
  }

  var backToSearch = B.q('.back-btn[data-for="results"]');
  if (backToSearch) {
    backToSearch.setAttribute('data-bridge-manual', '1');
    backToSearch.addEventListener('click', function (ev) {
      ev.preventDefault();
      enterDefault();
    });
  }

  B.qa('.tabbtn').forEach(function (btn) {
    btn.setAttribute('data-bridge-manual', '1');
    btn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var tab = btn.getAttribute('data-tab') || 'results';
      currentTab = tab;
      root.setAttribute('data-state', tab);
      /* Tab 也算搜索页状态，一起缓存 */
      var cached = loadSearchState();
      if (cached) saveSearchState(cached.keyword, cached.hits, tab, cached.searching);
    });
  });

  var actClear = B.q('.blk-head .act');
  if (actClear) {
    actClear.addEventListener('click', function (ev) {
      ev.preventDefault();
      /* 和 #hist-clear 走同一套：前端历史 + 后端结果缓存一起清 */
      try { localStorage.removeItem(histKey); } catch (e) {}
      try { AndroidBridge.clearSearchHistory(); } catch (e) {}
      renderHistory([]);
    });
  }

  window.__onSearch = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!resHost) return;
    if (!d || !d.ok) {
      setTabCounts(0, 0, 0, 0);
      showStatus((d && d.error) || '\u641c\u7d22\u5931\u8d25');
      return;
    }

    var hits = d.hits || [];
    currentHits = hits;

    /*
     * attachSearch 推来的「仍在搜索中」状态：显示搜索中，不渲染列表。
     * 搜索由原生一次跑到底，不重发 —— 后续结果还会推过来。
     */
    if (d.searching === true) {
      showSearching(d.keyword || (realInput ? realInput.value : ''));
      return;
    }

    /*
     * 缓存本次结果：切页 / 后台唤醒后 WebView 重建，页面靠它恢复，
     * 不用让用户重新搜一遍。流式每批都存，最后一次是终态。
     */
    if (hits.length) {
      saveSearchState(d.keyword || (realInput ? realInput.value : ''), hits, currentTab, false);
    }

    /*
     * 搜到的资源来自在线源，不需要登录就能看。
     * 但「转存到网盘」必须要网盘登录态 —— 没登录时点它进 save 页，
     * 只会看到一片没有上下文的转存底稿（含假目录「影视」）。
     * 这里先取登录态：未登录的转存按钮改成引导去连接网盘。
     */
    var loggedIn = false;
    try {
      var acc = JSON.parse(AndroidBridge.account());
      loggedIn = !!(acc && acc.ok && acc.loggedIn);
    } catch (e) {}
    /* 首帧到了：停掉计时器，结果列表接管状态区 */
    stopSearchTimer();
    setTabCounts(hits.length, 0, 0, hits.length);
    resHost.innerHTML = '';

    if (!hits.length) {
      /* 搜索完成但没结果 —— 结束「搜索中」状态，避免回来一直转 */
      clearSearchState();
      showStatus('\u6ca1\u627e\u5230\u76f8\u5173\u8d44\u6e90\n\u6362\u4e2a\u5173\u952e\u8bcd\u8bd5\u8bd5');
      return;
    }

    var gl = document.createElement('div');
    gl.className = 'group-label';
    gl.setAttribute('data-for', 'online');
    gl.textContent = '\u5728\u7ebf\u8d44\u6e90 \u00b7 \u5938\u514b\u4e91\u641c\u7d22';
    resHost.appendChild(gl);

    hits.forEach(function (h) {
      var item = document.createElement('div');
      item.className = 'hit';
      item.setAttribute('data-kind', 'online');
      /* 检测有效性后按 shareId 精准隐藏失效项 */
      if (h.shareId) item.setAttribute('data-share-id', h.shareId);
      item.innerHTML =
        '<div class="thumb cloud">' +
        '<svg width="21" height="21" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
        'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M6.5 18a4 4 0 0 1-.5-7.97A5.5 5.5 0 0 1 17 9.5a3.5 3.5 0 0 1 .5 6.96"/>' +
        '<path d="M12 15v-4M10 13l2 2 2-2"/></svg></div>' +
        '<div class="body"><div class="name"></div><div class="sub"></div>' +
        '<div class="act-row"><a class="save-btn"></a></div></div>';

      var saveBtn = B.q('.save-btn', item);
      if (loggedIn) {
        saveBtn.setAttribute('href', 'save.html');
        saveBtn.textContent = '\u8f6c\u5b58\u5230\u7f51\u76d8';
        /*
         * 已登录：点转存前把这条资源写进 pendingSave，
         * 否则 save 页拿不到「要转存什么」。
         */
        saveBtn.addEventListener('click', function (ev) {
          ev.preventDefault();
          try {
            AndroidBridge.beginSave(h.title || '', h.shareUrl || '', 0);
          } catch (e) {}
          try { AndroidBridge.navigate('save.html'); } catch (e2) { location.href = 'save.html'; }
        });
      } else {
        /*
         * 未登录：不进 save 页，直接引导去连接网盘。
         * 按钮上写清原因，别让人点了才发现进了个空转存页。
         */
        saveBtn.setAttribute('href', 'drive.html');
        saveBtn.textContent = '\u5148\u8fde\u63a5\u7f51\u76d8\u518d\u8f6c\u5b58';
        saveBtn.classList.add('save-needs-login');
      }

      B.q('.name', item).textContent = h.title || '';

      /*
       * 点标题/副标题 → 进分享浏览页看里面有什么。
       *
       * 这是「搜索 → 看内容 → 决定转不转」这条链路的前半段，
       * 重构前由 FilesPage 承担，Web 化后断了。现在接回来。
       */
      var nameEl = B.q('.name', item);
      if (nameEl && h.shareUrl) {
        nameEl.style.cursor = 'pointer';
        nameEl.addEventListener('click', function (ev) {
          ev.preventDefault();
          var href = 'share-files.html?share=' + encodeURIComponent(h.shareUrl);
          try { AndroidBridge.navigate(href); } catch (e) { location.href = href; }
        });
      }
      var subEl = B.q('.sub', item);
      if (h.curated) {
        var sp0 = document.createElement('span');
        sp0.style.color = 'var(--accent)';
        sp0.style.fontWeight = '600';
        sp0.textContent = '\u7cbe\u9009';
        subEl.appendChild(sp0);
      }
      if (h.shareId) {
        if (subEl.childNodes.length) {
          var sep = document.createElement('span');
          sep.className = 'sep';
          sep.textContent = '\u00b7';
          subEl.appendChild(sep);
        }
        var sp1 = document.createElement('span');
        sp1.textContent = h.shareId;
        subEl.appendChild(sp1);
      }
      resHost.appendChild(item);
    });

    /* 开关开着时，每批新结果都补送检测（已检的 checkedIds 会跳过） */
    startLinkCheck();
  };

  /* ============================================================
     在线源（荐片）结果渲染 + 剧集选集面板
     ============================================================ */
  var onlineWorks = [];
  var epPick = { workId: '', title: '', lines: [], episodes: [], lineKey: '' };

  window.__onOnlineSearch = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!resHost) return;
    if (!d || !d.ok) {
      showStatus((d && d.error) || '\u5728\u7ebf\u641c\u7d22\u5931\u8d25');
      return;
    }
    onlineWorks = d.works || [];
    /* 缓存在线源结果：切播放页返回后 WebView 重建，据此恢复 */
    try {
      sessionStorage.setItem(stateKey, JSON.stringify({
        keyword: d.keyword || '', hits: [], tab: 'online',
        searching: false, source: 'online', works: onlineWorks,
      }));
    } catch (e) {}
    resHost.innerHTML = '';
    setTabCounts(onlineWorks.length, 0, 0, onlineWorks.length);
    if (!onlineWorks.length) {
      showStatus('\u6ca1\u627e\u5230\u76f8\u5173\u8d44\u6e90\n\u6362\u4e2a\u5173\u952e\u8bcd\u8bd5\u8bd5');
      return;
    }
    var gl = document.createElement('div');
    gl.className = 'group-label';
    gl.textContent = '\u5728\u7ebf\u8d44\u6e90 \u00b7 \u8350\u7247';
    resHost.appendChild(gl);
    onlineWorks.forEach(function (w) {
      var item = document.createElement('div');
      item.className = 'hit';
      item.setAttribute('data-kind', 'online');
      item.innerHTML =
        '<div class="thumb">' +
        (w.posterUrl ? '<img src="' + w.posterUrl + '" alt="" style="width:100%;height:100%;object-fit:cover;border-radius:inherit">' : '') +
        '</div><div class="body"><div class="name"></div><div class="sub"></div></div>';
      var nameEl = B.q('.name', item);
      nameEl.textContent = w.title;
      var KIND_CN = {movie:'\u7535\u5f71',series:'\u5267\u96c6',anime:'\u52a8\u6f2b',variety:'\u7efc\u827a',documentary:'\u7eaa\u5f55\u7247',short:'\u77ed\u5267',sports:'\u4f53\u80b2',adult:'\u5176\u4ed6'};
      var bits = [String(w.year || ''), w.area || '', w.language || '', KIND_CN[w.kind] || '\u5267\u96c6', w.remarks || ''];
      if (w.score) bits.unshift('\u2605 ' + w.score);
      bits = bits.filter(Boolean);
      B.q('.sub', item).textContent = bits.join(' \u00b7 ');
      item.addEventListener('click', function (ev) {
        ev.preventDefault();
        /* 电影/剧集都要先拿线路：电影直接播，剧集弹选集面板 */
        try { AndroidBridge.onlineManifest(w.id); }
        catch (e) { showStatus('\u8bfb\u53d6\u8d44\u6e90\u5931\u8d25'); }
        pendingOnlineWork = w;
      });
      resHost.appendChild(item);
    });
  };

  /* onlineManifest 回来前的待处理作品 */
  var pendingOnlineWork = null;

  window.__onOnlineManifest = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) {
      showStatus((d && d.error) || '\u8bfb\u53d6\u8d44\u6e90\u5931\u8d25');
      return;
    }
    var w = pendingOnlineWork || { id: d.workId, title: '', kind: 'series' };
    pendingOnlineWork = null;
    epPick.workId = d.workId;
    epPick.title = w.title;
    /* 播放落盘要带完整元数据（标题/海报/简介/演职员…），不是光一个标题串 */
    epPick.meta = {
      title: w.title, kind: w.kind, year: w.year, area: w.area,
      posterUrl: w.posterUrl, backdropUrl: w.backdropUrl, score: w.score,
      language: w.language, synopsis: w.synopsis, heatScore: w.heatScore,
      classes: w.classes || [], credits: w.credits || [],
      /* 真实总集数从 manifest 取 */
      epTotal: (d.episodes || []).length,
      /* 集列表给播放器选集面板用 */
      episodes: (d.episodes || []).map(function (e) {
        return { index: e.index, name: e.name };
      }),
    };
    epPick.lines = d.lines || [];
    epPick.episodes = d.episodes || [];
    epPick.lineKey = epPick.lines.length ? epPick.lines[0].key : '';
    /* 电影：直接播第 0 集；剧集：弹选集面板 */
    if (w.kind === 'movie' || epPick.episodes.length <= 1) {
      doPlayOnline(0);
      return;
    }
    openEpPicker();
  };

  function doPlayOnline(index) {
    if (!epPick.lineKey) { showStatus('\u6ca1\u6709\u53ef\u7528\u7684\u64ad\u653e\u7ebf\u8def'); return; }
    closeEpPicker();
    try {
      AndroidBridge.playOnline(epPick.workId, index, epPick.lineKey,
        JSON.stringify(epPick.meta || { title: epPick.title }));
    } catch (e) { showStatus('\u64ad\u653e\u8c03\u7528\u5931\u8d25'); }
  }

  window.__onOnlinePlay = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok === false) showStatus(d.error || '\u64ad\u653e\u5931\u8d25');
  };

  function openEpPicker() {
    var mask = B.q('[data-ep-mask]');
    var sheet = B.q('.ep-pick-sheet');
    if (!mask || !sheet) return;
    B.q('[data-slot="ep-pick-title"]').textContent = epPick.title;
    B.q('[data-slot="ep-pick-sub"]').textContent = '\u5171 ' + epPick.episodes.length + ' \u96c6';
    /* 线路 */
    var lb = B.q('[data-slot="ep-lines"]');
    lb.innerHTML = '';
    epPick.lines.forEach(function (line) {
      var b = document.createElement('button');
      b.type = 'button';
      b.textContent = line.name || line.key;
      b.className = line.key === epPick.lineKey ? 'on' : '';
      b.addEventListener('click', function () {
        epPick.lineKey = line.key;
        B.qa('[data-slot="ep-lines"] button').forEach(function (x) { x.classList.remove('on'); });
        b.classList.add('on');
        /*
         * 换线只切 key，不重拉 manifest：manifest 是全线路汇总，
         * 集号稳定；重拉会走 __onOnlineManifest 把 lineKey 重置回
         * 第一条线路（Master 报的点了又跳回第一个）。
         */
      });
      lb.appendChild(b);
    });
    /* 集网格 */
    var grid = B.q('[data-slot="ep-grid"]');
    grid.innerHTML = '';
    if (!epPick.episodes.length) {
      var em = document.createElement('div');
      em.className = 'ep-pick-empty';
      em.textContent = '\u6682\u65e0\u53ef\u64ad\u7684\u96c6';
      grid.appendChild(em);
    }
    epPick.episodes.forEach(function (ep, idx) {
      var b = document.createElement('button');
      b.type = 'button';
      b.textContent = ep.name || String(idx + 1);
      b.addEventListener('click', function () { doPlayOnline(ep.index != null ? ep.index : idx); });
      grid.appendChild(b);
    });
    mask.classList.add('on');
    sheet.classList.add('on');
  }

  function closeEpPicker() {
    var mask = B.q('[data-ep-mask]');
    var sheet = B.q('.ep-pick-sheet');
    if (mask) mask.classList.remove('on');
    if (sheet) sheet.classList.remove('on');
  }
  /* 遮罩点击关闭 */
  var epMask = B.q('[data-ep-mask]');
  if (epMask) epMask.addEventListener('click', closeEpPicker);
  /* 选集面板打开时，手势返回先关面板 */
  var prevPageBack = window.__pageBack;
  window.__pageBack = function () {
    var sheet = B.q('.ep-pick-sheet');
    if (sheet && sheet.classList.contains('on')) { closeEpPicker(); return true; }
    return prevPageBack ? prevPageBack() : false;
  };

  var sp = B.query();
  var qParam = (sp.get('q') || '').trim();
  renderHistory(loadHistory());

  if (qParam) {
    runSearch(qParam);
  } else if (loadSearchState()) {
    /*
     * 恢复上次搜索：切页 / 后台唤醒后 WebView 重建，
     * 用缓存的关键词+结果直接还原 results 态，不重搜、不用等 20 秒。
     * 复用 __onSearch 走完整渲染（转存按钮绑定、Tab 计数等都在里面）。
     */
    var cached = loadSearchState();
    currentTab = cached.tab || 'results';
    if (realInput) {
      realInput.value = cached.keyword;
      if (clearBtn) clearBtn.style.display = 'inline-flex';
    }
    root.setAttribute('data-state', currentTab);

    if (cached.source === 'online') {
      /* 在线源：恢复源切换状态 + 结果列表 */
      setSource('online');
      root.setAttribute('data-state', 'results');
      if (cached.searching) showSearching(cached.keyword);
      else window.__onOnlineSearch(JSON.stringify({
        ok: true, keyword: cached.keyword, works: cached.works || [],
      }));
    } else if (cached.searching) {
      /*
       * 网盘源切走时还在搜 → 回来必须仍是「搜索中」。
       * 绝不重发请求（Master：来回切就永远搜不出来）——
       * 搜索由原生一次跑到底，结果由新页面就绪时主动来取。
       */
      showSearching(cached.keyword);
      /* 向原生登记当前页面，原生会把正在跑的结果推过来 */
      try { AndroidBridge.attachSearch(cached.keyword); } catch (e) {}
    } else {
      /* 网盘源已搜完 → 直接还原结果列表 */
      window.__onSearch(JSON.stringify({
        ok: true,
        keyword: cached.keyword,
        hits: cached.hits,
      }));
    }
  } else {
    root.setAttribute('data-state', 'default');
    if (resHost) resHost.innerHTML = '';
    if (clearBtn) clearBtn.style.display = 'none';
    /*
     * 从主页点搜索框跳进来，要直接唤起输入法。
     *
     * WebView 里最可靠的方式是让 Chromium 自己请求 IME：
     * el.focus() + el.click()（见 LoginWebActivity 的踩坑记录）。
     * 但页面刚重建时同步 focus 会被系统忽略，延迟一帧再请求。
     */
    if (realInput) {
      setTimeout(function () {
        try {
          realInput.focus();
          realInput.click();
          /*
           * JS focus() 只建立输入连接，Android 不会自动弹键盘 ——
           * 必须请原生对 WebView 显式 showSoftInput。
           */
          if (AndroidBridge.requestIme) AndroidBridge.requestIme();
        } catch (e) {}
      }, 120);
    }
  }

  B.cleanFakes();
})();
