(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  function railByLabel(label) {
    var rails = B.qa('section.rail');
    for (var i = 0; i < rails.length; i++) {
      var head = rails[i].querySelector('.rail-head, .rail-title, h2, h3, header') || rails[i];
      var txt = (head.textContent || '').trim();
      if (txt.indexOf(label) === 0 || txt.indexOf(label) >= 0) return rails[i];
    }
    return null;
  }

  /**
   * 填充一个横排。
   *
   * ## 同一批作品就原地更新，不重建 DOM
   *
   * 刮削补元信息时这个函数会被反复调用（每补完一部就来一次）。
   * 每次都 `removeChild` + `appendChild` 的话：
   *   · 横向轨的滚动位置跳回开头
   *   · 已加载的海报重新解码，闪一下
   *
   * 所以先看「是不是还是这一批」——数量和 tmdbId 序列都对得上，
   * 就只改图/角标/文字（[SoBridge.updateCard]）；对不上才重建。
   */
  function fillRailSection(section, works) {
    if (!section) return;
    var box = section.querySelector('.rail-track, .rail-scroll, .scroll-x, .rail-body') || section;
    var firstCard = box.querySelector('a.mini, a.gcard, .mini, .gcard');
    if (!firstCard) return;

    var parent = firstCard.parentNode;
    var live = [].slice.call(parent.children).filter(function (n) {
      return n.matches && n.matches('a.mini, a.gcard, .mini, .gcard');
    });

    /* —— 同一批作品：原地更新 —— */
    var same = works && works.length > 0 && live.length === works.length;
    if (same) {
      for (var i = 0; i < works.length; i++) {
        var cardId = live[i].dataset ? live[i].dataset.tmdb : null;
        var want = works[i].tmdbId && works[i].tmdbId > 0 ? String(works[i].tmdbId) : null;
        if (cardId !== want) { same = false; break; }
      }
    }
    if (same) {
      works.forEach(function (w, k) { B.updateCard(live[k], w); });
      var cntSame = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
      if (cntSame) cntSame.textContent = String(works.length);
      return;
    }

    /* —— 不是同一批：清掉重建 —— */
    live.forEach(function (n) { parent.removeChild(n); });
    [].slice.call(parent.children).forEach(function (n) {
      if (n.matches && n.matches('.empty-only, .so-empty')) parent.removeChild(n);
    });

    if (!works || !works.length) {
      B.emptyState(parent, '\u8fd9\u4e2a\u5206\u7c7b\u4e0b\u8fd8\u6ca1\u6709\u5185\u5bb9');
      var c0 = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
      if (c0) c0.textContent = '0';
      return;
    }

    works.forEach(function (w) {
      var card = B.posterCard(w, 'mini');
      /* 长按 → 操作菜单（重新识别 / 手动纠错） */
      bindWorkLongPress(card, w);
      parent.appendChild(card);
    });
    var cnt = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
    if (cnt) cnt.textContent = String(works.length);
  }

  /**
   * 拉一次目录数据，重绘首页的四个横排。
   *
   * 抽成函数是因为它要被反复调用 —— 刮削过程中每补完一条元信息
   * 前端就会收到状态推送，那时就把已经拿到的海报显示出来
   * （而不是等整轮刮削结束）。
   *
   * 重绘本身是**原地更新**（见 [fillRailSection]），
   * 所以反复调用不会让横向轨跳回开头、也不会让已加载的图闪。
   */
  function renderHomeRails() {
    if (B.page() !== 'home.html') return;
    try {
      var cat = JSON.parse(AndroidBridge.catalog());
      if (!cat || !cat.ok) return;
      fillRailSection(railByLabel('\u5267\u96c6'), cat.tvShows);
      fillRailSection(railByLabel('\u7535\u5f71'), cat.movies);
      fillRailSection(railByLabel('\u7efc\u827a'), cat.variety);
      fillRailSection(railByLabel('\u5176\u4ed6'), cat.others);
    } catch (e) {}
  }

  /**
   * 节流版重绘。
   *
   * 一轮刮削会推几十上百次状态（每部作品一次）。
   * 每次都全量重拉 catalog 再重绘，既浪费又会让滚动卡顿 ——
   * 收成「最多每 600ms 画一次」，观感上还是连续冒出来的。
   */
  var railRefreshTimer = null;
  function scheduleRailRefresh(delayMs) {
    if (railRefreshTimer) return;
    railRefreshTimer = setTimeout(function () {
      railRefreshTimer = null;
      renderHomeRails();
    }, typeof delayMs === 'number' ? delayMs : 600);
  }

  var page = B.page();

  if (page === 'home.html') {
    renderHomeRails();

    try {
      var h = JSON.parse(AndroidBridge.hero());
      var hero = B.q('.hero');
      if (hero) {
        if (!h || !h.ok) {
          hero.style.display = 'none';
        } else {
          var bgUrl = AndroidBridge.imageUrl(h.backdropPath || '', 'backdrop');
          if (bgUrl) {
            var img = B.q('.hero-img', hero);
            if (img) {
              img.style.backgroundImage = 'url("' + bgUrl + '")';
              img.style.backgroundSize = 'cover';
              img.style.backgroundPosition = 'center';
            }
          }
          var titleEl = hero.querySelector('.hero-title, .hero-body h2, .hero-body h1, h2, h1');
          if (titleEl) titleEl.textContent = h.title || '';

          var kicker = B.q('.hero-kicker', hero);
          if (kicker) {
            kicker.textContent = h.hasProgress
              ? ('\u4e0a\u6b21\u770b\u5230 ' + Math.max(1, Math.round(h.positionMs / 60000)) + ' \u5206\u949f\u524d')
              : '\u70b9\u51fb\u5f00\u59cb\u89c2\u770b';
          }

          var meta = B.q('.hero-meta', hero);
          if (meta) {
            var bits = [];
            if (h.year) bits.push(String(h.year));
            if (h.episodeCount > 0) bits.push('\u5168 ' + h.episodeCount + ' \u96c6');
            if (h.hasProgress && h.resumeEpisode > 0) {
              bits.push('\u770b\u5230 E' + h.resumeEpisode);
              if (h.episodeCount > h.resumeEpisode) {
                bits.push('\u8fd8\u5269 ' + (h.episodeCount - h.resumeEpisode) + ' \u96c6');
              }
            }
            meta.textContent = bits.join(' \u00b7 ');
          }

          var badge = B.q('.hero-badge', hero);
          if (badge) {
            if (h.resumeEpisode > 0 && h.episodeCount > 0) {
              badge.textContent = '\u7b2c ' + h.resumeEpisode + ' \u96c6 / ' + h.episodeCount;
            } else {
              badge.style.display = 'none';
            }
          }

          var fill = B.q('.hero-progress i, .progress-line i', hero);
          if (fill) {
            var pct = (h.durationMs > 0 && h.positionMs > 0)
              ? Math.min(100, h.positionMs / h.durationMs * 100) : 0;
            fill.style.width = pct + '%';
          }

          hero.href = 'detail.html?work=' + h.tmdbId;
          var cta = B.q('.hero-cta', hero);
          if (cta) {
            cta.href = 'detail.html?work=' + h.tmdbId;
          }
        }
      }
    } catch (e2) {}

    /* ==================== 刮削 ====================
     *
     * 设计稿的「开始刮削」只是 `<a href="home.html?state=running">`，
     * 切个静态态就完了。真实要调后端 ScrapeRunner.start()，
     * 进度由原生推回 window.__onScrapeState。
     */
    var startBtn = B.q('.scrape-sheet .sheet-actions .btn-fill');
    if (startBtn) {
      startBtn.removeAttribute('href');
      startBtn.style.cursor = 'pointer';
      startBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        /*
         * 刮削要读网盘，必须先有登录态。
         * 未登录就切 running 会永远卡在「正在识别」（后端根本没启动）——
         * 这里先查账号，未登录直接引导去连接，不切态。
         */
        var acc = null;
        try { acc = JSON.parse(AndroidBridge.account()); } catch (e0) {}
        if (!acc || !acc.ok || !acc.loggedIn) {
          try { AndroidBridge.navigate('connect.html?state=connect'); } catch (e1) {}
          return;
        }
        /* 读选中的模式 radio（设计稿已按 ScrapeMode 的两种做好） */
        var mode = 'native';
        var aiInp = B.q('#mode-ai');
        if (aiInp && aiInp.checked) mode = 'ai';
        document.documentElement.setAttribute('data-state', 'running');
        try { AndroidBridge.startScrape(mode); } catch (e) {}
      });
    }

    /*
     * 进度条右侧的按钮。
     *
     * 跑的时候是「停止」（真取消后端任务）；完成后任务已经结束，
     * cancel 没有意义 —— 必须变成「关闭」把条收起来，
     * 否则它永远挂在底部，用户点 ✕ 也关不掉。
     */
    var stopBtn = B.q('.scrape-bar .mini-x');
    if (stopBtn) {
      stopBtn.removeAttribute('href');
      stopBtn.style.cursor = 'pointer';
      stopBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        var phase = document.documentElement.getAttribute('data-state');
        if (phase === 'done' || phase === 'idle') {
          /* 已完成 / 已空闲：只是收起提示条 */
          dismissScrapeBar();
        } else {
          try { AndroidBridge.cancelScrape(); } catch (e) {}
        }
      });
    }

    /* 订阅真实刮削状态 */
    try { AndroidBridge.subscribeScrape(); } catch (e) {}
  }

  /* 收起底部刮削提示条（完成态点 ✕ 或自动超时都走这里） */
  function dismissScrapeBar() {
    var root = document.documentElement;
    if (root.getAttribute('data-state') === 'done') {
      root.setAttribute('data-state', 'idle');
    }
    var bar = B.q('.scrape-bar');
    if (bar) bar.style.display = 'none';
    if (window.__scrapeDoneTimer) {
      clearTimeout(window.__scrapeDoneTimer);
      window.__scrapeDoneTimer = null;
    }
    /*
     * 告诉后端「这个终态我看过了」。
     *
     * 不确认的话 Done 是粘性的 —— 从别的 Tab 切回媒体库时
     * subscribeScrape() 又收到 Done，提示条重新冒出来，
     * 用户会看到「刮削完成」反复出现，永远消不掉。
     */
    try { AndroidBridge.ackScrape(); } catch (e) {}
  }

  /* 刮削状态回调：原生推进度，页面照实渲染 */
  window.__onScrapeState = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) return;
    var root = document.documentElement;
    var bar = B.q('.scrape-bar');

    if (d.phase === 'idle') {
      /*
       * 后端空闲时不要把「用户主动打开的面板」打回 idle。
       *
       * 点右上角「刮削」会带 ?state=setup 重载本页，紧接着
       * subscribeScrape() 收到后端的 idle 状态 —— 若直接
       * setAttribute('idle')，刚打开的面板立刻被关掉，
       * 表现就是「点刮削没反应」。
       */
      var cur = root.getAttribute('data-state');
      if (cur === 'setup') return;
      root.setAttribute('data-state', 'idle');
      return;
    }
    if (d.phase === 'failed' || d.phase === 'cancelled') {
      root.setAttribute('data-state', 'idle');
      if (d.text) {
        var note = B.q('.scrape-bar .s');
        if (note) note.textContent = d.text;
      }
      return;
    }
    if (d.phase === 'done') {
      root.setAttribute('data-state', 'done');
      var t1 = B.q('.scrape-bar .lbl-done');
      if (t1) t1.textContent = '\u522e\u524a\u5b8c\u6210' + (d.works > 0 ? ' \u00b7 \u65b0\u589e ' + d.works + ' \u90e8\u4f5c\u54c1' : '');
      var s1 = B.q('.scrape-bar .lbl-run.done-sub, .scrape-bar .s.lbl-done');
      if (s1) s1.textContent = d.text || '\u5df2\u66f4\u65b0\u5a92\u4f53\u5e93';
      /*
       * 结束这一轮就立刻按最终数据重绘一次。
       *
       * 刮削过程中是节流的（见 [scheduleRailRefresh]），
       * 最后一次节流可能还没跑到就结束了 —— 这里补一次，
       * 保证用户看到的是刮削后的完整结果，不用手动刷新页面。
       */
      if (railRefreshTimer) {
        clearTimeout(railRefreshTimer);
        railRefreshTimer = null;
      }
      renderHomeRails();
      /*
       * 完成提示自动收起。
       *
       * 刮削是后台任务，完成后进度条没有继续留着的理由 ——
       * 早先它永远挂在底部，右侧 ✕ 还绑着 cancelScrape（任务已结束，
       * 点了没反应），用户只能重启 App。给 4 秒看清结果再收起。
       */
      if (window.__scrapeDoneTimer) clearTimeout(window.__scrapeDoneTimer);
      window.__scrapeDoneTimer = setTimeout(dismissScrapeBar, 4000);
      return;
    }

    /* running / proposing */
    root.setAttribute('data-state', d.phase === 'proposing' ? 'setup' : 'running');
    /*
     * 流式输出：刮削进行中就按已拿到的数据重绘。
     *
     * 后端每补完一条元信息就推一次状态（`fillMissingMeta` 的进度回调），
     * 这时 `catalog()` 里那部作品的海报/评分已经有了 ——
     * 立刻画出来，用户看到海报一张张冒出来，而不是干等进度条。
     *
     * 节流 600ms：一轮刮削可能推上百次，不节流会卡。
     */
    if (d.phase === 'running') scheduleRailRefresh();
    /* 重新开跑时取消上一轮的「完成自动收起」 */
    if (window.__scrapeDoneTimer) {
      clearTimeout(window.__scrapeDoneTimer);
      window.__scrapeDoneTimer = null;
    }
    var barEl = B.q('.scrape-bar');
    if (barEl) barEl.style.display = '';
    if (!bar) return;
    var label = B.q('.scrape-bar .t.lbl-run');
    if (label) label.textContent = d.label || '\u6b63\u5728\u8bc6\u522b';
    var sub = B.q('.scrape-bar .s.lbl-run');
    if (sub) sub.textContent = d.text || '';
    var fill = B.q('.scrape-bar .track i');
    if (fill && typeof d.percent === 'number') fill.style.width = d.percent + '%';
  };

  if (page === 'all-tv.html' || page === 'all-movie.html' || page === 'all-variety.html') {
    try {
      var cAll = JSON.parse(AndroidBridge.catalog());
      var list = null;
      if (cAll && cAll.ok) {
        list = page === 'all-tv.html' ? cAll.tvShows
          : page === 'all-movie.html' ? cAll.movies
          : cAll.variety;
      }
      var grid = B.q('.grid');
      var cntEl = B.q('.page-head .cnt');
      if (cntEl && list) cntEl.textContent = String(list.length);
      if (grid) {
        if (list && list.length) {
          grid.innerHTML = '';
          list.forEach(function (w) { grid.appendChild(B.posterCard(w, 'gcard')); });
        } else {
          B.emptyState(grid, '\u8fd9\u4e2a\u5206\u7c7b\u4e0b\u8fd8\u6ca1\u6709\u5185\u5bb9\n\u53bb\u300c\u7f51\u76d8\u300d\u91cc\u522e\u524a\u4e00\u6b21\u8bd5\u8bd5');
        }
      }
    } catch (e3) {}
  }

  if (page === 'other.html') {
    try {
      var cOther = JSON.parse(AndroidBridge.others());
      var gridO = B.q('.grid');
      var cntO = B.q('.page-head .cnt');
      if (cntO && cOther && cOther.ok) cntO.textContent = String(cOther.total || (cOther.items ? cOther.items.length : 0));
      if (gridO) {
        if (cOther && cOther.ok && cOther.items && cOther.items.length) {
          gridO.innerHTML = '';
          cOther.items.forEach(function (w) { gridO.appendChild(B.posterCard(w, 'gcard')); });
        } else {
          B.emptyState(gridO, '\u8fd8\u6ca1\u6709\u975e\u5f71\u89c6\u89c6\u9891\n\u5a92\u4f53\u5e93\u626b\u5230\u7684\u5176\u4ed6\u89c6\u9891\u4f1a\u51fa\u73b0\u5728\u8fd9\u91cc');
        }
      }
    } catch (e4) {}
  }

  /* ============================================================
     长按海报 → 操作菜单 → 重新识别 / 手动纠错

     机制照抄重构前的 MediaLibraryPage：
     长按海报 → 弹操作菜单 → 菜单里选动作。
     弹层用 data-state 切（不进返回栈，关掉还是原来那一屏）。
     ============================================================ */

  var LONG_PRESS_MS = 550;
  var curWork = null;      /* 当前操作的作品 */
  var curWorkMeta = null;  /* 作品元信息 */

  function workMenuState(s) {
    document.documentElement.setAttribute('data-state', s);
  }

  function openWorkMenu(w) {
    curWork = w;
    curWorkMeta = w;
    var title = B.q('[data-slot="menu-title"]');
    if (title) title.textContent = w.title || '';
    var sub = B.q('[data-slot="menu-sub"]');
    if (sub) {
      sub.textContent = '当前识别：TMDB ' + (w.tmdbId || 0) +
        ' · ' + ((w.sources ? w.sources.length : 0)) + ' 个资源';
    }
    workMenuState('menu');
  }

  function closeWorkMenu() {
    curWork = null;
    workMenuState('idle');
  }

  function bindWorkLongPress(el, w) {
    var timer = null;
    var fired = false;

    function clear() {
      if (timer) { clearTimeout(timer); timer = null; }
    }

    el.addEventListener('touchstart', function () {
      fired = false;
      clear();
      timer = setTimeout(function () {
        fired = true;
        openWorkMenu(w);
      }, LONG_PRESS_MS);
    }, { passive: true });

    ['touchend', 'touchcancel', 'touchmove'].forEach(function (ev) {
      el.addEventListener(ev, clear, { passive: true });
    });

    /* 长按后的 click 要吞掉，否则会误进详情页 */
    el.addEventListener('click', function (ev) {
      if (fired) {
        fired = false;
        ev.preventDefault();
        ev.stopPropagation();
      }
    }, true);

    el.addEventListener('contextmenu', function (ev) {
      ev.preventDefault();
      openWorkMenu(w);
    });
  }

  /* ---------- 手动纠错面板 ---------- */

  function openCorrectPanel() {
    if (!curWork) return;
    var sub = B.q('[data-slot="correct-sub"]');
    if (sub) {
      sub.textContent = '当前：TMDB ' + (curWork.tmdbId || 0) +
        ' · ' + (curWork.sources ? curWork.sources.length : 0) + ' 个资源';
    }
    var kw = document.getElementById('correct-keyword');
    if (kw) kw.value = curWork.title || '';
    var res = B.q('[data-slot="correct-results"]');
    if (res) res.innerHTML = '';
    var err = B.q('[data-slot="correct-err"]');
    if (err) { err.textContent = ''; err.classList.remove('show'); }
    workMenuState('correct');
  }

  function correctErr(msg) {
    var err = B.q('[data-slot="correct-err"]');
    if (!err) return;
    err.textContent = msg;
    err.classList.add('show');
  }

  /* 原生回调：TMDB 候选 */
  window.__onCorrectSearch = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    var res = B.q('[data-slot="correct-results"]');
    if (!res) return;
    res.innerHTML = '';
    if (!d || !d.ok) {
      correctErr((d && d.error) || '\u641c\u7d22\u5931\u8d25');
      return;
    }
    var items = d.items || [];
    if (!items.length) {
      correctErr('\u6ca1\u641c\u5230\uff0c\u6362\u4e2a\u5173\u952e\u8bcd\u8bd5\u8bd5');
      return;
    }
    items.forEach(function (c) {
      var row = document.createElement('div');
      row.className = 'correct-result';
      row.innerHTML = '<div><div class="cr-t"></div><div class="cr-s"></div></div>';
      row.querySelector('.cr-t').textContent = c.title || '';
      row.querySelector('.cr-s').textContent =
        (c.typeLabel || '') + ' · ' + (c.year || '?') + ' · ' + (c.id || '');
      row.addEventListener('click', function () {
        try {
          AndroidBridge.correctRebind(curWork.tmdbId, c.id, c.title || '', c.mediaType || 3);
        } catch (e) {}
      });
      res.appendChild(row);
    });
  };

  /* 原生回调：纠错 / 重新识别的结果 */
  window.__onCorrectResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      workMenuState('idle');
      /* 改完要重新拉媒体库，海报墙得反映出来 */
      try { AndroidBridge.navigate('home.html'); } catch (e) { location.reload(); }
    } else {
      correctErr((d && d.error) || '\u64cd\u4f5c\u5931\u8d25');
    }
  };

  window.__onRescanResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      workMenuState('idle');
      try { AndroidBridge.navigate('home.html'); } catch (e) { location.reload(); }
    } else {
      workMenuState('menu');
      correctErr((d && d.error) || '\u91cd\u65b0\u8bc6\u522b\u5931\u8d25');
    }
  };

  /* ---------- 菜单与面板的按钮 ---------- */

  var rescanBtn = B.q('[data-action="rescan"]');
  if (rescanBtn) {
    rescanBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (!curWork) return;
      try { AndroidBridge.rescanWork(curWork.tmdbId); } catch (e) {}
    });
  }

  var correctBtn = B.q('[data-action="correct"]');
  if (correctBtn) {
    correctBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      openCorrectPanel();
    });
  }

  var correctSearchBtn = B.q('[data-action="correct-search"]');
  if (correctSearchBtn) {
    correctSearchBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var kw = document.getElementById('correct-keyword');
      var q = kw ? kw.value.trim() : '';
      if (!q) { correctErr('\u8f93\u5165\u7247\u540d'); return; }
      var err = B.q('[data-slot="correct-err"]');
      if (err) { err.textContent = ''; err.classList.remove('show'); }
      try { AndroidBridge.correctSearch(q); } catch (e) {}
    });
  }

  var correctCloseBtn = B.q('[data-action="correct-close"]');
  if (correctCloseBtn) {
    correctCloseBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      workMenuState('idle');
    });
  }

  /* 改分类 */
  B.qa('.cat-chip').forEach(function (chip) {
    chip.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (!curWork) return;
      var cat = chip.getAttribute('data-cat');
      if (cat === 'other') {
        try { AndroidBridge.correctMoveOther(curWork.tmdbId); } catch (e) {}
      } else {
        try { AndroidBridge.correctCategory(curWork.tmdbId, cat); } catch (e) {}
      }
    });
  });

  /* 点遮罩关掉弹层 */
  B.qa('.work-menu, .correct-panel').forEach(function (mask) {
    mask.addEventListener('click', function (ev) {
      /* 点面板内部不关 */
      if (ev.target !== mask) return;
      workMenuState('idle');
    });
  });

  B.cleanFakes();
})();

