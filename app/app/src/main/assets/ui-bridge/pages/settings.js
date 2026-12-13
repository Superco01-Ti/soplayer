(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  var page = B.page();

  function esc(s) {
    return String(s || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;');
  }

  function findFoldByTitle(keyword) {
    var folds = B.qa('.fold');
    for (var i = 0; i < folds.length; i++) {
      var t = B.q('.sum-t', folds[i]);
      if (t && (t.textContent || '').indexOf(keyword) >= 0) return folds[i];
    }
    return null;
  }

  if (page === 'settings.html') {
    var st = null;
    var dv = null;
    try { st = JSON.parse(AndroidBridge.settings()); } catch (e) {}
    try { dv = JSON.parse(AndroidBridge.dev()); } catch (e2) {}

    if (st && st.ok) {
      var ver = B.q('.ver');
      if (ver && st.version) {
        var note = '\u53ef\u4ece TMDB \u514d\u8d39\u83b7\u53d6\u4f60\u7684 API key\uff0c\u4ec5\u4f9b\u4e2a\u4eba\u4f7f\u7528\u3002';
        ver.innerHTML = 'SoPlayer ' + esc(st.version) + '<br>' + note;
      }

      if (st.cache) {
        var usedEl = B.q('.cache-used');
        if (usedEl) {
          usedEl.textContent = '\u5df2\u7528 ' + (st.cache.usedText || '0 B') +
            ' \u00b7 \u4e0a\u9650 ' + (st.cache.capacityText || '');
        }
        var clrChk = document.getElementById('cache-clr');
        if (clrChk) {
          if (st.cache.usedBytes <= 0) clrChk.checked = true;
          clrChk.addEventListener('change', function () {
            if (!clrChk.checked) {
              clrChk.checked = true;
              return;
            }
            try { AndroidBridge.clearCache(); } catch (err) {}
            if (usedEl) {
              usedEl.textContent = '\u5df2\u7528 0 B \u00b7 \u4e0a\u9650 ' + (st.cache.capacityText || '');
            }
          });
        }
      }

      var tmdbFold = document.getElementById('fd-tmdb');
      var tmdbSum = tmdbFold ? B.q('.sum-s', tmdbFold.parentNode) : null;
      if (tmdbSum && st.tmdb) {
        /* kindLabel 自带括号（「API 密钥（v3）」），外面不能再套一层 */
        tmdbSum.innerHTML = st.tmdb.configured
          ? '<span class="ok-txt">\u5df2\u914d\u7f6e</span> \u00b7 ' + esc(st.tmdb.kindLabel || 'API \u5bc6\u94a5')
          : '<span class="warn-txt">\u672a\u914d\u7f6e</span> \u00b7 \u8bf7\u5728\u539f\u751f\u8bbe\u7f6e\u6216\u522e\u524a\u5f15\u5bfc\u4e2d\u586b\u5165 TMDB \u51ed\u8bc1';
      }
      /*
       * TMDB 凭证输入。
       *
       * 设计稿的 value 写死了一个假 key（8e9a1f3c••••b72d），
       * 「保存」只是个 label（切静态提示）。清数据后 TMDB 配置也丢了，
       * 而刮削必须要它 —— 这里接上真保存，并清掉假 key。
       */
      var tmdbInp = document.getElementById('tmdb-key');
      if (tmdbInp) {
        tmdbInp.value = '';
        tmdbInp.setAttribute('placeholder',
          st.tmdb && st.tmdb.configured ? '已配置，如需更换请重新填写' : '填写 TMDB API Key (v3) 或 Token (v4)');

        var tmdbSaveBtn = B.q('.cfg-btn[for="tmdb-save"]');
        if (tmdbSaveBtn) {
          tmdbSaveBtn.removeAttribute('for');
          tmdbSaveBtn.style.cursor = 'pointer';
          tmdbSaveBtn.addEventListener('click', function (ev) {
            ev.preventDefault();
            var key = (tmdbInp.value || '').trim();
            var banner = B.q('.fb-tmdb');
            var res = null;
            try { res = JSON.parse(AndroidBridge.saveTmdbKey(key)); } catch (e) { res = null; }
            if (res && res.ok) {
              if (banner) {
                banner.textContent = '\u51ed\u8bc1\u4fdd\u5b58\u6210\u529f' +
                  (res.kindLabel ? '\uff08' + res.kindLabel + '\uff09' : '') + '\uff0c\u53ef\u4ee5\u5f00\u59cb\u522e\u524a';
                banner.style.display = 'block';
              }
              tmdbInp.value = '';
              /* 刷新摘要行，让「已配置」立刻反映出来 */
              try {
                var st2 = JSON.parse(AndroidBridge.settings());
                if (tmdbSum && st2.tmdb) {
                  tmdbSum.innerHTML = st2.tmdb.configured
                    ? '<span class="ok-txt">\u5df2\u914d\u7f6e</span> \u00b7 ' + esc(st2.tmdb.kindLabel || '')
                    : tmdbSum.innerHTML;
                }
              } catch (e2) {}
            } else {
              if (banner) {
                banner.textContent = (res && res.error) || '\u4fdd\u5b58\u5931\u8d25';
                banner.style.display = 'block';
              }
            }
          });
        }
      }

      var aiFold = findFoldByTitle('AI');
      var aiSum = aiFold ? B.q('.sum-s', aiFold) : null;
      if (aiSum && st.ai) {
        if (st.ai.ready) {
          var tail = st.ai.lastTestOk
            ? '<span class="ok-txt">\u4e0a\u6b21\u6d4b\u8bd5\u901a\u8fc7</span>'
            : (st.ai.lastTestMessage
                ? '<span class="warn-txt">' + esc(st.ai.lastTestMessage) + '</span>'
                : '\u672a\u6d4b\u8bd5');
          aiSum.innerHTML = esc(st.ai.model || st.ai.provider || 'AI') + ' \u00b7 ' + tail;
        } else {
          aiSum.innerHTML = '<span class="warn-txt">\u672a\u542f\u7528</span> \u00b7 \u914d\u7f6e\u540e\u53ef\u8f85\u52a9\u522e\u524a\u4e0e\u5b57\u5e55\u751f\u6210';
        }
      }
      var aiKeyInp = document.getElementById('ai-key');
      if (aiKeyInp && st.ai && !st.ai.ready) {
        aiKeyInp.value = '';
      }

      var swClean = document.getElementById('sw-clean');
      if (swClean) {
        if (st.archive) swClean.checked = !!st.archive.autoCleanOnStart;
        /*
         * 切换后立刻写回。
         *
         * 早先这里只回显状态、没有监听 —— 用户以为开了，
         * 重启后还是旧值（等于开关是死的）。
         *
         * 云解压产物会占用户容量，所以这个开关必须真的生效：
         * 下次启动时只清账本里记的那批（不删目录本身）。
         */
        if (!swClean.dataset.bound) {
          swClean.dataset.bound = '1';
          swClean.addEventListener('change', function () {
            try {
              AndroidBridge.setAutoClean(!!swClean.checked);
            } catch (e) {}
          });
        }
      }
    }

    var eState = B.q('.set-entry .e-state');
    if (eState && dv && dv.ok && dv.snapshot) {
      eState.textContent = dv.snapshot.devMode ? '\u5df2\u5f00\u542f' : '\u5df2\u5173\u95ed';
    }

    /* ============================================================
       刮削模式（全量 / 增量）—— 从开发者选项搬来

       后端就两个互斥的 prefs：forceFullSync / forceIncremental，
       DevMode.applySwitch 保证开一个自动关另一个。这里做成单选：
       · 进页面按真实快照初始化（默认全量来自后端默认值）
       · change 写 setDevSwitch，用回读值同步两个 radio（互斥结果）
       · 写失败回滚，不让界面显示没落盘的假状态
       · 摘要文字跟着变，收起时也能看出当前选的什么
       ============================================================ */
    (function () {
      var full = document.getElementById('scrape-full');
      var inc = document.getElementById('scrape-inc');
      var sum = document.getElementById('scrape-mode-sum');
      if (!full || !inc) return;

      var snap = (dv && dv.ok && dv.snapshot) ? dv.snapshot : null;
      /* forceFull 默认 true（后端）；快照缺也按全量显示，和后端默认一致 */
      var useFull = !snap || snap.forceFull !== false;
      full.checked = useFull;
      inc.checked = !useFull;

      function reflect(r) {
        var f = (r && r.forceFullSync !== undefined) ? !!r.forceFullSync : full.checked;
        var i = (r && r.forceIncremental !== undefined) ? !!r.forceIncremental : inc.checked;
        full.checked = f;
        inc.checked = i;
        if (sum) {
          sum.textContent = i
            ? '\u589e\u91cf\u522e\u524a \u00b7 \u53ea\u5217\u6709\u53d8\u52a8\u7684\u76ee\u5f55\uff0c\u5feb'
            : '\u5168\u91cf\u522e\u524a \u00b7 \u5b8c\u6574\u91cd\u5efa\u7d22\u5f15\uff0c\u7a33\u59a5\u4f46\u8f83\u6162';
        }
      }
      reflect(null);

      function onPick(key, self) {
        self.addEventListener('change', function () {
          if (!self.checked) return;
          var r = null;
          try {
            r = JSON.parse(AndroidBridge.setDevSwitch(key, true));
          } catch (e) {}
          if (!r || !r.ok) {
            /* 写失败：回到另一个（原来是它） */
            self.checked = false;
            (key === 'forceFullSync' ? inc : full).checked = true;
            return;
          }
          reflect(r);
        });
      }
      onPick('forceFullSync', full);
      onPick('forceIncremental', inc);
    })();

    /* ============================================================
       识别方式（原生 / AI）—— 从媒体库刮削面板搬来

       设置页选中后写 ScrapeMode 持久化；媒体库点刮削时后端读
       同一个值（ScrapeMode.load），不再用面板里的 radio 传参。
       ============================================================ */
    (function () {
      var native = document.getElementById('rec-native');
      var ai = document.getElementById('rec-ai');
      var sum = document.getElementById('recognize-sum');
      if (!native || !ai) return;

      function reflect(mode) {
        var isAi = mode === 'ai';
        native.checked = !isAi;
        ai.checked = isAi;
        if (sum) {
          sum.textContent = isAi
            ? 'AI 刮削 · 读目录树综合判断，擅长混装目录'
            : '原生刮削 · 按文件名识别，快且省额度';
        }
      }
      /* st 来自 AndroidBridge.settings()，含 scrapeMode；缺失按原生（与后端默认一致） */
      reflect(st && st.scrapeMode ? st.scrapeMode : 'native');

      function bind(mode, el) {
        if (el.dataset.bound) return;
        el.dataset.bound = '1';
        el.addEventListener('change', function () {
          if (!el.checked) return;
          var r = null;
          try { r = JSON.parse(AndroidBridge.setScrapeMode(mode)); } catch (e) {}
          if (r && r.ok) {
            reflect(r.mode || mode);
          } else {
            /* 写失败回滚到另一个 */
            reflect(mode === 'ai' ? 'native' : 'ai');
          }
        });
      }
      bind('native', native);
      bind('ai', ai);
    })();

  /* ============================================================
     AI 配置（设置页）

     设计稿这块的 UI 是齐的（服务商 / 地址 / Key / 模型 / 保存 / 测试），
     但之前全是死的 —— 这里接上真的后端。

     ## Key 的处理
     读配置时**不回显明文**（原生只给 hasKey），输入框留空表示「不改」。
     用户填了新的就写进去，没填就保留原来的。
     ============================================================ */

  var aiCfg = null;
  try {
    aiCfg = JSON.parse(AndroidBridge.aiConfig());
  } catch (e) {}

  if (aiCfg && aiCfg.ok) {
    /* 服务商下拉：按后端给的预设重建（设计稿写死的那几个会过时） */
    var sel = document.getElementById('ai-provider');
    if (sel) {
      sel.innerHTML = '';
      (aiCfg.providers || []).forEach(function (p) {
        var o = document.createElement('option');
        o.value = p.id;
        o.textContent = p.label;
        if (p.id === aiCfg.provider) o.selected = true;
        sel.appendChild(o);
      });
    }
    var urlInp = document.getElementById('ai-url');
    if (urlInp && aiCfg.baseUrl) urlInp.value = aiCfg.baseUrl;
    var modelInp = document.getElementById('ai-model');
    if (modelInp && aiCfg.model) modelInp.value = aiCfg.model;
    /* Key 不回显 —— 留空表示不改 */
    var keyInp = document.getElementById('ai-key');
    if (keyInp) {
      keyInp.value = '';
      keyInp.setAttribute('placeholder', aiCfg.hasKey ? '已配置（留空表示不改）' : '填写 API Key');
    }
  }

  /*
   * ============ 打赏作者 / 检查更新 ============
   *
   * 这两项跟主题/AI 那些不一样：它们不改变 App 状态，只做一次性动作，
   * 所以不碰 data-state、不写配置，点一下给个反馈就完。
   */

  /* ---- 打赏弹层 ---- */
  (function () {
    var sheet = document.querySelector('[data-slot="tip-sheet"]');
    var tipRow = document.querySelector('[data-action="tip-author"]');
    var closeBtn = document.querySelector('[data-action="tip-close"]');
    if (!sheet || !tipRow) return;

    /* 有收款码就把占位换掉 —— 图没放的时候保留提示，不假装有 */
    var qrBox = document.querySelector('[data-slot="tip-qr"]');
    if (qrBox) {
      var probe = new Image();
      probe.onload = function () {
        qrBox.innerHTML = '<img src="assets/tip-qr.png" alt="赞赏码">';
      };
      probe.src = 'assets/tip-qr.png';
    }

    function openSheet(show) {
      sheet.hidden = !show;
    }
    tipRow.addEventListener('click', function (ev) {
      ev.preventDefault();
      openSheet(true);
    });
    if (closeBtn) {
      closeBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        openSheet(false);
      });
    }
    /* 点遮罩收起；点卡片内部不穿透 */
    sheet.addEventListener('click', function (ev) {
      if (ev.target === sheet) openSheet(false);
    });
  })();

  /* ---- 检查更新 ---- */
  (function () {
    var row = document.querySelector('[data-action="check-update"]');
    var stateEl = document.querySelector('[data-slot="update-state"]');
    if (!row || !stateEl) return;

    var busy = false;
    var updating = false;
    row.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (busy) return;
      busy = true;
      stateEl.textContent = '检查中…';
      try {
        AndroidBridge.checkUpdate();
      } catch (e) {
        busy = false;
        stateEl.textContent = '检查失败';
      }
    });

    /*
     * 进页面就把版本号填好 —— 让用户知道现在装的是哪个版本，
     * 不用先点一次「检查更新」才看得到。
     */
    function fillVersion(v) {
      document.querySelectorAll('[data-slot="app-ver"]').forEach(function (el) {
        el.textContent = v;
      });
      var full = document.querySelector('[data-slot="app-ver-full"]');
      if (full) full.textContent = 'SoPlayer ' + v;
    }
    try {
      var cfg = JSON.parse(AndroidBridge.appVersion());
      if (cfg && cfg.version) fillVersion(cfg.version);
    } catch (e) {}

    /*
     * 更新简介弹层。
     *
     * 文案来自 Release 的 body，原生已去掉 Markdown 标记。
     * 用户点「立即更新」才开始下载，点「以后再说」就关掉 ——
     * 行内状态保留「有新版本 x.x.x」，随时可以再点。
     */
    var pendingApk = '';
    var pendingVersion = '';
    function showUpdateSheet(d) {
      var sheet = document.querySelector('[data-slot="upd-sheet"]');
      if (!sheet) return;
      pendingApk = d.apkUrl || '';
      pendingVersion = d.latest || '';
      var ver = document.querySelector('[data-slot="upd-ver"]');
      if (ver) ver.textContent = '当前 ' + (d.current || '—') + ' → ' + (d.latest || '—');
      var body = document.querySelector('[data-slot="upd-notes"]');
      if (body) {
        var notes = (d.notes || '').trim();
        body.textContent = notes || '这个版本包含一些改进与修复。';
      }
      sheet.hidden = false;
    }

    (function bindUpdateSheet() {
      var sheet = document.querySelector('[data-slot="upd-sheet"]');
      if (!sheet) return;
      var later = document.querySelector('[data-action="upd-later"]');
      var go = document.querySelector('[data-action="upd-go"]');
      function close() { sheet.hidden = true; }

      if (later) later.addEventListener('click', function (ev) {
        ev.preventDefault();
        /*
         * 点「以后再说」= 忽略这个版本：
         * 记下版本号，后续启动自动检测不再弹它；
         * 手动检查更新仍可查到。装上该版本后记忆自然失效。
         */
        try { if (pendingVersion && AndroidBridge.ignoreUpdate) AndroidBridge.ignoreUpdate(pendingVersion); } catch (e) {}
        close();
      });
      if (go) go.addEventListener('click', function (ev) {
        ev.preventDefault();
        close();
        if (!pendingApk || updating) return;
        updating = true;
        stateEl.textContent = '下载中 0%';
        try { AndroidBridge.downloadAndInstall(pendingApk); } catch (e) {
          updating = false;
          stateEl.textContent = '下载失败';
        }
      });
      sheet.addEventListener('click', function (ev) {
        if (ev.target === sheet) close();
      });
    })();

    /* 下载进度 */
    window.__onUpdateProgress = function (json) {
      var d = null;
      try { d = JSON.parse(json); } catch (e) { return; }
      if (!d) return;
      var pct = d.total > 0 ? Math.round(d.done / d.total * 100) : 0;
      stateEl.textContent = pct > 0
        ? '下载中 ' + pct + '%'
        : '下载中 ' + Math.round((d.done || 0) / 1048576) + 'MB';
    };

    /* 下载结果：成功时系统安装器已经拉起 */
    window.__onUpdateResult = function (json) {
      var d = null;
      try { d = JSON.parse(json); } catch (e) { return; }
      updating = false;
      if (d && d.ok) {
        stateEl.textContent = '已开始安装，按系统提示完成';
      } else {
        stateEl.textContent = (d && d.error) ? d.error : '下载失败';
      }
    };

    /* 原生回调 */
    window.__onUpdateCheck = function (json) {
      busy = false;
      var d = null;
      try { d = JSON.parse(json); } catch (e) { return; }
      if (!d) return;

      /* 先把版本号写进去 —— 不管检查成功与否都该显示当前版本 */
      var ver = d.current || '—';
      fillVersion(ver);

      if (!d.ok) {
        /*
         * 文案已由原生翻成人话；这里再保一层：原文挂 title，
         * 想深究可以长按看，但布局只占一行。
         */
        var msg = d.error || '检查失败';
        stateEl.textContent = msg;
        stateEl.setAttribute('title', msg);
        return;
      }
      if (!d.hasRelease) {
        stateEl.textContent = ver + ' · 还没有发布版本';
        return;
      }
      if (d.hasUpdate) {
        stateEl.style.color = 'var(--primary)';
        if (d.apkUrl) {
          /*
           * 有 APK 时弹简介，让用户看完「这次改了什么」再决定。
           *
           * 早先是直接在行内塞一个「立即更新」链接，点下去就开始下载 ——
           * 用户根本没机会知道这一版改了什么。更新该先讲清代价与收益。
           */
          stateEl.textContent = '有新版本 ' + (d.latest || '');
          showUpdateSheet(d);
        } else {
          /* 没附件就只报版本号，别给一个点了没用的按钮 */
          stateEl.textContent = '有新版本 ' + (d.latest || '') + ' · 去 Releases 下载';
        }
      } else {
        stateEl.textContent = ver + ' · 已是最新';
        stateEl.style.color = '';
      }
    };
  })();

  /*
   * AI 字幕状态。
   *
   * 只报「现在能不能用」——入口在播放器的字幕菜单里，这里说清状态就够。
   * 三种说法要能区分开，否则用户不知道该补哪一项：
   *   待配置   → 连地址/Key 都没有
   *   待选模型 → Key 有了但没选模型（补全请求发不出去）
   *   可用     → 三项齐了
   */
  (function () {
    var el = document.querySelector('[data-slot="ai-sub-state"]');
    if (!el) return;
    var ok = !!(aiCfg && aiCfg.ok);
    var ready = ok && aiCfg.isReady;
    var hasKey = ok && aiCfg.hasKey;
    el.textContent = ready ? '可用' : (hasKey ? '待选模型' : '待配置');
    el.classList.toggle('on', !!ready);
  })();

  /* 「保存」 */
  var aiSaveBtn = B.q('.cfg-sub-btn[for="ai-save"]');
  if (aiSaveBtn) {
    aiSaveBtn.removeAttribute('for');
    aiSaveBtn.style.cursor = 'pointer';
    aiSaveBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var sel0 = document.getElementById('ai-provider');
      var url0 = document.getElementById('ai-url');
      var key0 = document.getElementById('ai-key');
      var model0 = document.getElementById('ai-model');
      var res = null;
      try {
        res = JSON.parse(AndroidBridge.saveAiConfig(
          sel0 ? sel0.value : '',
          url0 ? url0.value.trim() : '',
          key0 ? key0.value.trim() : '',
          model0 ? model0.value.trim() : ''
        ));
      } catch (e) {}
      var banner = B.q('.fb-ai-save');
      if (banner) {
        banner.textContent = (res && res.ok)
          ? 'AI 配置已保存，识别与字幕任务将使用新配置。'
          : '保存失败：' + ((res && res.error) || '未知错误');
        banner.style.display = 'block';
      }
      if (res && res.ok && key0) key0.value = '';
    });
  }

  /* 「测试连通性」 */
  var aiTestBtn = B.q('.cfg-btn[for="ai-test"]');
  if (aiTestBtn) {
    aiTestBtn.removeAttribute('for');
    aiTestBtn.style.cursor = 'pointer';
    aiTestBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var banner = B.q('.fb-ai-test');
      if (banner) {
        banner.textContent = '测试中…';
        banner.style.display = 'block';
      }
      try {
        var v = aiFormValues();
        AndroidBridge.testAi(v[0], v[1], v[2], v[3]);
      } catch (e) {}
    });
  }

  /* 原生回调：连通性测试结果 */
  window.__onAiTest = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    var banner = B.q('.fb-ai-test');
    if (!banner) return;
    banner.textContent = (d && d.ok)
      ? ('测试通过 · ' + (d.message || 'HTTP 200'))
      /*
       * 失败原因可能在 message 或 error —— 后端两个都给（见 WebSupport.err），
       * 这里都认。只认一个的话，另一种就显示成「未知错误」，
       * 把「没填齐 / Key 不对 / 网络不通」这些真实原因全吞掉。
       */
      : ('测试失败：' + ((d && (d.message || d.error)) || '未知错误'));
    banner.style.display = 'block';
  };

  /*
   * ============================================================
      拉取模型列表

      设计稿这块以前是假的：点「拉取列表」只是勾上一个隐藏 checkbox，
      露出两个写死的模型名（deepseek-chat / deepseek-reasoner）。

      现在接上真的后端（/models 接口，不消耗 token）：
      · 拉回来 → 渲染成可点的 chip
      · 点 chip → 把模型名填进「模型名」输入框
      · 这家没实现 /models → 给一句提示，让用户手填
   * ============================================================ */

  var aiModelsBox = B.q('[data-slot="ai-models"]');
  var aiModelsNote = B.q('[data-slot="ai-models-note"]');

  function renderAiModels(models) {
    if (!aiModelsBox) return;
    aiModelsBox.innerHTML = '';
    (models || []).forEach(function (name) {
      var b = document.createElement('button');
      b.type = 'button';
      b.className = 'm-chip';
      b.textContent = name;
      b.addEventListener('click', function () {
        var input = document.getElementById('ai-model');
        if (input) {
          input.value = name;
          input.dispatchEvent(new Event('input', { bubbles: true }));
        }
      });
      aiModelsBox.appendChild(b);
    });
    aiModelsBox.classList.add('loaded');
  }

  function aiModelsNoteText(text) {
    if (!aiModelsNote) return;
    aiModelsNote.textContent = text || '';
    aiModelsNote.classList.toggle('show', !!text);
  }

  /* 把表单当前值取出来：拉列表 / 测连通都吃它，不要求先保存 */
  function aiFormValues() {
    var prov = document.getElementById('ai-provider');
    var url = document.getElementById('ai-url');
    var key = document.getElementById('ai-key');
    var mdl = document.getElementById('ai-model');
    return [
      prov ? prov.value : '',
      url ? url.value.trim() : '',
      key ? key.value.trim() : '',
      mdl ? mdl.value.trim() : ''
    ];
  }

  /* 「拉取列表」按钮 */
  var aiFetchBtn = B.q('[data-action="ai-fetch-models"]');
  if (aiFetchBtn) {
    aiFetchBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var old = aiFetchBtn.textContent;
      aiFetchBtn.textContent = '拉取中…';
      aiModelsNoteText('');
      var v = aiFormValues();
      try {
        AndroidBridge.listAiModels(v[0], v[1], v[2], v[3]);
      } catch (e) {
        aiFetchBtn.textContent = old;
      }
    });
  }

  /* 原生回调：模型列表 */
  window.__onAiModels = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    var btn = B.q('[data-action="ai-fetch-models"]');
    if (btn) btn.textContent = '拉取列表';

    if (!d || !d.ok) {
      aiModelsNoteText('拉取失败：' + ((d && d.error) || '未知错误'));
      return;
    }
    var models = d.models || [];
    if (!models.length) {
      /* 这家没实现 /models —— 不是配置错了，让用户手填 */
      if (aiModelsBox) aiModelsBox.classList.remove('loaded');
      aiModelsNoteText(d.hint || '没拿到模型列表，手填模型名即可');
      return;
    }
    renderAiModels(models);
    aiModelsNoteText('拉到 ' + models.length + ' 个模型，点一下填进上面的输入框');
  };

  B.cleanFakes();
  return;
}

  if (page !== 'dev.html') {
    B.cleanFakes();
    return;
  }

  var dvData = null;
  var stData = null;
  try { dvData = JSON.parse(AndroidBridge.dev()); } catch (e3) {}
  try { stData = JSON.parse(AndroidBridge.settings()); } catch (e4) {}

  if (!dvData || !dvData.ok || !dvData.snapshot) {
    B.cleanFakes();
    return;
  }

  var sn = dvData.snapshot;
  var badge = B.q('.head-badge');
  if (badge) badge.textContent = sn.devMode ? '\u8fd0\u884c\u4e2d' : '\u672a\u5f00\u542f';

  /*
   * 开发者模式的四个开关（真机 bug 修复）
   *
   * 设计稿 dev.html 全是纯 CSS 驱动：`:has(#xxx:checked)` 决定显隐。
   * 点开关只是改 DOM 里 checkbox 的 checked，从不通知原生 ——
   * 看着开了，返回主界面 WebView 重载 dev.html，checkbox 回到未选中，
   * 用户以为「开了又自动关、状态存不住」。
   *
   * 这里把 checkbox 和 prefs 双向接上：
   * · 进页面按真实快照初始化 checked（不留设计稿的假状态）
   * · change 写 prefs，成功后用回读值同步（含互斥结果）
   * · 写失败回滚 UI，不让界面显示没落盘的假状态
   */
  function bindDevSwitch(id, key, initial, afterChange) {
    var el = document.getElementById(id);
    if (!el) return null;
    el.checked = !!initial;
    if (!el.dataset.bound) {
      el.dataset.bound = '1';
      el.addEventListener('change', function () {
        var want = !!el.checked;
        try {
          var r = JSON.parse(AndroidBridge.setDevSwitch(key, want));
          if (!r || !r.ok) throw new Error((r && r.error) || '\u4fdd\u5b58\u5931\u8d25');
          /* 用回读值同步：强制全量/增量互斥后，另一个开关要跟着回退 */
          el.checked = !!r[key];
          if (afterChange) afterChange(want, r);
        } catch (e) {
          el.checked = !want;
        }
      });
    }
    return el;
  }

  bindDevSwitch('dev-en', 'devMode', sn.devMode, function (want) {
    if (badge) badge.textContent = want ? '\u8fd0\u884c\u4e2d' : '\u672a\u5f00\u542f';
    document.documentElement.setAttribute('data-state', want ? 'status' : 'off');
  });
  bindDevSwitch('log-disk', 'persistLogs', sn.persistLogs);
  /*
   * 刮削模式（sync-full / sync-inc）已从本调试页移到设置主页
   * 「影视识别（刮削）」栏 —— 那里是普通用户可见的选项，
   * 绑定代码在 settings.html 分支里，这里不再重复绑定。
   */

  var spDev = B.query();
  var reqState = spDev.get('state');
  var tabState = (reqState === 'logs' || reqState === 'files' || reqState === 'debug' || reqState === 'status')
    ? reqState
    : (sn.devMode ? 'status' : 'off');
  document.documentElement.setAttribute('data-state', tabState);
  var dtRadio = document.getElementById('dt-' + tabState);
  if (dtRadio) dtRadio.checked = true;

  var idxBadge = B.q('.pane-status .dev-card .c-head .kv-v');
  if (idxBadge) {
    var hasIdx = sn.indexNodes > 0;
    idxBadge.textContent = hasIdx ? '\u6b63\u5e38' : '\u672a\u5efa\u7d22\u5f15';
    idxBadge.className = 'kv-v' + (hasIdx ? ' ok' : '');
  }

  var DROP_KEYS = ['\u5f85\u6574\u7406\u76ee\u5f55', '\u6d77\u62a5\u7f13\u5b58\u547d\u4e2d', '\u672c\u6b21\u8017\u65f6'];
  var verStr = (stData && stData.ok && stData.version) ? ('SoPlayer ' + stData.version) : '';
  /*
   * 系统环境：从真实 UA 取 Android 版本，不写死 Android 15。
   * ABI 从 UA 推（WebView 的 UA 带 arm64-v8a / Android 版本号）。
   */
  var sysStr = (function () {
    var ua = navigator.userAgent || '';
    var m = ua.match(/Android\s+([\d.]+)/i);
    var abi = /arm64|aarch64/i.test(ua) ? 'arm64-v8a' : (/x86_64/i.test(ua) ? 'x86_64' : '');
    return (m ? 'Android ' + m[1] : '\u672a\u77e5\u7cfb\u7edf') + (abi ? ' \u00b7 ' + abi : '');
  })();
  var kvValues = {
    '\u5df2\u7d22\u5f15\u6761\u76ee': sn.indexNodes + ' \u6761\uff08' + sn.indexDirs + ' \u76ee\u5f55 \u00b7 ' + sn.indexMediaFiles + ' \u5a92\u4f53\uff09',
    '\u7f13\u5b58\u5927\u5c0f': B.fmtFileSize(sn.indexBytes) || '0 B',
    '\u6700\u8fd1\u540c\u6b65': sn.lastSyncedLabel || '\u4ece\u672a',
    '\u5df2\u5339\u914d\u5f71\u7247': sn.seriesBindings + ' \u90e8 \u00b7 ' + sn.fileBindings + ' \u7ed1\u5b9a',
    '\u6267\u884c\u8def\u5f84': sn.lastSyncDetail || sn.lastSyncMode || '\u672a\u8fd0\u884c',
    '\u5e94\u7528\u7248\u672c': verStr || '\u672a\u77e5',
    '\u7cfb\u7edf\u73af\u5883': sysStr
  };

  B.qa('.pane-status .kv-row').forEach(function (row) {
    var kEl = B.q('.kv-k', row);
    var vEl = B.q('.kv-v', row);
    if (!kEl) return;
    var k = (kEl.textContent || '').trim();
    if (DROP_KEYS.indexOf(k) >= 0) {
      row.parentNode && row.parentNode.removeChild(row);
      return;
    }
    if (vEl && kvValues[k] !== undefined) {
      vEl.textContent = kvValues[k];
    }
  });

  var syncBadge = B.qa('.pane-status .dev-card')[2];
  if (syncBadge) {
    var sb = B.q('.c-head .kv-v', syncBadge);
    if (sb) sb.textContent = sn.lastSyncMode || '\u672a\u8fd0\u884c';
  }

  var logs = dvData.logs || [];
  var logCountEl = B.q('.pane-logs .log-count');
  if (logCountEl) logCountEl.textContent = logs.length + ' \u884c';

  var logLinesBox = B.q('.pane-logs .log-lines');
  if (logLinesBox) {
    logLinesBox.innerHTML = '';
    if (!logs.length) {
      B.emptyState(logLinesBox, '\u6682\u65e0\u8fd0\u884c\u65e5\u5fd7');
    } else {
      logs.forEach(function (raw) {
        var line = document.createElement('div');
        line.className = 'log-line';
        var msgSpan = document.createElement('span');
        msgSpan.textContent = String(raw || '');
        line.appendChild(msgSpan);
        logLinesBox.appendChild(line);
      });
    }
  }


  B.cleanFakes();
})();
