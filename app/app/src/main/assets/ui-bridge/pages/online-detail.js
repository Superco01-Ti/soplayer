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

  /* ---- 源切换菜单 ---- */
  var sw = B.q('#lib-switch');
  var menu = B.q('#lib-menu');
  if (sw && menu) {
    sw.addEventListener('click', function (e) { e.preventDefault(); menu.classList.toggle('on'); });
    B.qa('[data-view]', menu).forEach(function (b) {
      b.addEventListener('click', function (e) {
        e.preventDefault();
        if (b.getAttribute('data-view') === 'library') AndroidBridge.navigate('home.html');
        else AndroidBridge.navigate('online-history.html');
        menu.classList.remove('on');
      });
    });
  }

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
    root.setAttribute('data-state', work.kind === 'movie' ? 'movie' : 'tv');
    /* 沉浸海报轮播：TMDB 匹配到的多张头图，横向 scroll-snap */
    var track = B.q('[data-slot="od-gallery"]');
    var dots = B.q('[data-slot="od-dots"]');
    track.innerHTML = '';
    var slides = (work.gallery || []).filter(Boolean);
    if (!slides.length && work.posterUrl) slides = [work.posterUrl];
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
    if (dots) {
      dots.innerHTML = '';
      if (slides.length > 1) {
        slides.forEach(function (_, i) {
          var d = document.createElement('i'); if (i === 0) d.className = 'on'; dots.appendChild(d);
        });
        /* 滚动时更新指示点 */
        var dotEls = [].slice.call(dots.children);
        B.q('[data-slot="od-gallery"]').addEventListener('scroll', function () {
          var idx = Math.round(track.scrollLeft / track.clientWidth);
          dotEls.forEach(function (d, i) { d.className = i === idx ? 'on' : ''; });
        });
      }
    }
    B.q('[data-slot="od-title"]').textContent = work.title;
    var meta = B.q('[data-slot="od-meta"]');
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

    /* 类型标签 */
    var tagsEl = B.q('[data-slot="od-tags"]');
    tagsEl.innerHTML = '';
    (work.classes || []).forEach(function (t) {
      var s = document.createElement('span'); s.textContent = t; tagsEl.appendChild(s);
    });
    /* 简介 */
    B.q('[data-slot="od-overview"]').textContent = work.synopsis || '';
    /* 演职员 */
    var creditsEl = B.q('[data-slot="od-credits"]');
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

    /* 继续观看条：定位第一个未看完的集 */
    var resume = episodes.find(function (e) { return !e.finished && e.positionMs > 0; })
      || episodes.find(function (e) { return !e.finished; });
    var resumeEl = B.q('[data-slot="od-resume"]');
    if (resume && work.kind !== 'movie') {
      resumeEl.style.display = 'flex';
      B.q('[data-slot="od-resume-t1"]').textContent = '继续播放 · 第 ' + (resume.index + 1) + ' 集';
      B.q('[data-slot="od-resume-t2"]').textContent =
        '已看 ' + resume.watchedMinutes + ' 分钟 / 共 ' + resume.totalMinutes + ' 分钟';
      resumeEl.onclick = function () { play(resume.index); };
    } else {
      resumeEl.style.display = 'none';
    }

    /* 电影：直接播放按钮 */
    B.q('[data-slot="od-movie-play"]').onclick = function () {
      if (episodes.length) play(episodes[0].index);
      else AndroidBridge.onlineManifest(workId); /* 兜底：还没 manifest 时取一次 */
    };

    /* 剧集列表 */
    B.q('[data-slot="od-ep-count"]').textContent = episodes.length + ' 集';
    var list = B.q('[data-slot="od-ep-list"]');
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
    });
    AndroidBridge.playOnline(workId, pendingIndex, line, meta);
  };

  /* 详情数据（异步，带每集分钟进度） */
  window.__onOnlineWorkDetail = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) return;
    work = d;
    episodes = d.episodes || [];
    render();
  };

  if (workId) AndroidBridge.onlineWorkDetail(workId);
})();
