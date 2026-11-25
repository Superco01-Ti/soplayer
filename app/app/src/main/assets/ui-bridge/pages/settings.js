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
      if (swClean && st.archive) {
        swClean.checked = !!st.archive.autoCleanOnStart;
      }
    }

    var eState = B.q('.set-entry .e-state');
    if (eState && dv && dv.ok && dv.snapshot) {
      eState.textContent = dv.snapshot.devMode ? '\u5df2\u5f00\u542f' : '\u5df2\u5173\u95ed';
    }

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
