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

  function fillRailSection(section, works) {
    if (!section) return;
    var box = section.querySelector('.rail-track, .rail-scroll, .scroll-x, .rail-body') || section;
    var firstCard = box.querySelector('a.mini, a.gcard, .mini, .gcard');
    if (!firstCard) return;

    var parent = firstCard.parentNode;
    [].slice.call(parent.children).forEach(function (n) {
      if (n.matches && n.matches('a.mini, a.gcard, .mini, .gcard, .empty-only, .so-empty')) {
        parent.removeChild(n);
      }
    });

    if (!works || !works.length) {
      B.emptyState(parent, '\u8fd9\u4e2a\u5206\u7c7b\u4e0b\u8fd8\u6ca1\u6709\u5185\u5bb9');
      var c0 = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
      if (c0) c0.textContent = '0';
      return;
    }

    works.forEach(function (w) { parent.appendChild(B.posterCard(w, 'mini')); });
    var cnt = section.querySelector('.rail-head .n, .rail-title .n, header .n, .count');
    if (cnt) cnt.textContent = String(works.length);
  }

  var page = B.page();

  if (page === 'home.html') {
    try {
      var cat = JSON.parse(AndroidBridge.catalog());
      if (cat && cat.ok) {
        fillRailSection(railByLabel('\u5267\u96c6'), cat.tvShows);
        fillRailSection(railByLabel('\u7535\u5f71'), cat.movies);
        fillRailSection(railByLabel('\u7efc\u827a'), cat.variety);
        fillRailSection(railByLabel('\u5176\u4ed6'), cat.others);
      }
    } catch (e) {}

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
  }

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

  B.cleanFakes();
})();
