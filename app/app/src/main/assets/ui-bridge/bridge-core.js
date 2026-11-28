(function () {
  var THEME_INPUT_MAP = {
    teal: 'th-teal',
    indigo: 'th-indigo',
    warm: 'th-warm',
    violet: 'th-violet',
    dark: 'th-dark',
    system: 'th-system'
  };
  var INPUT_THEME_MAP = {
    'th-teal': 'teal',
    'th-indigo': 'indigo',
    'th-warm': 'warm',
    'th-violet': 'violet',
    'th-dark': 'dark',
    'th-system': 'system'
  };
  var ROOT_PAGES = ['index.html', 'home.html', 'drive.html', 'settings.html'];

  function q(sel, root) { return (root || document).querySelector(sel); }
  function qa(sel, root) { return [].slice.call((root || document).querySelectorAll(sel)); }
  function hasBridge() { return typeof AndroidBridge !== 'undefined'; }

  function pageName(path) {
    /*
     * loadDataWithBaseURL 下 location.pathname 是 baseURL，
     * 原生会在 HTML 里注入 window.__PAGE__ 标出真实页面名，优先用它。
     */
    if (window.__PAGE__) return window.__PAGE__;
    var p = String(path || location.pathname).split('?')[0].split('#')[0];
    var idx = p.lastIndexOf('/');
    return idx >= 0 ? p.slice(idx + 1) : p;
  }

  function isRoot(path) {
    /*
     * 只解析传入的 path 本身，不借 pageName()——
     * pageName() 在 loadDataWithBaseURL 下优先返回 __PAGE__（当前页），
     * 用它判断「跳转目标是不是根页」会把目标错判成当前页。
     */
    var p = String(path || '').split('?')[0].split('#')[0];
    var idx = p.lastIndexOf('/');
    var name = idx >= 0 ? p.slice(idx + 1) : p;
    return ROOT_PAGES.indexOf(name) >= 0;
  }

  function syncDepth() {
    if (!hasBridge()) return;
    try { AndroidBridge.setDepth(window.__depth__); } catch (e) {}
  }

  function ensureViewportAndTheme() {
    /*
     * ============ .screen 滚动复位（真机 bug 的兜底） ============
     *
     * 点 label 切换隐藏开关时，浏览器把焦点移到那个隐藏 checkbox，
     * 为了让它「滚进视野」去滚祖先容器 —— `.screen` 虽是
     * `overflow: hidden`，仍可被程序性滚动，于是页面被顶上去，
     * 下方露出一大片空白。
     *
     * 根因已在 tokens.css 修掉（隐藏控件钉在左上角），
     * 这里再兜一层：任何时候发现 .screen 被滚了就复位。
     * 双保险 —— CSS 治本，JS 兜底。
     */
    try {
      var scr = q('.screen');
      if (scr) {
        if (scr.scrollTop !== 0) scr.scrollTop = 0;
        if (scr.scrollLeft !== 0) scr.scrollLeft = 0;
        /* 焦点事件也会触发滚动，再兜一次 */
        document.addEventListener('focusin', function () {
          if (scr.scrollTop !== 0) scr.scrollTop = 0;
        });
      }
    } catch (e2) {}

    /*
     * ============ URL ?state= → data-state（通用机制） ============
     *
     * 设计稿靠 `<html data-state="X">` + CSS 切各种子态（连接页的
     * webdav/smb、刮削的 setup/running/done、网盘的 rename 弹层…）。
     * 设计台自己有 stateScript() 读 ?state= 写到 data-state，
     * 但我们的 App 内联时没有这步 —— 于是点「添加 WebDAV/SMB」
     * 跳到 connect.html?state=webdav，页面却停在默认 connect 态，
     * 弹出了夸克登录。
     *
     * 这里补上同一机制：读 URL 的 state，校验它是 dsh-states 声明过的值，
     * 再写进 data-state。一处修复所有带 dsh-states 的页。
     */
    try {
      var qs = window.__QUERY__ || location.search.replace(/^\?/, '');
      var st = new URLSearchParams(qs).get('state');
      if (st && /^[A-Za-z0-9_-]{1,32}$/.test(st)) {
        var metaStates = q('meta[name="dsh-states"]');
        var declared = (metaStates && metaStates.getAttribute('content') || '')
          .split(/[,，;；\n]+/)
          .map(function (x) { return (x.trim().split(/[:：]/)[0] || '').trim(); });
        if (!declared.length || declared.indexOf(st) >= 0) {
          document.documentElement.setAttribute('data-state', st);
          window.__dshState = st;
        }
      }
    } catch (e) {}

    var m = q('meta[name="viewport"]');
    if (!m) {
      m = document.createElement('meta');
      m.name = 'viewport';
      document.head.appendChild(m);
    }
    m.content = 'width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no';

    var theme = document.documentElement.getAttribute('data-theme') || 'indigo';
    if (hasBridge()) {
      try {
        /* 渲染用解析后的主题：跟随系统 → indigo / dark（tokens.css 无 system 规则） */
        var resolved = AndroidBridge.getResolvedTheme && AndroidBridge.getResolvedTheme();
        if (resolved) theme = resolved;
      } catch (e) {}
    }
    document.documentElement.setAttribute('data-theme', theme);
    /* 单选勾选仍用用户原始选择（「跟随系统」要勾在它自己身上） */
    var selected = theme;
    if (hasBridge()) {
      try {
        var chosen = AndroidBridge.getTheme();
        if (chosen) selected = chosen;
      } catch (e) {}
    }
    var radioId = THEME_INPUT_MAP[selected];
    var radio = radioId ? document.getElementById(radioId) : null;
    if (radio) radio.checked = true;
  }

  function emptyState(host, text) {
    if (!host) return;
    host.innerHTML = '';
    var e = document.createElement('div');
    e.className = 'so-empty';
    e.textContent = text;
    host.appendChild(e);
  }

  function fmtBytes(b) {
    if (!b || b <= 0) return '';
    var tb = b / 1099511627776;
    if (tb >= 1) return tb.toFixed(2);
    var gb = b / 1073741824;
    return gb.toFixed(gb >= 10 ? 0 : 1);
  }

  function fmtFileSize(b) {
    if (!b || b <= 0) return '';
    if (b >= 1073741824) {
      var gb = b / 1073741824;
      return gb.toFixed(gb >= 10 ? 1 : 2) + ' GB';
    }
    if (b >= 1048576) return (b / 1048576).toFixed(0) + ' MB';
    if (b >= 1024) return (b / 1024).toFixed(0) + ' KB';
    return b + ' B';
  }

  /**
   * 画海报块（背景图 + 角标）。
   *
   * 重建卡片和**原地更新**共用这一份 —— 刮削过程中元信息陆续到位，
   * 海报从占位渐变变成真图、评分角标冒出来，两处各写一遍必然走样。
   */
  function paintPoster(p, w) {
    var img = '';
    if (hasBridge()) {
      try { img = AndroidBridge.imageUrl(w.posterPath || '', 'small'); } catch (e) {}
    }
    /*
     * 用 `background` 简写一次设完。
     *
     * 不能「先设 backgroundImage 再 background = '' 清占位渐变」——
     * `background` 是简写属性，赋值会把 backgroundImage/Size/Position
     * 一起重置，结果海报图被自己清掉（踩过）。
     */
    p.style.background = img
      ? 'url("' + img + '") center / cover no-repeat'
      : 'linear-gradient(160deg,#3A1A4A,#1A0B22)';

    /* 角标整体重画：刮削前没有评分，补完才有 */
    [].slice.call(p.querySelectorAll('.badge')).forEach(function (b) { b.remove(); });
    if (w.sourceCount > 1) {
      var b1 = document.createElement('span');
      b1.className = 'badge badge-accent';
      b1.textContent = w.sourceCount + '\u7248';
      p.appendChild(b1);
    }
    if (w.voteAverage > 0) {
      var b2 = document.createElement('span');
      b2.className = 'badge badge-score';
      b2.textContent = w.voteAverage.toFixed(1);
      p.appendChild(b2);
    }
  }

  /** 卡片副标题（年份 · 集数 / 电影）。 */
  function cardSubText(w) {
    var bits = [];
    if (w.year) bits.push(w.year);
    if (w.episodeCount > 0) bits.push(w.episodeCount + ' \u96c6');
    else if (w.isMovie) bits.push('\u7535\u5f71');
    return bits.join(' \u00b7 ');
  }

  /**
   * 原地更新一张已有的卡片。
   *
   * 只改图、角标、文字，**不动 DOM 结构** —— 滚动位置和已解码的图都保住。
   * 刮削补元信息时会反复刷新海报墙，重建 DOM 会让横向轨跳回开头、图闪一下。
   */
  function updateCard(card, w) {
    var p = card.querySelector('.poster');
    if (p) paintPoster(p, w);
    var t = card.querySelector('.t');
    if (t) t.textContent = w.title || '';
    var s = card.querySelector('.s');
    if (s) s.textContent = cardSubText(w);
  }

  function posterCard(w, cls) {
    var a = document.createElement('a');
    a.className = cls || 'gcard';
    /*
     * 记下这部作品的 id。
     *
     * 刮削补元信息时会反复重绘海报墙 —— 靠它判断「还是不是同一批作品」，
     * 是的话原地更新图片/文字，不重建 DOM（否则滚动位置会被重置、图会闪）。
     */
    if (w.tmdbId && w.tmdbId > 0) a.dataset.tmdb = String(w.tmdbId);
    if (w.tmdbId && w.tmdbId > 0) {
      a.href = 'detail.html?work=' + w.tmdbId;
    } else if (w.sources && w.sources[0] && w.sources[0].dirFid) {
      a.href = 'javascript:void(0)';
      a.addEventListener('click', function (ev) {
        ev.preventDefault();
        if (hasBridge()) {
          try { AndroidBridge.play(w.sources[0].dirFid, w.title || ''); } catch (e) {}
        }
      });
    } else {
      a.href = 'javascript:void(0)';
    }

    var p = document.createElement('div');
    p.className = 'poster';
    paintPoster(p, w);
    a.appendChild(p);

    var t = document.createElement('div');
    t.className = 't';
    t.textContent = w.title || '';
    a.appendChild(t);

    var s = document.createElement('div');
    s.className = 's';
    s.textContent = cardSubText(w);
    a.appendChild(s);
    return a;
  }

  function cleanFakes() {
    qa('a[href^="#"]').forEach(function (a) {
      var href = a.getAttribute('href') || '';
      if (href === '#') return;
      if (/^#(play|e\d+|p\d+|ep\d+)$/i.test(href)) {
        a.removeAttribute('href');
        a.style.cursor = 'default';
        a.setAttribute('aria-disabled', 'true');
      }
    });
    var statNums = qa('.stats .stat .n');
    if (statNums.length) {
      var allZero = statNums.every(function (n) { return n.textContent === '0'; });
      if (allZero) {
        var host = q('.stats');
        if (host) host.style.display = 'none';
      }
    }
  }

  ensureViewportAndTheme();
  window.__depth__ = isRoot(window.__PAGE__ || location.pathname) ? 0 : 1;
  syncDepth();

  if (!window.__soBridgeEvents) {
    window.__soBridgeEvents = true;

    document.addEventListener('click', function (e) {
      var a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
      if (!a) return;
      var href = a.getAttribute('href') || '';
      if (!href || href.charAt(0) === '#' || href.indexOf('javascript:') === 0) return;
      if (href.indexOf('http') === 0) return;
      if (a.hasAttribute('data-bridge-manual')) return;

      e.preventDefault();
      if (a.hasAttribute('data-back') && hasBridge() && AndroidBridge.goBack) {
        try {
          AndroidBridge.goBack(href);
          return;
        } catch (err) {}
      }

      window.__depth__ = isRoot(href) ? 0 : 1;
      syncDepth();
      if (hasBridge()) {
        try { AndroidBridge.navigate(href); return; } catch (err2) {}
      }
      location.href = href;
    }, true);

    document.addEventListener('change', function (e) {
      var t = e.target;
      if (!t || t.type !== 'radio' || t.name !== 'theme' || !t.id) return;
      var v = INPUT_THEME_MAP[t.id];
      if (!v) return;
      if (hasBridge()) {
        try { AndroidBridge.setTheme(v); } catch (err) {}
      }
      /*
       * 跟随系统不能直接把 data-theme 设成 system —— tokens.css 没有
       * 这个规则，会落回默认墨青。用 bridge 同步解析成 indigo / dark。
       */
      var applied = v;
      if (hasBridge()) {
        try {
          /* 传 v 而不是读当前 mode：setTheme 异步入队，此刻 mode 还是旧值 */
          var r = AndroidBridge.getResolvedTheme && AndroidBridge.getResolvedTheme(v);
          if (r) applied = r;
        } catch (err) {}
      }
      document.documentElement.setAttribute('data-theme', applied);
    }, true);
  }

  /*
   * 登录成功的通用处理。
   *
   * 独立 Activity 登录回来，页面不重载 —— 网盘页/媒体库页正开着时
   * 会一直显示未登录的空态。这里收到原生推送后直接重载当前页，
   * 让页面脚本按新的账号态重新渲染（比逐页写刷新逻辑干净）。
   *
   * connect.html 自己定义了 __onLoginResult（切「连接成功」态），
   * 由 pages/connect.js 覆盖，不会走到这里。
   */
  if (!window.__onLoginResult) {
    window.__onLoginResult = function (json) {
      var a;
      try { a = JSON.parse(json); } catch (e) { return; }
      if (!a || !a.ok || !a.loggedIn) return;
      var page = window.__PAGE__ || '';
      /* 这些页依赖账号态渲染，重载一次即可拿到最新数据 */
      if (page === 'drive.html' || page === 'home.html' || page === 'drive-files.html') {
        try { AndroidBridge.navigate(page); } catch (e2) { location.reload(); }
      }
    };
  }

  window.SoBridge = {
    q: q,
    qa: qa,
    page: function () { return pageName(location.pathname); },
    /*
     * loadDataWithBaseURL 下 location.search 是空的，页面参数由原生
     * 注入到 window.__QUERY__。所有页面脚本统一从这里读参数。
     */
    query: function () {
      return new URLSearchParams(window.__QUERY__ || location.search.replace(/^\?/, ''));
    },
    hasBridge: hasBridge,
    fmtBytes: fmtBytes,
    fmtFileSize: fmtFileSize,
    emptyState: emptyState,
    posterCard: posterCard,
    updateCard: updateCard,
    cleanFakes: cleanFakes
  };
})();
