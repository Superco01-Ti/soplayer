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
  var VIDEO_SVG =
    '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
    'stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">' +
    '<rect x="2" y="4" width="20" height="16" rx="2.5"/>' +
    '<path d="m10 9 5 3-5 3z" fill="currentColor" stroke="none"/></svg>';
  var FOLDER_SVG =
    '<svg width="22" height="22" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
    'stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round">' +
    '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/></svg>';

  var thumbHolders = {};
  var otherThumbObserver = null;

  function scheduleOtherThumb(fid, holder) {
    if (!fid || !holder) return;
    thumbHolders[fid] = holder;
    if (holder.querySelector('.other-thumb')) return;
    if (typeof IntersectionObserver !== 'undefined') {
      if (!otherThumbObserver) {
        otherThumbObserver = new IntersectionObserver(function (entries) {
          entries.forEach(function (entry) {
            if (!entry.isIntersecting) return;
            otherThumbObserver.unobserve(entry.target);
            var f = entry.target.dataset.thumbFid;
            if (f && !entry.target.dataset.thumbRequested) {
              entry.target.dataset.thumbRequested = '1';
              try { AndroidBridge.thumbnail(f); } catch (e) {}
            }
          });
        }, { rootMargin: '140px' });
      }
      holder.dataset.thumbFid = fid;
      otherThumbObserver.observe(holder);
    } else if (!holder.dataset.thumbRequested) {
      holder.dataset.thumbRequested = '1';
      try { AndroidBridge.thumbnail(fid); } catch (e) {}
    }
  }

  window.__onThumb = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.fid || !d.data) return;
    var holder = thumbHolders[d.fid];
    if (!holder || !holder.parentNode || holder.querySelector('.other-thumb')) return;
    var img = document.createElement('img');
    img.className = 'other-thumb';
    img.src = 'data:image/jpeg;base64,' + d.data;
    img.alt = '';
    holder.classList.add('has-thumb');
    holder.appendChild(img);
  };

  function otherCard(o, cls) {
    var a = document.createElement('a');
    a.className = cls || 'gcard';
    a.dataset.otherFid = o.fid || '';
    if (o.isDir) {
      a.href = 'drive-files.html?src=' + encodeURIComponent(o.sourceId || 'quark') +
        '&fid=' + encodeURIComponent(o.fid || '0') +
        '&name=' + encodeURIComponent(o.name || '') + '&reset=1';
    } else {
      a.href = 'javascript:void(0)';
      a.addEventListener('click', function (ev) {
        ev.preventDefault();
        var src = o.sourceId || 'quark';
        try {
          if (AndroidBridge.playFrom) {
            AndroidBridge.playFrom(o.fid, o.name || '', false, src);
          } else {
            AndroidBridge.play(o.fid, o.name || '', false);
          }
        } catch (e) {}
      });
    }

    var p = document.createElement('div');
    p.className = 'poster placeholder';
    p.innerHTML = o.isDir ? FOLDER_SVG : VIDEO_SVG;
    if (!o.isDir && (!o.sourceId || o.sourceId === 'quark')) {
      scheduleOtherThumb(o.fid, p);
    }
    a.appendChild(p);

    var t = document.createElement('div');
    t.className = 't';
    t.textContent = o.name || '';
    a.appendChild(t);

    var s = document.createElement('div');
    s.className = 's';
    s.textContent = o.isDir ? '\u6587\u4ef6\u5939' : (B.fmtFileSize(o.size) || '\u89c6\u9891');
    a.appendChild(s);

    bindLongPress(a, function () { openOtherClaimPanel(o); });
    return a;
  }

  function loadOtherMedia() {
    try {
      var res = JSON.parse(AndroidBridge.otherMedia());
      if (res && res.ok) return res;
    } catch (e) {}
    return null;
  }

  function fillOtherRail(section) {
    if (!section) return;
    var om = loadOtherMedia();
    var items = (om && om.items) ? om.items : [];
    var total = om ? (om.total || items.length) : 0;

    var box = section.querySelector('.rail-track, .rail-scroll, .scroll-x, .rail-body') || section;
    var firstCard = box.querySelector('a.mini, a.gcard, .mini, .gcard');
    var parent = firstCard ? firstCard.parentNode : box;
    var live = [].slice.call(parent.children).filter(function (n) {
      return n.matches && n.matches('a.mini, a.gcard, .mini, .gcard');
    });

    var preview = items.slice(0, 40);
    var same = preview.length > 0 && live.length === preview.length;
    if (same) {
      for (var i = 0; i < preview.length; i++) {
        if ((live[i].dataset && live[i].dataset.otherFid) !== (preview[i].fid || '')) {
          same = false;
          break;
        }
      }
    }
    var cntEl = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
    if (cntEl) cntEl.textContent = String(total);
    if (same) return;

    live.forEach(function (n) { parent.removeChild(n); });
    [].slice.call(parent.children).forEach(function (n) {
      if (n.matches && n.matches('.empty-only, .so-empty')) parent.removeChild(n);
    });

    if (!preview.length) {
      B.emptyState(parent, '\u8fd8\u6ca1\u6709\u975e\u5f71\u89c6\u89c6\u9891\n\u7f51\u76d8\u4e2d\u672a\u5f52\u7c7b\u6216\u964d\u7ea7\u7684\u89c6\u9891\u4f1a\u51fa\u73b0\u5728\u8fd9\u91cc');
      return;
    }

    preview.forEach(function (o) {
      parent.appendChild(otherCard(o, 'mini'));
    });
  }

  function renderOtherGrid() {
    if (B.page() !== 'other.html') return;
    var om = loadOtherMedia();
    var items = (om && om.items) ? om.items : [];
    var total = om ? (om.total || items.length) : 0;
    var gridO = B.q('.grid');
    var cntO = B.q('.page-head .cnt');
    if (cntO) cntO.textContent = String(total);
    if (!gridO) return;
    thumbHolders = {};
    if (items.length) {
      gridO.innerHTML = '';
      items.forEach(function (o) { gridO.appendChild(otherCard(o, 'gcard')); });
    } else {
      B.emptyState(gridO, '\u8fd8\u6ca1\u6709\u975e\u5f71\u89c6\u89c6\u9891\n\u7f51\u76d8\u4e2d\u672a\u5f52\u7c7b\u6216\u964d\u7ea7\u7684\u89c6\u9891\u4f1a\u51fa\u73b0\u5728\u8fd9\u91cc');
    }
  }

  function renderHomeRails() {
    if (B.page() !== 'home.html') return;
    try {
      var cat = JSON.parse(AndroidBridge.catalog());
      if (cat && cat.ok) {
        fillRailSection(railByLabel('\u5267\u96c6'), cat.tvShows);
        fillRailSection(railByLabel('\u7535\u5f71'), cat.movies);
        fillRailSection(railByLabel('\u7efc\u827a'), cat.variety);
      }
    } catch (e) {}
    fillOtherRail(railByLabel('\u5176\u4ed6'));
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
      /* 分类页同样按节流重绘（函数内部自己判断是不是分类页） */
      renderAllGrid();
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

    /*
     * 右上角「刮削」入口。
     *
     * ## 为什么必须拦
     *
     * 设计稿里它是 `<a href="home.html?state=setup">` —— 可点原型靠导航
     * 换状态。但 home.html 是 root tab，运行时这个 href 会被当成**整页重载**，
     * 重载后 state 参数又没人读，表现就是「点了没反应」。
     *
     * 这里在 **capture 阶段**拦掉：既阻止 bridge 的 a[href] 处理，
     * 也阻止浏览器默认导航，然后直接把 data-state 切到 setup 打开面板。
     * 用 capture 是因为 bridge 的监听挂在冒泡阶段，晚了就被抢走。
     */
    (function () {
      var entry = B.q('.scrape-entry');
      if (!entry) return;
      entry.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();
        document.documentElement.setAttribute('data-state', 'setup');
      }, true);
    })();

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
        /*
         * TMDB 凭证校验（提示弹窗）
         *
         * 没配、或填的东西不是有效的 v3 key / v4 token，
         * 就弹「尚未配置或配置错 TMDB」，不切 running、不启动刮削 ——
         * 否则用户只会看到「正在识别」卡住，不知道原因。
         * 判据在原生 ScrapeConfig.looksValid，这里只负责弹窗。
         */
        var ready = true;
        try { ready = AndroidBridge.tmdbReady() !== false; } catch (eT) {}
        if (!ready) {
          document.documentElement.setAttribute('data-state', 'tmdb-missing');
          return;
        }
        /*
         * 识别方式已从本面板迁到设置页 —— 不再读这里的 radio
         * （元素已删），后端会从 ScrapeMode 持久化值读取用户的选择。
         * 传空串仅为兼容旧签名，后端忽略它。
         */
        document.documentElement.setAttribute('data-state', 'running');
        try { AndroidBridge.startScrape(''); } catch (e) {}
      });
    }

    /* 面板里显示当前识别方式（从设置页的持久化值读） */
    (function () {
      var label = B.q('[data-slot="scrape-mode-label"]');
      if (!label) return;
      var mode = '';
      try {
        var st = JSON.parse(AndroidBridge.settings());
        mode = (st && st.scrapeMode) || '';
      } catch (e) {}
      label.textContent = mode === 'ai' ? 'AI 刮削' : '原生刮削';
    })();

    /*
     * 刮削面板的「取消」与遮罩：关掉面板回到常态。
     *
     * ## 真机 bug（Master 报「取消点不动」）
     *
     * 设计稿里这两个都是纯链接：
     *   <a class="scrape-mask" href="home.html?state=idle">
     *   <a class="btn-sub" href="home.html?state=idle">取消</a>
     * 靠导航关闭面板 —— 那是可点原型的做法。真机上：
     *   · 点它触发导航，但 App 的页面切换要走桥，这种 href 到不了
     *   · 就算到了，L490 那段「后端 idle 时保护 setup 面板」的逻辑
     *     会把刚切到的 idle 又按回去
     * 所以两个都点了没反应。
     *
     * 正确做法和「开始刮削」一致：拿掉 href，自己接管点击，直接切 data-state。
     * 面板开合是本页状态，不该产生导航（也不该进返回栈）。
     */
    (function () {
      var sheet = B.q('.scrape-sheet');
      var cancelBtn = B.q('.scrape-sheet .sheet-actions .btn-sub')
        || (sheet && sheet.querySelector('.btn-sub'));
      var maskEl = B.q('.scrape-mask');

      function closeSheet(ev) {
        if (ev) {
          ev.preventDefault();
          ev.stopPropagation();
        }
        document.documentElement.setAttribute('data-state', 'idle');
      }

      [cancelBtn, maskEl].forEach(function (el) {
        if (!el) return;
        /*
         * ## 为什么必须打 data-bridge-manual（这才是点不动的真因）
         *
         * bridge-core.js L293 有个 document 级 click 委托：任何 a[href]
         * 都会被它接住并调 AndroidBridge.navigate(href)。
         *
         * 我在元素上挂了 capture 监听并 preventDefault —— 但那只挡浏览器
         * 默认行为，**挡不住 bridge 的 navigate**（它在冒泡阶段照样跑）。
         * 于是点「取消」实际发生的是「导航到 home.html?state=idle」：
         * 页面重载，data-state 回到默认，看起来就是"没反应"。
         *
         * data-bridge-manual 是 bridge 自己提供的跳过开关（L299），
         * 打了它，bridge 就不接管这个元素。这是唯一正确的解法。
         */
        el.setAttribute('data-bridge-manual', '');
        el.removeAttribute('href');
        el.style.cursor = 'pointer';
        el.addEventListener('click', closeSheet, true);
      });

      /* 兜底：面板内任何 .btn-sub 的点击都走同一个关闭逻辑 */
      if (sheet && !sheet.__closeBound) {
        sheet.__closeBound = true;
        sheet.addEventListener('click', function (ev) {
          var t = ev.target;
          if (t && t.closest && t.closest('.btn-sub')) closeSheet(ev);
        });
      }
    })();

    /* TMDB 未配置提示：点遮罩 / 稍后再说 → 回常态（不进返回栈） */
    B.qa('[data-action="tmdb-alert-close"]').forEach(function (el) {
      el.addEventListener('click', function (ev) {
        ev.preventDefault();
        document.documentElement.setAttribute('data-state', 'idle');
      });
    });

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

  /* ==================== AI 提议确认面板 ====================
   *
   * AI 刮削跑完会推 proposing 状态，带一组「哪几个目录该合并成一部作品」
   * 的提议。这里渲染成可勾选的列表，用户接受后写绑定。
   *
   * ## 默认勾选规则
   *
   * · TMDB 已验证（tmdbId>0）且把握度 ≥ 0.6 → 默认勾选
   * · 未验证 / 低把握 → 默认不勾，让用户自己看
   *
   * 未验证的提议后端不会落盘（tmdbId 为 0 没东西可写），
   * 所以"勾了也无害"，但仍默认不勾，避免误导。
   */
  var pendingProposals = [];

  function esc2(s) {
    return String(s == null ? '' : s)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;');
  }

  function renderProposals(list) {
    pendingProposals = list || [];
    var box = B.q('[data-slot="propose-list"]');
    var sum = B.q('[data-slot="propose-sum"]');
    if (!box) return;

    var root = document.documentElement;
    /* 没有提议 → 直接走空态，连面板都不用开 */
    if (!pendingProposals.length) {
      box.innerHTML = '<div class="propose-empty">' +
        '<div class="ico">' +
        '<svg width="24" height="24" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="m5 12 5 5L20 7"/></svg></div>' +
        '<h3>没有需要整理的目录</h3>' +
        '<p>规则识别已经处理完当前范围的资源，AI 没找到需要合并、改绑或拆开的目录。</p>' +
        '</div>';
      if (sum) sum.textContent = '本次 AI 没有找到需要整理的目录。';
      root.setAttribute('data-propose-empty', '1');
      return;
    }
    root.removeAttribute('data-propose-empty');

    var verifiedN = 0;
    pendingProposals.forEach(function (p, i) {
      var kind = p.kind || 'merge';
      /*
       * 默认勾选：
       * · 合并（merge）—— 已验证且把握度高才默认勾
       * · 改绑 / 拆开是**破坏性**的，一律默认不勾，让用户逐条确认
       */
      var ok = kind === 'merge' && p.verified && (p.confidence >= 0.6);
      if (ok) verifiedN++;

      var members = (p.members || []).map(function (m) {
        /* 当前绑定状态：未绑 / 已绑同一部 / 已绑别的（会改绑） */
        var from = '';
        if (!m.currentTmdbId) {
          from = '未绑定';
        } else if (m.currentTmdbId === p.tmdbId) {
          from = '已绑定';
        } else {
          from = '已绑：' + (m.currentTitle || ('TMDB ' + m.currentTmdbId));
        }
        return '<div class="pp-mem"><i>·</i><b>' + esc2(m.name) + '</b>' +
          '<span class="pp-from">' + esc2(from) + '</span></div>';
      }).join('');

      var willRebind = (p.members || []).some(function (m) {
        return m.currentTmdbId > 0 && m.currentTmdbId !== p.tmdbId;
      });
      var conf = Math.round((p.confidence || 0) * 100);
      var lowConf = conf < 60;

      /* 动作类型徽章 + 标题：三种提议的语义完全不同，必须一眼分清 */
      var kindBadge = '';
      var title = p.groupName;
      if (kind === 'rebind') {
        kindBadge = '<span class="pp-badge act-rebind">改绑</span>';
      } else if (kind === 'ungroup') {
        kindBadge = '<span class="pp-badge act-ungroup">拆开</span>';
        title = '拆开 ' + (p.members || []).length + ' 个目录';
      } else {
        kindBadge = '<span class="pp-badge">合并 ' + (p.members || []).length + ' 个目录</span>';
      }

      box.insertAdjacentHTML('beforeend',
        '<div class="pp-item' + (ok ? ' on' : '') + '" data-idx="' + i + '">' +
        '<div class="pp-chk"></div>' +
        '<div class="pp-body">' +
        '<div class="pp-head">' +
        '<span class="pp-name">' + esc2(title) + '</span>' +
        kindBadge +
        (kind === 'ungroup'
          ? ''
          : (p.verified
              ? '<span class="pp-badge ok">TMDB 已验证</span>'
              : '<span class="pp-badge">未验证</span>')) +
        (willRebind && kind === 'merge' ? '<span class="pp-badge warn">会改绑</span>' : '') +
        '</div>' +
        '<div class="pp-members">' + members + '</div>' +
        '<div class="pp-reason">' + esc2(p.reason || '') +
        ' 把握度<span class="pp-conf' + (lowConf ? ' low' : '') + '">' + conf + '%</span>' +
        (ok ? '' : '，默认不勾选') +
        '</div></div></div>');
    });

    if (sum) {
      sum.textContent = '找到了 ' + pendingProposals.length +
        ' 组可整理的目录。确认后写入媒体库，不删任何文件。';
    }
    refreshAcceptLabel();
  }

  /* 勾选交互（事件委托，重绘后依然有效） */
  (function () {
    var list = B.q('[data-slot="propose-list"]');
    if (!list || list.dataset.bound) return;
    list.dataset.bound = '1';
    list.addEventListener('click', function (ev) {
      var item = ev.target.closest ? ev.target.closest('.pp-item') : null;
      if (!item) return;
      item.classList.toggle('on');
      refreshAcceptLabel();
    });
  })();

  function selectedIdx() {
    var out = [];
    B.qa('.pp-item.on').forEach(function (el) {
      var i = parseInt(el.getAttribute('data-idx'), 10);
      if (!isNaN(i)) out.push(i);
    });
    return out;
  }

  function refreshAcceptLabel() {
    var btn = B.q('[data-action="propose-accept"]');
    if (!btn) return;
    var n = selectedIdx().length;
    btn.textContent = n > 0 ? ('\u63a5\u53d7\u9009\u4e2d\u9879\uff08' + n + '\uff09') : '\u6ca1\u6709\u9009\u4e2d\u9879';
    btn.style.opacity = n > 0 ? '' : '.5';
  }

  /* 接受 / 忽略 / 关闭 */
  (function () {
    var accept = B.q('[data-action="propose-accept"]');
    if (accept && !accept.dataset.bound) {
      accept.dataset.bound = '1';
      accept.addEventListener('click', function (ev) {
        ev.preventDefault();
        var idx = selectedIdx();
        if (!idx.length) return;
        var r = null;
        try { r = JSON.parse(AndroidBridge.acceptProposals(idx.join(','))); } catch (e) {}
        closePropose();
        if (r && r.ok) {
          /* 写完了 → 让媒体库按新绑定重绘 */
          renderHomeRails();
          renderAllGrid();
        }
      });
    }

    var reject = B.q('[data-action="propose-reject"]');
    if (reject && !reject.dataset.bound) {
      reject.dataset.bound = '1';
      reject.addEventListener('click', function (ev) {
        ev.preventDefault();
        try { AndroidBridge.rejectProposals(); } catch (e) {}
        closePropose();
      });
    }

    var mask = B.q('[data-action="propose-close"]');
    if (mask && !mask.dataset.bound) {
      mask.dataset.bound = '1';
      mask.addEventListener('click', function (ev) {
        ev.preventDefault();
        /* 点遮罩等同忽略：不写任何东西，但也别让用户以为已接受 */
        try { AndroidBridge.rejectProposals(); } catch (e) {}
        closePropose();
      });
    }
  })();

  function closePropose() {
    document.documentElement.setAttribute('data-state', 'idle');
    pendingProposals = [];
    var box = B.q('[data-slot="propose-list"]');
    if (box) box.innerHTML = '';
  }

  /*
   * 补一次「主动拉取」—— 修推送丢失。
   *
   * ## 为什么需要（真机 bug）
   *
   * subscribeScrape() 的调用点在前面（面板初始化那段），
   * 而 window.__onScrapeState 是在**这之后**才定义的。
   * 后端收到订阅会立刻推当前状态，那时函数还不存在，
   * evalCallback 找不到目标 → 这次推送静默丢掉。
   *
   * 后果：刮削中途失败，后端早已进 Failed 态，页面却一直停在
   * 「正在识别文件 57/126」不动 —— 用户以为还在跑，其实早结束了。
   *
   * 这里在函数定义好之后主动拉一次当前状态，补上那一次。
   * 语义与推送完全一致，复用同一个处理函数。
   */
  function pullScrapeStateOnce() {
    try {
      var json = AndroidBridge.scrapeStateNow();
      if (json && window.__onScrapeState) window.__onScrapeState(json);
    } catch (e) {}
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
      /*
       * 失败/取消：**复用 done 态的可见进度条**来显示原因。
       *
       * ## 为什么不能设 idle（真机 bug）
       *
       * 早先这里直接 `data-state = idle`，而 .scrape-bar 只在
       * running / done 下 display:block —— 设 idle 等于把提示条
       * 整个藏起来。下一行写进 .s 的失败原因根本没人看得见，
       * 用户只看到进度条突然消失，不知道是成功还是失败。
       *
       * 现在走 done 态的可见条，文案换成失败原因，4 秒后自动收起。
       */
      root.setAttribute('data-state', 'done');
      var tF = B.q('.scrape-bar .lbl-done');
      if (tF) {
        tF.textContent = d.phase === 'cancelled' ? '\u5df2\u53d6\u6d88\u522e\u524a' : '\u522e\u524a\u6ca1\u5b8c\u6210';
      }
      var sF = B.q('.scrape-bar .lbl-run.done-sub, .scrape-bar .s.lbl-done');
      if (sF) sF.textContent = d.text || '\u53ef\u4ee5\u518d\u8bd5\u4e00\u6b21';
      /* 隐藏进度条轨道：失败没有「进度」可言，留着像卡住 */
      var trackF = B.q('.scrape-bar .track');
      if (trackF) trackF.style.display = 'none';
      if (window.__scrapeDoneTimer) clearTimeout(window.__scrapeDoneTimer);
      window.__scrapeDoneTimer = setTimeout(dismissScrapeBar, 6000);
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
      /* 分类页补一次最终重绘 —— 和首页一样，刮完不用手动刷新 */
      renderAllGrid();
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

    /*
     * AI 提议态：独立分支渲染确认面板。
     *
     * ## 为什么不能像早先那样直接切回 setup
     *
     * 早先这里写的是 `proposing ? 'setup' : 'running'` —— 收到提议
     * 就把刮削面板弹回去，提议内容一个字不展示、也没有确认动作。
     * 用户看到的现象是「AI 跑了很久，然后什么都没有」，
     * 提议只活在内存里，下次刮削就被清掉，那一轮等于白跑。
     *
     * 现在单独进 proposing 态，把每条提议画出来让用户勾选。
     */
    if (d.phase === 'proposing') {
      root.setAttribute('data-state', 'proposing');
      renderProposals(d.proposals || []);
      return;
    }

    /* running */
    root.setAttribute('data-state', 'running');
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
    /* 开跑时恢复进度轨道 —— 上一轮失败时把它隐藏过 */
    (function () {
      var tr = B.q('.scrape-bar .track');
      if (tr) tr.style.display = '';
    })();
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

  /*
   * 分类页（全部剧集 / 电影 / 综艺）渲染。
   *
   * 抽成函数是为了让刮削状态回调也能重绘 —— 早先只有首页订阅
   * __onScrapeState，分类页停在进来那一刻的数据，用户刮完切过去
   * 看到的是旧列表（要么缺新片、要么海报还是空的）。
   */
  function renderAllGrid() {
    if (page !== 'all-tv.html' && page !== 'all-movie.html' && page !== 'all-variety.html') return;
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

  renderAllGrid();
  /*
   * 分类页也要订阅刮削状态。
   *
   * 订阅动作原本只在 home.html 分支里做 —— 结果分类页虽然写了
   * __onScrapeState 处理函数，却永远收不到推送，刮削时的重绘
   * 根本不会触发。用户切到「全部剧集」看的是进页那一刻的旧列表。
   */
  if (page === 'all-tv.html' || page === 'all-movie.html' || page === 'all-variety.html') {
    try { AndroidBridge.subscribeScrape(); } catch (e) {}
  }

  if (page === 'other.html') {
    renderOtherGrid();
  }

  /* ============================================================
     长按海报 → 操作菜单 → 重新识别 / 手动纠错

     机制照抄重构前的 MediaLibraryPage：
     长按海报 → 弹操作菜单 → 菜单里选动作。
     弹层用 data-state 切（不进返回栈，关掉还是原来那一屏）。
     ============================================================ */

  var LONG_PRESS_MS = 550;
  var curWork = null;      /* 当前操作的作品 */
  var curOther = null;     /* 当前正在认领的「其他视频」条目 */

  function workMenuState(s) {
    document.documentElement.setAttribute('data-state', s);
  }

  function openWorkMenu(w) {
    curOther = null;
    curWork = w;
    var title = B.q('[data-slot="menu-title"]');
    if (title) title.textContent = w.title || '';
    var sub = B.q('[data-slot="menu-sub"]');
    if (sub) {
      sub.textContent = '\u5f53\u524d\u8bc6\u522b\uff1aTMDB ' + (w.tmdbId || 0) +
        ' \u00b7 ' + ((w.sources ? w.sources.length : 0)) + ' \u4e2a\u8d44\u6e90';
    }
    workMenuState('menu');
  }

  function bindLongPress(el, onTrigger) {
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
        onTrigger();
      }, LONG_PRESS_MS);
    }, { passive: true });

    ['touchend', 'touchcancel', 'touchmove'].forEach(function (ev) {
      el.addEventListener(ev, clear, { passive: true });
    });

    /* 长按后的 click 要吞掉，否则会误触发打开/播放 */
    el.addEventListener('click', function (ev) {
      if (fired) {
        fired = false;
        ev.preventDefault();
        ev.stopPropagation();
      }
    }, true);

    el.addEventListener('contextmenu', function (ev) {
      ev.preventDefault();
      onTrigger();
    });
  }

  function bindWorkLongPress(el, w) {
    bindLongPress(el, function () { openWorkMenu(w); });
  }

  function guessSearchTitle(raw) {
    return String(raw || '')
      .replace(/\.[a-zA-Z0-9]{2,5}$/, '')
      .replace(/[\._\[\]\(\)（）【】]+/g, ' ')
      .replace(/\b(2160p|1080p|720p|480p|4k|hdr|dv|x26[45]|h26[45]|hevc|web-?dl|blu-?ray|remux)\b.*$/i, '')
      .trim();
  }

  function bindCorrectPanelEvents(panel) {
    if (!panel || panel.dataset.bound) return;
    panel.dataset.bound = '1';

    var searchBtn = B.q('[data-action="correct-search"]', panel);
    if (searchBtn) {
      searchBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        var kw = document.getElementById('correct-keyword');
        var q = kw ? kw.value.trim() : '';
        if (!q) { correctErr('\u8f93\u5165\u7247\u540d'); return; }
        var err = B.q('[data-slot="correct-err"]', panel);
        if (err) { err.textContent = ''; err.classList.remove('show'); }
        try { AndroidBridge.correctSearch(q); } catch (e) {}
      });
    }

    var closeBtn = B.q('[data-action="correct-close"]', panel);
    if (closeBtn) {
      closeBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        curOther = null;
        workMenuState('idle');
      });
    }

    panel.addEventListener('click', function (ev) {
      if (ev.target !== panel) return;
      curOther = null;
      workMenuState('idle');
    });
  }

  function ensureCorrectPanel() {
    var existing = B.q('.correct-panel');
    if (existing) {
      bindCorrectPanelEvents(existing);
      return existing;
    }
    var host = B.q('.screen') || document.body;
    var panel = document.createElement('div');
    panel.className = 'correct-panel';
    panel.innerHTML =
      '<div class="correct-card">' +
      '<h2>\u8ba4\u9886\u4e3a\u5f71\u89c6</h2>' +
      '<div class="correct-sub" data-slot="correct-sub"></div>' +
      '<div class="correct-sec">' +
      '<div class="correct-sec-title">\u641c\u7d22 TMDB \u4f5c\u54c1\u5f52\u5165\u5a92\u4f53\u5e93</div>' +
      '<div class="correct-search-row">' +
      '<input class="correct-input" id="correct-keyword" type="text" placeholder="\u8f93\u5165\u7247\u540d">' +
      '<button class="correct-btn" data-action="correct-search">\u641c\u7d22</button>' +
      '</div>' +
      '<div class="correct-err" data-slot="correct-err"></div>' +
      '<div class="correct-results" data-slot="correct-results"></div>' +
      '</div>' +
      '<div style="display:flex;justify-content:flex-end;gap:var(--sp-2)">' +
      '<button class="correct-btn ghost" data-action="correct-close">\u53d6\u6d88</button>' +
      '</div></div>';
    host.appendChild(panel);
    bindCorrectPanelEvents(panel);
    return panel;
  }

  /* ---------- 手动纠错 / 「其他」认领面板 ---------- */

  function openCorrectPanel() {
    if (!curWork) return;
    curOther = null;
    var panel = ensureCorrectPanel();
    var h2 = B.q('h2', panel);
    if (h2) h2.textContent = '\u624b\u52a8\u7ea0\u9519';
    var catRow = B.q('.cat-row', panel);
    if (catRow && catRow.parentNode) catRow.parentNode.style.display = '';
    var sub = B.q('[data-slot="correct-sub"]', panel);
    if (sub) {
      sub.textContent = '\u5f53\u524d\uff1aTMDB ' + (curWork.tmdbId || 0) +
        ' \u00b7 ' + (curWork.sources ? curWork.sources.length : 0) + ' \u4e2a\u8d44\u6e90';
    }
    var kw = document.getElementById('correct-keyword');
    if (kw) kw.value = curWork.title || '';
    var res = B.q('[data-slot="correct-results"]', panel);
    if (res) res.innerHTML = '';
    var err = B.q('[data-slot="correct-err"]', panel);
    if (err) { err.textContent = ''; err.classList.remove('show'); }
    workMenuState('correct');
  }

  function openOtherClaimPanel(o) {
    if (!o || !o.fid) return;
    curWork = null;
    curOther = o;
    var panel = ensureCorrectPanel();
    var h2 = B.q('h2', panel);
    if (h2) h2.textContent = '\u8ba4\u9886\u4e3a\u5f71\u89c6';
    var catRow = B.q('.cat-row', panel);
    if (catRow && catRow.parentNode) catRow.parentNode.style.display = 'none';
    var sub = B.q('[data-slot="correct-sub"]', panel);
    if (sub) {
      sub.textContent = '\u300c' + (o.name || '') + '\u300d\n\u641c\u7d22\u6b63\u786e\u7684 TMDB \u4f5c\u54c1\uff0c\u79fb\u56de\u5a92\u4f53\u5e93';
    }
    var kw = document.getElementById('correct-keyword');
    if (kw) kw.value = guessSearchTitle(o.name) || o.name || '';
    var res = B.q('[data-slot="correct-results"]', panel);
    if (res) res.innerHTML = '';
    var err = B.q('[data-slot="correct-err"]', panel);
    if (err) { err.textContent = ''; err.classList.remove('show'); }
    workMenuState('correct');
  }

  function correctErr(msg) {
    var err = B.q('[data-slot="correct-err"]');
    if (!err) return;
    err.textContent = msg;
    err.classList.add('show');
  }

  /*
   * 纠错搜索的忙碌态。
   *
   * 搜 TMDB 要跨境往返，一两秒是常态。早先点完什么都不显示，
   * 用户只看到界面没动，会以为按钮坏了或者网络不通。
   * 这里换掉按钮文字并禁用，给一个明确的「在跑」信号，
   * 同时避免连点堆请求。
   */
  function correctBusy(on, text) {
    var btn = B.q('[data-action="correct-search"]');
    if (!btn) return;
    if (on) {
      if (!btn.getAttribute('data-idle-text')) {
        btn.setAttribute('data-idle-text', btn.textContent || '搜索');
      }
      btn.textContent = text || '搜索中…';
      btn.setAttribute('disabled', 'disabled');
      btn.style.opacity = '.6';
    } else {
      var back = btn.getAttribute('data-idle-text');
      if (back) btn.textContent = back;
      btn.removeAttribute('disabled');
      btn.style.opacity = '';
    }
  }

  /* 原生回调：TMDB 候选 */
  window.__onCorrectSearch = function (json) {
    /* 无论成功失败都要解除忙碌，否则按钮会永久卡在「搜索中」 */
    correctBusy(false);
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
      /*
       * 候选行加缩略图 + 导演：
       * 同名作品（如《奥德赛》1997 剧集 vs 2026 电影）光看名字分不出来，
       * 海报 + 导演一眼就能认出要认领哪个。
       */
      row.innerHTML =
        '<div class="cr-poster"></div>' +
        '<div class="cr-body"><div class="cr-t"></div><div class="cr-s"></div>' +
        '<div class="cr-dir"></div></div>';
      /* 海报：搜索结果自带 poster_path，用现成 imageUrl 拿缩略图 */
      var poster = row.querySelector('.cr-poster');
      if (poster && c.posterPath) {
        try {
          var img = AndroidBridge.imageUrl(c.posterPath, 'small');
          if (img) {
            poster.style.backgroundImage = 'url("' + img + '")';
            poster.style.backgroundSize = 'cover';
            poster.style.backgroundPosition = 'center';
          }
        } catch (e) {}
      }
      row.querySelector('.cr-t').textContent = c.title || '';
      row.querySelector('.cr-s').textContent =
        (c.typeLabel || '') + ' · ' + (c.year || '?') + ' · ' + (c.id || '');
      var dirEl = row.querySelector('.cr-dir');
      if (dirEl) {
        dirEl.textContent = c.director ? ('导演 · ' + c.director) : '';
        dirEl.style.display = c.director ? '' : 'none';
      }
      row.addEventListener('click', function () {
        try {
          if (curOther) {
            AndroidBridge.claimOther(curOther.fid, c.id, c.title || '', c.mediaType || 3);
          } else if (curWork) {
            AndroidBridge.correctRebind(curWork.tmdbId, c.id, c.title || '', c.mediaType || 3);
          }
        } catch (e) {}
      });
      res.appendChild(row);
    });
  };

  /* 原生回调：纠错 / 认领 / 重新识别的结果 */
  window.__onCorrectResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      curOther = null;
      curWork = null;
      workMenuState('idle');
      if (B.page() === 'other.html') {
        renderOtherGrid();
      } else {
        renderHomeRails();
      }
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
      /*
       * 失败要把原因显示在**看得见的地方**。
       *
       * 早先写 correctErr()，那是手动纠错面板的错误位 —— 面板没打开时
       * 用户什么也看不到，表现就是"点了没反应"。
       * 现在切到 done 态，底部进度条会显示，把原因写进它的说明行。
       */
      workMenuState('done');
      var msg = (d && d.error) || 'TMDB 信息补全失败';
      var note = B.q('.scrape-bar .s');
      if (note) note.textContent = msg;
      /* done 态的进度条几秒后自动收起（原有逻辑），这里只负责写文案 */
    }
  };

  /* ---------- 菜单与面板的按钮 ---------- */

  var rescanBtn = B.q('[data-action="rescan"]');
  if (rescanBtn) {
    rescanBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (!curWork) return;
      /*
       * 点完必须给即时反馈（真机 bug：Master 报「点了没反应」）。
       *
       * 早先这里只调了 AndroidBridge.rescanWork，什么都不做：
       *   · 成功 → 回调里 navigate('home.html') 重载，用户看到页面闪一下
       *   · 失败 → 回调里 correctErr(...)，但那写的是**手动纠错面板**的
       *     错误位，面板根本没打开，等于写到看不见的地方
       * 两头都没有"正在做事"的信号，表现就是点了个死按钮。
       *
       * 现在：切到 running 态让底部进度条出来（rescanWork 本来就会推
       * 进度），菜单收起。失败时进度条位置显示原因（见 __onRescanResult）。
       */
      workMenuState('running');
      try { AndroidBridge.rescanWork(curWork.tmdbId); } catch (e) {
        workMenuState('idle');
      }
    });
  }

  var correctBtn = B.q('[data-action="correct"]');
  if (correctBtn) {
    correctBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      openCorrectPanel();
    });
  }

  bindCorrectPanelEvents(B.q('.correct-panel'));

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

  /* 点遮罩关掉工作操作菜单 */
  var workMenuMask = B.q('.work-menu');
  if (workMenuMask) {
    workMenuMask.addEventListener('click', function (ev) {
      if (ev.target !== workMenuMask) return;
      workMenuState('idle');
    });
  }

  /* ---- 媒体库 / 在线播放历史 切换器 ---- */
  var libSwitch = B.q('#lib-switch');
  var libMenu = B.q('#lib-menu');
  if (libSwitch && libMenu) {
    libSwitch.addEventListener('click', function (ev) {
      ev.preventDefault();
      libMenu.classList.toggle('on');
    });
    B.qa('[data-view]', libMenu).forEach(function (btn) {
      btn.addEventListener('click', function (ev) {
        ev.preventDefault();
        if (btn.getAttribute('data-view') === 'online') {
          /* 在线播放历史是个人观看记录，不是新 Tab —— 共用媒体库入口 */
          AndroidBridge.navigate('online-history.html');
        }
        libMenu.classList.remove('on');
      });
    });
    document.addEventListener('click', function (ev) {
      if (libMenu && !libMenu.contains(ev.target) && ev.target !== libSwitch) {
        libMenu.classList.remove('on');
      }
    });
  }

  B.cleanFakes();

  /*
   * 所有函数都定义好了，补拉一次刮削状态。
   *
   * 放在最后是有意的：pullScrapeStateOnce 会调用
   * window.__onScrapeState，必须等它和它依赖的
   * renderHomeRails / renderAllGrid / dismissScrapeBar 全部就绪。
   */
  pullScrapeStateOnce();
})();

