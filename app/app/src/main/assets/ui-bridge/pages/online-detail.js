/*
 * 在线作品详情页：展示用户自己的观看记录 + 每集进度（精确到分钟）。
 * 数据来自 AndroidBridge.onlineWorkDetail(workId)。
 */
(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;
  var root = document.documentElement;
  var q = B.query();
  var workId = (q.get('id') || '').trim();
  var work = null;
  var episodes = [];

  function fmtMin(ms) {
    /* 和后端 totalMinutes 同口径（整数分钟向下取），避免同集两处显示不一致 */
    var m = Math.floor(ms / 60_000);
    if (m < 60) return m + ' 分钟';
    return Math.floor(m / 60) + ' 小时 ' + (m % 60) + ' 分';
  }

  /* 站点 kind 有 8 种，前端统一映射成中文 */
  var KIND_CN = {
    movie: '电影', series: '剧集', anime: '动漫', variety: '综艺',
    documentary: '纪录片', short: '短剧', sports: '体育', adult: '其他'
  };

  function render() {
    if (!work) return;
    /*
     * 每个 slot 先取到局部变量再判空。
     *
     * ## 真机 bug（Master 报「某些片子 NullPointer」）
     *
     * 早先全是 `B.q(...).textContent = ...` 裸解引用：
     * 页面重建时骨架还没解析完、或某个 slot 在该态下被隐藏移除，
     * 第一个找不到的就直接抛，整页白屏（setLoading 也到不了）。
     *
     * 现在缺谁跳谁，页面其余部分照常渲染，绝不整页崩。
     */
    function el(sel) { return B.q(sel); }

    root.setAttribute('data-state', work.kind === 'movie' ? 'movie' : 'tv');
    /* 沉浸海报轮播：TMDB 匹配到的多张头图，横向 scroll-snap */
    var track = el('[data-slot="od-gallery"]');
    var dots = el('[data-slot="od-dots"]');
    var slides = (work.gallery || []).filter(Boolean);
    if (!slides.length && work.posterUrl) slides = [work.posterUrl];
    if (track) {
      track.innerHTML = '';
      if (!slides.length) {
        var ph = document.createElement('div'); ph.className = 'od-slide ph'; track.appendChild(ph);
      } else {
        slides.forEach(function (url) {
          var s = document.createElement('div');
          s.className = 'od-slide';
          s.style.backgroundImage = 'url("' + url + '")';
          track.appendChild(s);
        });
      }
    }
    if (dots) {
      dots.innerHTML = '';
      if (slides.length > 1) {
        slides.forEach(function (_, i) {
          var d = document.createElement('i'); if (i === 0) d.className = 'on'; dots.appendChild(d);
        });
        /* 滚动时更新指示点（用已取到的 track，不再重查） */
        var dotEls = [].slice.call(dots.children);
        if (track) track.addEventListener('scroll', function () {
          var idx = Math.round(track.scrollLeft / track.clientWidth);
          dotEls.forEach(function (d, i) { d.className = i === idx ? 'on' : ''; });
        });
      }
    }
    var titleEl = el('[data-slot="od-title"]');
    if (titleEl) titleEl.textContent = work.title;
    var meta = el('[data-slot="od-meta"]');
    if (meta) {
      meta.innerHTML = '';
      var bits = [String(work.year || ''), work.area || '', work.language || '', KIND_CN[work.kind] || '剧集'];
      if (work.score) bits.unshift('★ ' + work.score);
      if (work.heatScore) bits.push('热度 ' + work.heatScore);
      bits.filter(Boolean).forEach(function (t, i) {
        if (i) { var s = document.createElement('span'); s.className = 'dot-sep'; meta.appendChild(s); }
        var span = document.createElement('span');
        if (String(t).indexOf('★') === 0) span.className = 'od-score';
        span.textContent = t;
        meta.appendChild(span);
      });
    }

    /* 类型标签 */
    var tagsEl = el('[data-slot="od-tags"]');
    if (tagsEl) {
      tagsEl.innerHTML = '';
      (work.classes || []).forEach(function (t) {
        var s = document.createElement('span'); s.textContent = t; tagsEl.appendChild(s);
      });
    }
    /* 简介 */
    var overviewEl = el('[data-slot="od-overview"]');
    var moreBtn = el('[data-slot="od-more-btn"]');
    var toggle = el('#od-syn-toggle');
    if (overviewEl) overviewEl.textContent = work.synopsis || '';
    if (toggle) toggle.checked = false;  /* 每次渲染重置为收起 */
    /*
     * 只有真被 3 行截断时才显示「展开」（Master：如有省略的部分要能展开）。
     * 填完文本后量 scrollHeight > clientHeight 就是有省略。
     */
    if (moreBtn && overviewEl) {
      moreBtn.classList.toggle('show',
        !!work.synopsis && overviewEl.scrollHeight > overviewEl.clientHeight + 1);
    }
    /* 演职员 */
    var creditsEl = el('[data-slot="od-credits"]');
    if (creditsEl) {
      creditsEl.innerHTML = '';
      (work.credits || []).slice(0, 12).forEach(function (c) {
        var d = document.createElement('div'); d.className = 'od-credit';
        var av = document.createElement('div'); av.className = 'av';
        if (c.avatarUrl) {
          var img = document.createElement('img'); img.src = c.avatarUrl; img.alt = ''; av.appendChild(img);
        } else {
          av.textContent = (c.name || '?').slice(0, 1);
        }
        var role = document.createElement('div'); role.className = 'role'; role.textContent = c.role;
        var name = document.createElement('div'); name.className = 'name'; name.textContent = c.name;
        d.appendChild(av); d.appendChild(role); d.appendChild(name); creditsEl.appendChild(d);
      });
    }

    /* 继续观看条：定位第一个未看完的集 */
    var resume = episodes.find(function (e) { return !e.finished && e.positionMs > 0; })
      || episodes.find(function (e) { return !e.finished; });
    var resumeEl = el('[data-slot="od-resume"]');
    if (resumeEl) {
      if (resume && work.kind !== 'movie') {
        resumeEl.style.display = 'flex';
        var rt1 = el('[data-slot="od-resume-t1"]');
        var rt2 = el('[data-slot="od-resume-t2"]');
        if (rt1) rt1.textContent = '继续播放 · 第 ' + (resume.index + 1) + ' 集';
        if (rt2) rt2.textContent =
          '已看 ' + resume.watchedMinutes + ' 分钟 / 共 ' + resume.totalMinutes + ' 分钟';
        resumeEl.onclick = function () { play(resume.index); };
      } else {
        resumeEl.style.display = 'none';
      }
    }

    /* 电影：直接播放按钮 */
    var moviePlayEl = el('[data-slot="od-movie-play"]');
    if (moviePlayEl) moviePlayEl.onclick = function () {
      if (episodes.length) play(episodes[0].index);
      else AndroidBridge.onlineManifest(workId); /* 兜底：还没 manifest 时取一次 */
    };

    /* 剧集列表 */
    var epCountEl = el('[data-slot="od-ep-count"]');
    if (epCountEl) epCountEl.textContent = episodes.length + ' 集';
    var list = el('[data-slot="od-ep-list"]');
    if (!list) return;
    list.innerHTML = '';
    episodes.forEach(function (ep) {
      var row = document.createElement('div');
      row.className = 'ep-row' + (ep.finished || ep.positionMs > 0 ? ' watched' : '');
      var idx = document.createElement('div');
      idx.className = 'ep-idx';
      idx.textContent = ep.index + 1;
      row.appendChild(idx);

      var main = document.createElement('div');
      main.className = 'ep-main';
      var name = document.createElement('div');
      name.className = 'ep-name';
      name.textContent = ep.name;
      main.appendChild(name);
      var time = document.createElement('div');
      time.className = 'ep-time';
      time.textContent = ep.finished
        ? ('已看完 · ' + fmtMin(ep.durationMs))
        : (ep.positionMs > 0
            ? ('已看 ' + fmtMin(ep.positionMs) + ' / 共 ' + fmtMin(ep.durationMs))
            : ('未观看 · 共 ' + fmtMin(ep.durationMs)));
      main.appendChild(time);
      if (ep.durationMs > 0) {
        var bar = document.createElement('div');
        bar.className = 'ep-bar';
        var fill = document.createElement('i');
        var pct = ep.finished ? 100 : Math.round(ep.positionMs * 100 / ep.durationMs);
        fill.style.width = Math.min(100, pct) + '%';
        bar.appendChild(fill);
        main.appendChild(bar);
      }
      row.appendChild(main);

      var ico = document.createElement('div');
      ico.className = 'ep-ico';
      ico.innerHTML = ep.finished
        ? '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"><path d="m5 13 4 4L19 7"/></svg>'
        : '<svg width="18" height="18" viewBox="0 0 24 24" fill="currentColor"><path d="M8 5v14l11-7z"/></svg>';
      row.appendChild(ico);

      row.addEventListener('click', function () { play(ep.index); });
      list.appendChild(row);
    });
  }

  /* 播放某集：先拿线路，再 playOnline（带完整元数据写历史） */
  function play(index) {
    AndroidBridge.onlineManifest(workId);
    pendingIndex = index;
  }
  var pendingIndex = 0;

  window.__onOnlineManifest = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) return;
    var line = (d.lines && d.lines[0]) ? d.lines[0].key : '';
    if (!line) return;
    var meta = JSON.stringify({
      title: work ? work.title : '',
      kind: work ? work.kind : 'series',
      year: work ? work.year : 0,
      area: work ? work.area : '',
      posterUrl: work ? work.posterUrl : '',
      backdropUrl: work ? work.backdropUrl : '',
      score: work ? work.score : 0,
      language: work ? work.language : '',
      synopsis: work ? work.synopsis : '',
      heatScore: work ? work.heatScore : 0,
      classes: work ? (work.classes || []) : [],
      credits: work ? (work.credits || []) : [],
      /* 真实总集数从 manifest 取（详情页 episodes 只含有进度的集，不能用） */
      epTotal: (d.episodes || []).length,
      episodes: (d.episodes || []).map(function (e) {
        return { index: e.index, name: e.name };
      }),
      /* 从详情页进播放，返回要回这里而不是搜索主页 */
      fromDetail: true,
    });
    AndroidBridge.playOnline(workId, pendingIndex, line, meta);
  };

  /* ==================== 取数态 ====================
   *
   * 这个页面的数据是**异步**拿的（onlineWorkDetail 走回调）。
   * 数据到达前，DOM 里只有设计稿骨架 —— 它不能带任何作品名。
   *
   * ## 真机 bug（Master 报「打开任何一个海报都先弹谷雨」）
   *
   * 设计稿原来把「谷雨」写死在 od-title、把「上次看到第 1 集」写死在
   * od-resume 里。异步期间用户看到的就是别人的片名和别人的进度，
   * 等数据回来才换成自己的 —— 看起来像"先显示一部错的片，再变成对的"。
   *
   * 更糟的是回调里 `if (!d.ok) return;` 直接退出：
   * 取数失败时假数据**永久留在屏幕上**，用户以为这部片叫谷雨。
   *
   * 现在：进页面立刻置为「正在加载…」，成功才渲染，失败给真实错误。
   */
  var loadingEl = null;
  function setLoading(on, errMsg) {
    if (!loadingEl) loadingEl = B.q('[data-slot="od-loading"]');
    if (!loadingEl) return;
    if (errMsg) {
      loadingEl.textContent = errMsg;
      loadingEl.hidden = false;
      return;
    }
    loadingEl.textContent = on ? '\u6b63\u5728\u52a0\u8f7d\u2026' : '';
    loadingEl.hidden = !on;
  }

  /* 详情数据（异步，带每集分钟进度） */
  window.__onOnlineWorkDetail = function (json) {
    var d;
    try {
      d = JSON.parse(json);
    } catch (e) {
      setLoading(false, '\u6570\u636e\u8bfb\u53d6\u5931\u8d25');
      return;
    }
    if (!d || !d.ok) {
      setLoading(false, (d && d.error) || '\u6ca1\u53d6\u5230\u8fd9\u90e8\u4f5c\u54c1\u7684\u8be6\u60c5');
      return;
    }
    work = d;
    episodes = d.episodes || [];
    /*
     * render() 放 try/finally：它要碰十几个 slot，任何一个缺失都可能抛。
     * 一旦抛了而 setLoading(false) 没执行，用户就永远停在「正在加载…」——
     * 比原来的假数据更难查（假数据至少看得出是错的）。
     */
    try {
      render();
    } finally {
      setLoading(false);
    }
  };

  if (workId) {
    setLoading(true);
    AndroidBridge.onlineWorkDetail(workId);
  } else {
    setLoading(false, '\u7f3a\u5c11\u4f5c\u54c1\u53c2\u6570');
  }

  /*
   * 上滑收起海报手势 —— 直接复用媒体库详情页方案（detail.js 同款）。
   * 只监听 hero，返回键排除，横向意图让位给海报轮播；
   * 最多收到 1/3 屏，松手定格当前值（rAF 后恢复过渡，避免闪跳）。
   */
  (function () {
    var hero = B.q('.od-hero');
    var screen = B.q('.screen');
    if (!hero || !screen) return;
    var startY = 0, startX = 0, startCollapse = 0, dragging = false, maxCollapse = 0;
    var heroFullH = hero.offsetHeight || 520;

    function computeMax() {
      var screenH = screen.clientHeight || 844;
      return Math.max(0, heroFullH - screenH / 3);
    }
    function setCollapse(px) { screen.style.setProperty('--hero-collapse', px + 'px'); }

    function onStart(e) {
      if (e.touches.length !== 1) return;
      if (e.target.closest && e.target.closest('.hero-back')) return;
      maxCollapse = computeMax();
      startY = e.touches[0].clientY;
      startX = e.touches[0].clientX;
      startCollapse = parseFloat(screen.style.getPropertyValue('--hero-collapse')) || 0;
      dragging = true;
      screen.classList.add('collapsing');
    }
    function onMove(e) {
      if (!dragging || e.touches.length !== 1) return;
      var dy = startY - e.touches[0].clientY;
      var dx = Math.abs(e.touches[0].clientX - startX);
      if (dx > Math.abs(dy)) return;  /* 横向优先，不抢轮播 */
      setCollapse(Math.max(0, Math.min(maxCollapse, startCollapse + dy)));
      if (Math.abs(dy) > 4 && e.cancelable) e.preventDefault();
    }
    function onEnd() {
      if (!dragging) return;
      dragging = false;
      var current = parseFloat(screen.style.getPropertyValue('--hero-collapse')) || 0;
      setCollapse(current);
      void hero.offsetHeight;  /* 强制布局，锁定过渡起点 */
      requestAnimationFrame(function () { screen.classList.remove('collapsing'); });
    }
    hero.addEventListener('touchstart', onStart, { passive: true });
    hero.addEventListener('touchmove', onMove, { passive: false });
    hero.addEventListener('touchend', onEnd, { passive: true });
    hero.addEventListener('touchcancel', onEnd, { passive: true });
  })();
})();
