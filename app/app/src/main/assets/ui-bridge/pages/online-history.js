/*
 * 在线播放历史页。
 *
 * 数据全部来自本机观看记录（AndroidBridge.onlineHistory），
 * 不接任何推荐/发现接口。分类只对已有历史归类。
 */
(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;
  var root = document.documentElement;
  var grid = B.q('[data-slot="history-grid"]');
  var chips = B.q('[data-slot="history-chips"]');
  var works = [];
  var cat = 'all';

  /* ---- 源切换菜单（与 home.html 同一套交互） ---- */
  var sw = B.q('#lib-switch');
  var menu = B.q('#lib-menu');
  if (sw && menu) {
    sw.addEventListener('click', function (e) {
      e.preventDefault();
      menu.classList.toggle('on');
    });
    B.qa('[data-view]', menu).forEach(function (b) {
      b.addEventListener('click', function (e) {
        e.preventDefault();
        var v = b.getAttribute('data-view');
        if (v === 'library') AndroidBridge.navigate('home.html');
        menu.classList.remove('on');
      });
    });
    document.addEventListener('click', function (e) {
      if (menu && !menu.contains(e.target) && e.target !== sw) menu.classList.remove('on');
    });
  }

  function render() {
    if (!grid) return;
    var list = works.filter(function (w) {
      return cat === 'all' || w.kind === cat;
    });
    root.setAttribute('data-state', list.length ? 'list' : 'empty');
    grid.innerHTML = '';
    list.forEach(function (w) {
      var card = document.createElement('a');
      card.className = 'hist-card';
      card.setAttribute('data-work-id', w.workId);
      card.href = 'online-detail.html?id=' + encodeURIComponent(w.workId);

      var poster = document.createElement('div');
      poster.className = 'hist-poster';
      if (w.posterUrl) {
        var img = document.createElement('img');
        img.src = w.posterUrl;
        img.alt = '';
        poster.appendChild(img);
      } else {
        var ph = document.createElement('div');
        ph.className = 'ph';
        poster.appendChild(ph);
      }
      if (w.epWatched) {
        var badge = document.createElement('span');
        badge.className = 'hist-badge';
        badge.textContent = w.kind === 'movie'
          ? ('已看 ' + w.minutes + ' 分钟')
          : ('看到第 ' + w.epWatched + ' / ' + w.epTotal + ' 集');
        poster.appendChild(badge);
      }
      var bar = document.createElement('div');
      bar.className = 'hist-bar';
      var fill = document.createElement('i');
      var pct = w.epTotal > 0 ? Math.round(w.epWatched * 100 / w.epTotal) : 0;
      fill.style.width = pct + '%';
      bar.appendChild(fill);
      poster.appendChild(bar);
      card.appendChild(poster);

      var name = document.createElement('div');
      name.className = 'hist-name';
      name.textContent = w.title;
      card.appendChild(name);

      var meta = document.createElement('div');
      meta.className = 'hist-meta';
      var bits = [String(w.year || ''), w.area || '', w.kind === 'movie' ? '电影' : '剧集'];
      if (w.minutes) bits.push(w.minutes + ' 分钟');
      meta.textContent = bits.filter(Boolean).join(' · ');
      card.appendChild(meta);

      /* 点击进详情：用 bridge 改原生 screen，保证返回语义 */
      card.addEventListener('click', function (e) {
        e.preventDefault();
        if (AndroidBridge && AndroidBridge.openOnlineDetail) {
          AndroidBridge.openOnlineDetail(w.workId);
        }
        AndroidBridge.navigate('online-detail.html?id=' + encodeURIComponent(w.workId));
      });
      grid.appendChild(card);
    });
  }

  if (chips) {
    chips.addEventListener('click', function (e) {
      var b = e.target.closest('[data-cat]');
      if (!b) return;
      cat = b.getAttribute('data-cat');
      B.qa('[data-cat]', chips).forEach(function (x) { x.classList.toggle('on', x === b); });
      render();
    });
  }

  /* 从原生读历史（同步，页面一进来就有） */
  try {
    var d = JSON.parse(AndroidBridge.onlineHistory());
    works = d.ok ? (d.works || []) : [];
  } catch (e) { works = []; }
  render();
})();
