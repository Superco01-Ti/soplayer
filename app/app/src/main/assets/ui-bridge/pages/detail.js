(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  /*
   * 盖一层全屏空态，挡住设计稿里写死的假标题 / 假选集 / 假演员。
   * cleanFakes 只清假链接，清不掉假文本，必须靠这层遮罩。
   */
  function showBlank(msg) {
    if (B.q('.detail-blank')) return; // 幂等，别叠两层
    var screen = B.q('.screen') || document.body;
    var blank = document.createElement('div');
    blank.className = 'detail-blank';
    blank.style.cssText =
      'position:fixed;inset:0;z-index:999;background:var(--bg,#101010);' +
      'display:flex;flex-direction:column;align-items:center;justify-content:center;' +
      'gap:14px;text-align:center;padding:24px;box-sizing:border-box;';
    blank.innerHTML =
      '<div style="font-size:15px;color:var(--text-dim,#888);line-height:1.7;white-space:pre-line">' +
      msg + '</div>' +
      '<a href="home.html" data-back style="color:var(--accent,#7c5cff);font-size:14px;' +
      'text-decoration:none;padding:10px 18px;border:1px solid currentColor;border-radius:999px">' +
      '\u8fd4\u56de\u6d77\u62a5\u5899</a>';
    screen.appendChild(blank);
    B.cleanFakes();
  }

  var dp = B.query();
  var wid = dp.get('work');
  if (!wid || !/^\d+$/.test(wid)) {
    showBlank('\u6ca1\u6709\u9009\u4e2d\u4f5c\u54c1\n\u8bf7\u4ece\u6d77\u62a5\u5899\u70b9\u4e00\u90e8\u7247\u5b50\u8fdb\u5165');
    return;
  }

  var curWork = null;
  var curProviders = [];

  function renderHeroArt(w) {
    var posterUrl = AndroidBridge.imageUrl(w.posterPath || '', 'big');
    var backdropUrl = AndroidBridge.imageUrl(w.backdropPath || '', 'backdrop');
    var primaryUrl = posterUrl || backdropUrl;

    var track = B.q('.poster-track');
    var dots = B.q('.hero-dots');
    if (track) {
      track.innerHTML = '';
      var slides = [];
      if (primaryUrl) slides.push(primaryUrl);
      if (posterUrl && backdropUrl && backdropUrl !== posterUrl) slides.push(backdropUrl);
      if (!slides.length) {
        var placeholder = document.createElement('div');
        placeholder.className = 'poster-slide p1';
        track.appendChild(placeholder);
      } else {
        /*
         * 设计稿的 .poster-slide 靠 p1/p2/p3 三个 class 做横向轮播定位
         * （见 detail.html L59-L71）。只给 .poster-slide 不给序号 class
         * 会让三张图全叠在默认位置，表现为左边露出一张残影。
         */
        slides.forEach(function (url, idx) {
          var s = document.createElement('div');
          s.className = 'poster-slide p' + (idx % 3 + 1);
          s.style.backgroundImage = 'url("' + url + '")';
          s.style.backgroundSize = 'cover';
          s.style.backgroundPosition = 'center';
          track.appendChild(s);
        });
      }
      if (dots) {
        if (slides.length <= 1) {
          dots.style.display = 'none';
        } else {
          dots.style.display = 'flex';
          dots.innerHTML = '';
          slides.forEach(function (_, idx) {
            var dot = document.createElement('i');
            if (idx === 0) dot.className = 'on';
            dots.appendChild(dot);
          });
        }
      }
      return;
    }

    var fallbackHero = B.q('.backdrop-img, .hero-img, .poster-hero');
    if (fallbackHero && primaryUrl) {
      fallbackHero.style.backgroundImage = 'url("' + primaryUrl + '")';
      fallbackHero.style.backgroundSize = 'cover';
      fallbackHero.style.backgroundPosition = 'center';
    }
  }

  function renderHeaderMeta(w) {
    var titleEl = B.q('.hero-info h1, .title-main, h1');
    if (titleEl) titleEl.textContent = w.title || '';

    var orig = B.q('.hero-info .orig, .title-orig, .original-title');
    if (orig) {
      orig.textContent = w.originalTitle || '';
      orig.style.display = w.originalTitle ? '' : 'none';
    }

    var meta = B.q('.hero-info .meta, .hero-meta, .meta-line');
    if (meta) {
      meta.innerHTML = '';
      var addPart = function (txt) {
        if (meta.childNodes.length) {
          var sep = document.createElement('span');
          sep.textContent = '\u00b7';
          meta.appendChild(sep);
        }
        var sp = document.createElement('span');
        sp.textContent = txt;
        meta.appendChild(sp);
      };
      if (w.year) addPart(String(w.year));
      if (w.isMovie) addPart('\u7535\u5f71');
      else if (w.isVariety) addPart('\u7efc\u827a');
      else if (w.isTv) addPart('\u5267\u96c6');
      if (w.episodeCount > 0) addPart('\u5168 ' + w.episodeCount + ' \u96c6');
      if (w.voteAverage > 0) {
        if (meta.childNodes.length) {
          var sepR = document.createElement('span');
          sepR.textContent = '\u00b7';
          meta.appendChild(sepR);
        }
        var rate = document.createElement('span');
        rate.className = 'rate';
        rate.innerHTML =
          '<svg width="12" height="12" viewBox="0 0 24 24" fill="currentColor">' +
          '<path d="m12 2 3 6.5 7 .9-5 4.8 1.2 7L12 17.8 5.8 21.2 7 14.2 2 9.4l7-.9z"/></svg>';
        var scoreSp = document.createElement('span');
        scoreSp.textContent = w.voteAverage.toFixed(1);
        rate.appendChild(scoreSp);
        meta.appendChild(rate);
      }
      if (w.sourceCount > 0) {
        if (meta.childNodes.length) {
          var sepS = document.createElement('span');
          sepS.textContent = '\u00b7';
          meta.appendChild(sepS);
        }
        var hl = document.createElement('span');
        hl.className = 'hl';
        hl.textContent = w.sourceCount + ' \u4e2a\u6765\u6e90';
        meta.appendChild(hl);
      }
    }

    var syn = B.q('.synopsis, .overview, .intro');
    if (syn) syn.textContent = w.overview || '';
    var moreBtn = B.q('.more-btn');
    if (moreBtn && (!w.overview || w.overview.length < 70)) {
      moreBtn.style.display = 'none';
    }
  }

  function renderCast(w) {
    var cast = w.cast || [];
    var castHead = null;
    B.qa('.sec').forEach(function (sec) {
      var h2 = sec.querySelector('h2');
      if (h2 && (h2.textContent || '').indexOf('\u6f14\u804c\u5458') >= 0) castHead = sec;
    });
    var castList = B.q('.cast');
    if (!castHead) return;

    if (!cast.length) {
      castHead.style.display = 'none';
      if (castList) castList.style.display = 'none';
      return;
    }

    castHead.style.display = '';
    var cCount = castHead.querySelector('.n');
    if (cCount) cCount.textContent = String(cast.length);
    if (!castList) return;

    castList.style.display = '';
    castList.innerHTML = '';
    cast.forEach(function (p) {
      var a = document.createElement('a');
      a.className = 'p';
      a.href = 'javascript:void(0)';
      a.innerHTML =
        '<div class="face"><i></i></div>' +
        '<div class="nm"></div>' +
        '<div class="ch"></div>';
      var face = B.q('.face i', a);
      if (p.avatarUrl) {
        face.style.backgroundImage = 'url("' + p.avatarUrl + '")';
        face.style.backgroundSize = 'cover';
        face.style.backgroundPosition = 'center';
      } else if (face) {
        face.textContent = (p.name || '?').charAt(0);
        face.style.cssText = 'display:flex;align-items:center;justify-content:center;font-size:20px;color:var(--text-dim);';
      }
      B.q('.nm', a).textContent = p.name || '';
      B.q('.ch', a).textContent = p.character ? '\u9970 ' + p.character : '';
      castList.appendChild(a);
    });
  }

  function renderEpisodesForSeason(w, se) {
    var eps = (se && se.episodes ? se.episodes : []).slice().sort(function (a, b) {
      return a.episode - b.episode;
    });
    var kind = w.isMovie ? 'movie' : (w.isVariety ? 'variety' : 'tv');
    var list = B.q('.ep-list.' + kind + '-only') || B.q('.ep-list');
    var grid = B.q('.eps-grid');
    var secEps = B.q('.section-eps');

    if (secEps) {
      var nEl = secEps.querySelector('.n');
      if (nEl) {
        var sLabel = se && se.season != null ? '\u7b2c ' + se.season + ' \u5b63 \u00b7 ' : '';
        nEl.textContent = sLabel + eps.length + ' \u96c6';
      }
    }

    if (list) {
      list.innerHTML = '';
      if (!eps.length) {
        B.emptyState(list, '\u8fd9\u4e2a\u6765\u6e90\u4e0b\u8fd8\u6ca1\u8bc6\u522b\u51fa\u96c6\u6570');
      } else {
        eps.forEach(function (ep) {
          var a = document.createElement('a');
          a.className = 'ep-row';
          a.href = 'javascript:void(0)';
          var qi = '';
          if (ep.variants && ep.variants.length) {
            var v0 = ep.variants[0];
            qi = v0.isArchive ? '\u4e91\u89e3\u538b' : '';
            if (v0.quality) qi = (qi ? qi + ' \u00b7 ' : '') + v0.quality;
          }
          a.innerHTML =
            '<div class="still"><span class="badge-num"></span></div>' +
            '<div class="body"><div class="t"></div>' +
            '<div class="s"><span class="q"></span></div></div>';
          B.q('.badge-num', a).textContent = String(ep.episode);
          B.q('.t', a).textContent =
            ep.title && ep.title.length ? ep.title : ('\u7b2c ' + ep.episode + ' \u96c6');
          var qEl = B.q('.q', a);
          if (qEl) qEl.textContent = qi;
          a.addEventListener('click', function (ev) {
            ev.preventDefault();
            var v = ep.variants && ep.variants[0];
            if (v && v.fileFid) {
              try { AndroidBridge.play(v.fileFid, w.title + ' E' + ep.episode, !!v.isArchive); } catch (err) {}
            }
          });
          list.appendChild(a);
        });
      }
    }

    if (grid) {
      grid.innerHTML = '';
      eps.forEach(function (ep, idx) {
        var c = document.createElement('a');
        c.className = 'cell';
        c.href = 'javascript:void(0)';
        c.style.setProperty('--i', String(Math.min(idx, 40)));
        c.textContent = String(ep.episode);
        c.addEventListener('click', function (ev) {
          ev.preventDefault();
          var v = ep.variants && ep.variants[0];
          if (v && v.fileFid) {
            try { AndroidBridge.play(v.fileFid, w.title + ' E' + ep.episode, !!v.isArchive); } catch (err) {}
          }
        });
        grid.appendChild(c);
      });
    }

    var playBtn = B.q('.btn-play, .hero-cta');
    if (playBtn) {
      var firstEp = eps[0];
      var firstV = firstEp && firstEp.variants && firstEp.variants[0];
      var playLbl = B.q('.lbl-' + kind, playBtn);
      if (playLbl && firstEp) {
        playLbl.textContent = w.isMovie ? '\u64ad\u653e\u7535\u5f71' : ('\u64ad\u653e \u7b2c ' + firstEp.episode + ' \u96c6');
      }
      playBtn.href = 'javascript:void(0)';
      playBtn.onclick = function (ev) {
        ev.preventDefault();
        var fid = (firstV && firstV.fileFid) || (w.sources && w.sources[0] && w.sources[0].dirFid);
        var title = firstEp ? (w.title + ' E' + firstEp.episode) : w.title;
        if (fid) {
          /*
           * 压缩包要传 isArchive —— 后端据此自动云解压再播。
           * 目录级回退（sources[0].dirFid）不是压缩包，传 false。
           */
          try { AndroidBridge.play(fid, title, !!(firstV && firstV.isArchive)); } catch (err) {}
        }
      };
    }

    if (se && se.season != null) {
      window.__curTmdbId__ = w.tmdbId;
      window.__curSeason__ = se.season;
      try { AndroidBridge.loadSeason(w.tmdbId, se.season); } catch (e3) {}
    }
  }

  function renderProvider(w, sg) {
    var seasons = sg.seasons || [];
    var seasonsBox = B.q('.seasons');
    if (seasonsBox) {
      if (seasons.length <= 1) {
        seasonsBox.style.display = 'none';
      } else {
        seasonsBox.style.display = 'flex';
        seasonsBox.innerHTML = '';
        seasons.forEach(function (se, idx) {
          var id = 'dyn-sn-' + idx;
          var inp = document.createElement('input');
          inp.type = 'radio';
          inp.name = 'season';
          inp.id = id;
          inp.className = 'season-inp';
          if (idx === 0) inp.checked = true;
          inp.addEventListener('change', function () {
            if (inp.checked) renderEpisodesForSeason(w, se);
          });
          var lbl = document.createElement('label');
          lbl.className = 'season-pill';
          lbl.setAttribute('for', id);
          lbl.innerHTML = '\u7b2c ' + se.season + ' \u5b63<span class="k">' + (se.episodes ? se.episodes.length : 0) + '</span>';
          seasonsBox.appendChild(inp);
          seasonsBox.appendChild(lbl);
        });
      }
    }
    renderEpisodesForSeason(w, seasons[0] || { season: 1, episodes: [] });
  }

  function renderSources(w, providers) {
    var srcList = B.q('.src-list');
    var srcSec = null;
    B.qa('.sec').forEach(function (s) {
      var h2 = s.querySelector('h2');
      if (h2 && (h2.textContent || '').indexOf('\u6765\u6e90') >= 0) srcSec = s;
    });
    if (srcSec) {
      var cnt = srcSec.querySelector('.n');
      if (cnt) cnt.textContent = String(providers.length);
    }
    if (!srcList) return;
    srcList.innerHTML = '';
    providers.forEach(function (sg, idx) {
      var id = 'dyn-src-' + idx;
      var inp = document.createElement('input');
      inp.type = 'radio';
      inp.name = 'root-src';
      inp.id = id;
      inp.className = 'src-inp';
      if (idx === 0) inp.checked = true;
      inp.addEventListener('change', function () {
        if (inp.checked) renderProvider(w, sg);
      });

      var lbl = document.createElement('label');
      lbl.className = 'src-item';
      lbl.setAttribute('for', id);
      lbl.innerHTML =
        '<span class="dot"></span>' +
        '<div class="body"><div class="nm"><span class="prov"></span><span class="dir"></span></div>' +
        '<div class="sub"><span class="ok">\u5df2\u522e\u524a</span></div></div>' +
        '<span class="cnt"></span>';
      B.q('.prov', lbl).textContent = sg.provider || '';
      B.q('.dir', lbl).textContent = sg.dirName ? ' ' + sg.dirName : '';
      B.q('.cnt', lbl).textContent = (sg.episodeCount || 0) + ' \u96c6';
      srcList.appendChild(inp);
      srcList.appendChild(lbl);
    });
  }

  window.__onSeasonEpisodes = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) return;
    if (d.tmdbId !== window.__curTmdbId__) return;

    var byNum = {};
    (d.episodes || []).forEach(function (e) { byNum[e.number] = e; });

    var kind = document.documentElement.getAttribute('data-state') === 'variety' ? 'variety-only' : 'tv-only';
    var list = B.q('.ep-list.' + kind) || B.q('.ep-list');
    if (!list) return;

    B.qa('.ep-row', list).forEach(function (row) {
      var numEl = row.querySelector('.badge-num');
      if (!numEl) return;
      var n = parseInt(numEl.textContent, 10);
      var info = byNum[n];
      if (!info) return;

      var t = row.querySelector('.t');
      if (t && info.name) t.textContent = info.name;

      if (info.stillUrl) {
        var still = row.querySelector('.still');
        if (still) {
          still.style.backgroundImage = 'url("' + info.stillUrl + '")';
          still.style.backgroundSize = 'cover';
          still.style.backgroundPosition = 'center';
          numEl.style.background = 'rgba(0,0,0,.62)';
          numEl.style.color = '#fff';
        }
      }
    });
  };

  try {
    var d = JSON.parse(AndroidBridge.workDetail(parseInt(wid, 10)));
    if (d && d.ok && d.work) {
      curWork = d.work;
      curProviders = d.providers || [];
      var st = curWork.isMovie ? 'movie' : (curWork.isVariety ? 'variety' : 'tv');
      document.documentElement.setAttribute('data-state', st);
      document.documentElement.setAttribute('data-kind', st);

      renderHeroArt(curWork);
      renderHeaderMeta(curWork);
      renderCast(curWork);

      if (curProviders.length) {
        renderSources(curWork, curProviders);
        renderProvider(curWork, curProviders[0]);
      } else {
        renderEpisodesForSeason(curWork, { season: 1, episodes: [] });
      }
    } else {
      /*
       * 有 work 参数但后端没这部作品（清数据 / 深链过期）——
       * 不能让设计稿的假标题假演员留在页面上装成真作品。
       */
      showBlank('\u627e\u4e0d\u5230\u8fd9\u90e8\u4f5c\u54c1\n\u53ef\u80fd\u8fd8\u6ca1\u522e\u524a\uff0c\u6216\u6570\u636e\u5df2\u88ab\u6e05\u7406');
    }
  } catch (e) {
    showBlank('\u8bfb\u53d6\u4f5c\u54c1\u4fe1\u606f\u5931\u8d25\n\u8bf7\u7a0d\u540e\u91cd\u8bd5');
  }

  /*
   * ==================== 上滑收起海报，扩大下方信息可视区 ====================
   *
   * 意图：默认竖屏海报（520px）好看，保持不变；但下方简介/选集区
   * 可视面积太小。用户从海报/标题区往上滑 → 海报平滑收起 →
   * 腾出的空间给下方 .scroll（flex:1 会自动变大），
   * 于是「从标题到 src-note 这一整块」的可视范围扩大。
   *
   * ## 为什么改海报高度而不是搬动标题
   *
   * 海报是 .scroll 之外的兄弟节点，收起它会直接扩大 .scroll，
   * 这正是「下方信息获得更大可视性」要的效果。
   * 搬动标题只会让文字换个位置，下方区域一点没变大。
   *
   * ## 手势边界
   *
   * 只监听海报区（含标题、返回键之外的部分），不碰 .scroll ——
   * 下方简介/选集原本的滚动交互完全不变。
   * 横向手势留给海报轮播（touch-action + 方向判定）。
   */
  (function () {
    var info = B.q('.hero-info');
    var hero = B.q('.poster-hero');
    var screen = B.q('.screen');
    if (!info || !hero || !screen) return;

    var startY = 0;
    var startX = 0;
    var startCollapse = 0;
    var dragging = false;
    var maxCollapse = 0;

    function computeMax() {
      var screenH = screen.clientHeight || 844;
      /* 海报最低收到 1/3 屏：让出约 2/3 屏给下方信息 */
      var minHero = screenH / 3;
      return Math.max(0, (hero.offsetHeight || 520) - minHero);
    }

    function setCollapse(px) {
      screen.style.setProperty('--hero-collapse', px + 'px');
    }

    /* 从标题/海报区起手；返回键单独排除，别抢返回 */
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

    var pendingCollapse = 0;
    var rafPending = false;

    function flushCollapse() {
      rafPending = false;
      if (dragging) setCollapse(pendingCollapse);
    }

    function onMove(e) {
      if (!dragging || e.touches.length !== 1) return;
      var dy = startY - e.touches[0].clientY;
      /* 横向意图优先：不抢海报轮播 */
      var dx = Math.abs(e.touches[0].clientX - startX);
      if (dx > Math.abs(dy)) return;
      pendingCollapse = Math.max(0, Math.min(maxCollapse, startCollapse + dy));
      /*
       * rAF 节流：一个刷新帧里 touchmove 可能来好几次，
       * 每次都写 CSS 变量会造成同一帧内反复 layout（卡顿感）。
       * 合并成每帧一次，跟手感更稳。
       */
      if (!rafPending) {
        rafPending = true;
        requestAnimationFrame(flushCollapse);
      }
      if (Math.abs(dy) > 4 && e.cancelable) e.preventDefault();
    }

    function onEnd() {
      if (!dragging) return;
      dragging = false;
      /*
       * 松手时先把 collapse 显式定格到当前值，并强制读一次布局 ——
       * 保证浏览器记录的「过渡起点」= 手指离开时的真实高度。
       *
       * 早先这里直接 remove('collapsing')：恢复 transition 的同一帧
       * collapse 还是上一帧的旧值，浏览器拿旧值→新值又补了一次间，
       * 用户看到的就是「手松了画面才闪一下归位」。
       *
       * 用 rAF 延后一帧再恢复过渡：那一帧里高度已按当前值落定，
       * 之后即使还有微小补间也是从正确位置出发，不再闪跳。
       */
      /* 先把还没落到 DOM 的最后一帧写进去，别丢手速 */
      if (rafPending) {
        rafPending = false;
        setCollapse(pendingCollapse);
      }
      var current = parseFloat(screen.style.getPropertyValue('--hero-collapse')) || 0;
      setCollapse(current);
      void hero.offsetHeight; /* 强制同步布局，锁定起点 */
      requestAnimationFrame(function () {
        screen.classList.remove('collapsing');
      });
    }
    hero.addEventListener('touchstart', onStart, { passive: true });
    hero.addEventListener('touchmove', onMove, { passive: false });
    hero.addEventListener('touchend', onEnd, { passive: true });
    hero.addEventListener('touchcancel', onEnd, { passive: true });
  })();

  B.cleanFakes();
})();

