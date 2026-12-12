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

  function quotaUnitText(bytes) {
    if (!bytes || bytes <= 0) return '';
    return bytes >= 1099511627776 ? 'TB' : 'GB';
  }

  /*
   * 网盘页的账号与源数据。
   *
   * 放顶层是因为「停用 / 移除源」之后要能重新渲染列表 ——
   * 渲染函数在分支外，得能自己拿到最新数据。
   */
  var acc = null;
  var srcs = [];

  /** 重新拉账号和源（源状态变过之后要刷新）。 */
  function reloadSources() {
    try { acc = JSON.parse(AndroidBridge.account()); } catch (e) { acc = null; }
    try {
      var sr = JSON.parse(AndroidBridge.sources());
      if (sr && sr.ok && sr.items) srcs = sr.items;
      else srcs = [];
    } catch (e2) { srcs = []; }
  }

  /**
   * 源列表渲染。
   *
   * 抽成函数是因为「停用 / 移除」之后要能重画一遍 ——
   * 源状态变了，列表得跟着变。
   */
  function renderSources() {
    var srcList = B.q('.source-list');
    if (!srcList) return;
    srcList.innerHTML = '';
    var loggedIn = !!(acc && acc.ok && acc.loggedIn);
    var totalCount = 0;

    if (loggedIn) {
      totalCount++;
      var qaEl = document.createElement('a');
      qaEl.className = 'source';
      qaEl.href = 'drive-files.html?src=quark&fid=0&name=' + encodeURIComponent('\u6211\u7684\u7f51\u76d8');
      var qMeta = (acc.nickname || '\u5df2\u767b\u5f55') +
        (acc.memberType ? ' \u00b7 ' + acc.memberType : '') +
        ' \u00b7 \u4e3b\u5b58\u50a8';
      qaEl.innerHTML =
        '<div class="mark quark">\u5938</div>' +
        '<div class="body"><div class="name">\u5938\u514b\u7f51\u76d8</div><div class="addr"></div></div>' +
        '<span class="state on"><span class="dot"></span>\u5df2\u8fde\u63a5</span>' +
        '<svg class="chev" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
      B.q('.addr', qaEl).textContent = qMeta;
      srcList.appendChild(qaEl);
    }

    srcs.forEach(function (s) {
      if (s.enabled) totalCount++;
      var a = document.createElement('a');
      a.className = 'source';
      var kUp = (s.kind || 'webdav').toUpperCase();
      var sName = s.displayName || kUp;
      a.href = s.enabled
        ? ('drive-files.html?src=' + encodeURIComponent(s.id) + '&fid=0&name=' + encodeURIComponent(sName))
        : ('connect.html?state=' + (s.kind === 'smb' ? 'smb' : 'webdav'));
      a.innerHTML =
        '<div class="mark nas"><svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
        '<rect x="2" y="3" width="20" height="6" rx="2"/><rect x="2" y="15" width="20" height="6" rx="2"/>' +
        '<path d="M6 6h.01M6 18h.01"/></svg></div>' +
        '<div class="body"><div class="name"></div><div class="addr"></div></div>' +
        '<span class="state ' + (s.enabled ? 'on' : 'off') + '"><span class="dot"></span>' +
        (s.enabled ? '\u5df2\u8fde\u63a5' : '\u672a\u8fde\u63a5') + '</span>' +
        /* 「更多」：停用 / 移除。夸克那行不加（内置源关不掉） */
        '<span class="more-btn" data-src-more="' + esc(s.id) + '" role="button" aria-label="\u6e90\u64cd\u4f5c">' +
        '<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round">' +
        '<circle cx="12" cy="5" r="1.4"/><circle cx="12" cy="12" r="1.4"/><circle cx="12" cy="19" r="1.4"/></svg>' +
        '</span>';
      B.q('.name', a).textContent = sName;
      B.q('.addr', a).textContent = kUp + (s.baseUrl ? ' \u00b7 ' + s.baseUrl : '');
      srcList.appendChild(a);
    });

    var cntSpan = srcList.previousElementSibling ? B.q('span', srcList.previousElementSibling) : null;
    if (cntSpan) cntSpan.textContent = totalCount + ' \u4e2a\u5df2\u63a5\u5165';
  }

  /*
   * 缩略图。
   *
   * ## 为什么是 base64 而不是图片地址
   *
   * 夸克的缩略图是两步跳转，CDN 地址里的 auth_key **约 3 小时过期**
   * —— 直接把地址发给页面，过一会儿列表就全是裂图。
   * 后端把字节存本地再内联给我们（见 WebSupport.thumbnail）。
   *
   * ## 为什么要分发
   *
   * 桥接的回调是全局的（window.__onThumb），不带"这是谁的图"。
   * 所以这里按请求顺序排队，回调来了按序认领。
   */
  var thumbQueue = [];

  function requestThumb(fid, holder) {
    if (!holder) return;
    thumbQueue.push({ fid: fid, holder: holder });
    try { AndroidBridge.thumbnail(fid); } catch (e) {}
  }

  window.__onThumb = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    var job = thumbQueue.shift();
    if (!job) return;
    var data = d && d.data;
    if (!data) return; /* 没缩略图 —— 保留渐变占位 */
    var holder = job.holder;
    if (!holder || !holder.parentNode) return;
    var img = document.createElement('img');
    img.src = 'data:image/jpeg;base64,' + data;
    img.alt = '';
    img.style.cssText = 'position:absolute;inset:0;width:100%;height:100%;object-fit:cover;';
    /* 缩略图盖在渐变上，播放键浮在上面 */
    holder.insertBefore(img, holder.firstChild);
  };

  if (page === 'drive.html') {
    var cat = null;
    reloadSources();
    try { cat = JSON.parse(AndroidBridge.catalog()); } catch (e3) {}

    var loggedIn = !!(acc && acc.ok && acc.loggedIn);
    if (!loggedIn && !srcs.length) {
      document.documentElement.setAttribute('data-state', 'empty');
      /*
       * 设计稿在 connected-view（empty 态被 CSS 藏着）里写死了三个假源
       * （夸克 / 家庭 NAS / 办公室共享）。虽然看不见，但它们仍是
       * 「留着等擦的假数据」—— 按 6.1 数据契约，空态就该真的空。
       * 直接清空列表容器，避免哪天 state 切换把它们放出来。
       */
      var hiddenList = B.q('.source-list');
      if (hiddenList) hiddenList.innerHTML = '';
      B.cleanFakes();
      return;
    }

    document.documentElement.setAttribute('data-state', 'connected');

    var accCard = B.q('.account-card');
    if (accCard) {
      if (!loggedIn) {
        accCard.style.display = 'none';
      } else {
        var nick = acc.nickname || '\u5df2\u767b\u5f55';
        var av = B.q('.acc-avatar', accCard);
        if (av) av.textContent = nick.charAt(0);
        var nm = B.q('.acc-name', accCard);
        if (nm) {
          nm.textContent = nick;
          if (acc.memberType) {
            var vip = document.createElement('span');
            vip.className = 'vip';
            vip.textContent = acc.memberType;
            nm.appendChild(vip);
          }
        }
        var sub = B.q('.acc-sub', accCard);
        if (sub) {
          sub.textContent = '\u5938\u514b\u7f51\u76d8' + (acc.uidTail ? ' \u00b7 \u5c3e\u53f7 ' + acc.uidTail : '');
        }
        var quota = B.q('.quota', accCard);
        if (quota) {
          if (acc.totalBytes > 0) {
            var usedNum = B.fmtBytes(acc.usedBytes) || '0';
            var usedU = quotaUnitText(acc.usedBytes) || 'GB';
            var totNum = B.fmtBytes(acc.totalBytes);
            var totU = quotaUnitText(acc.totalBytes);
            var pct = Math.min(100, Math.round(acc.usedBytes * 100 / acc.totalBytes));
            var qn = B.q('.quota-num', quota);
            if (qn) qn.innerHTML = esc(usedNum) + ' <span class="unit">' + usedU + ' \u5df2\u7528</span>';
            var qp = B.q('.quota-pct', quota);
            if (qp) qp.textContent = '\u5171 ' + totNum + ' ' + totU + ' \u00b7 ' + pct + '%';
            var qbi = B.q('.quota-bar i', quota);
            if (qbi) qbi.style.width = pct + '%';
            var ql = B.q('.quota-legend', quota);
            if (ql) ql.style.display = 'none';
          } else {
            quota.style.display = 'none';
          }
        }
      }
    }

    if (cat && cat.ok) {
      var stats = B.qa('.stats .stat .n');
      var vals = [
        cat.total || 0,
        cat.tvTotal || 0,
        cat.movieTotal || 0,
        cat.varietyTotal || 0
      ];
      stats.forEach(function (el, i) {
        if (vals[i] !== undefined) el.textContent = String(vals[i]);
      });
    }

    /* 源列表单独抽成函数 —— 停用/移除后要能重新渲染 */
    renderSources();

    /*
     * ==================== 退出网盘登录 ====================
     *
     * ## 为什么必须绑在这里（真机 bug：点了没反应）
     *
     * 第一版把这段放在文件末尾，以为那里是公共收尾 ——
     * 但这个分支 L221 就 `return` 了，文件末尾的代码对 drive.html
     * 根本不执行，按钮等于没绑事件，点了毫无反应。
     *
     * ## 为什么需要这个功能
     *
     * 早先只有登录没有退出 —— 用户想换号或断开授权只能卸载 App。
     *
     * ## 为什么点两下
     *
     * 退出会清凭据、重新登录要扫码，代价不小；但也不该弹确认框
     * （低频操作用弹窗太重）。折中：第一下变「确认退出？」，
     * 3 秒内再点才真退出。误触零成本，真要退出也不麻烦。
     */
    (function () {
      var btn = B.q('[data-action="logout"]');
      if (!btn) return;

      var armed = false;
      var armTimer = null;
      var ORIGINAL = '\u9000\u51fa\u767b\u5f55';

      function disarm() {
        armed = false;
        btn.textContent = ORIGINAL;
        if (armTimer) { clearTimeout(armTimer); armTimer = null; }
      }

      btn.addEventListener('click', function (ev) {
        ev.preventDefault();
        ev.stopPropagation();

        if (!armed) {
          armed = true;
          btn.textContent = '\u786e\u8ba4\u9000\u51fa\uff1f';
          armTimer = setTimeout(disarm, 3000);
          return;
        }

        /* 第二下：真退出 */
        disarm();
        btn.disabled = true;
        btn.textContent = '\u6b63\u5728\u9000\u51fa\u2026';

        /*
         * 兜底重载。
         *
         * 万一桥接调用卡住（线程问题 / 原生侧没返回），
         * 也不能让用户永远停在「正在退出…」—— 凭据通常已经清了，
         * 重载一次就能看到真实状态。
         *
         * ## 必须用原生 reloadPage，不能 location.reload()
         *
         * 页面是 loadDataWithBaseURL 加载的内存数据，不是真 URL。
         * JS 的 location.reload() 会去请求 baseURL，落到 Android WebView
         * 的通用「网页无法打开」页 —— 真机就出现过：点退出后不是回到
         * App 的未登录态，而是系统错误页，得重启 App 才恢复。
         * reloadPage() 走原生 loadPage，从 assets 重新内联注入，正确。
         */
        var reloadTimer = setTimeout(function () {
          try { AndroidBridge.reloadPage(); } catch (e) {}
        }, 1500);

        var res = null;
        try {
          res = JSON.parse(AndroidBridge.logout());
        } catch (e) {
          res = null;
        }

        if (res && res.ok) {
          /*
           * 退出成功 → 走原生重载本页。
           *
           * ## 为什么不用 navigate / location.reload
           *
           * navigate('drive.html') 对 root tab 只切可见性、不重新加载，
           * DOM 原封不动 → 按钮停在「正在退出…」。
           * location.reload() 则去请求 loadDataWithBaseURL 的 baseURL，
           * 落到 Android WebView 通用网络错误页。
           *
           * reloadPage() 让原生从 assets 重新内联注入，
           * 页面按未登录态整体重渲染，最干净。
           */
          clearTimeout(reloadTimer);
          try {
            AndroidBridge.reloadPage();
          } catch (e2) {
            /* 极少见：桥接不可用 → 至少恢复按钮，别让用户卡死 */
            btn.disabled = false;
            btn.textContent = ORIGINAL;
          }
        } else {
          btn.disabled = false;
          btn.textContent = (res && res.error) || '\u9000\u51fa\u5931\u8d25\uff0c\u91cd\u8bd5';
          armTimer = setTimeout(disarm, 3000);
        }
      });
    })();

    B.cleanFakes();
    return;
  }

  if (page !== 'drive-files.html') {
    B.cleanFakes();
    return;
  }

  /*
   * 音频判定留在前端（后端目前只判视频）。
   * 视频不要在这里另写一份 —— 用 entries 里的 `isVideo`，
   * 判据统一收在 VideoGuard，避免两边分裂。
   */
  var AUDIO_EXT = /\.(mp3|flac|aac|wav|m4a|ogg|ape|opus)$/i;

  var dp = B.query();
  var src = dp.get('src') || 'quark';
  var curFid = dp.get('fid') || '0';
  var curNameParam = dp.get('name') || '';
  var isExternal = src !== 'quark';

  var srcLabel = '\u5938\u514b\u7f51\u76d8';
  var extRootName = '\u5916\u90e8\u5b58\u50a8';
  var aInfo = null;
  try {
    if (!isExternal) {
      aInfo = JSON.parse(AndroidBridge.account());
      srcLabel = '\u5938\u514b\u7f51\u76d8' + (aInfo && aInfo.nickname ? ' \u00b7 ' + aInfo.nickname : '');
    } else {
      var sList = JSON.parse(AndroidBridge.sources());
      if (sList && sList.items) {
        for (var si = 0; si < sList.items.length; si++) {
          if (sList.items[si].id === src) {
            extRootName = sList.items[si].displayName || extRootName;
            srcLabel = extRootName + ' \u00b7 ' + (sList.items[si].kind || '').toUpperCase();
            break;
          }
        }
      }
    }
  } catch (e4) {}

  var rootName = isExternal ? extRootName : '\u6211\u7684\u7f51\u76d8';
  var curName = curNameParam || (curFid === '0' ? rootName : curFid);

  var trailKey = 'so_trail_' + src;
  var trail = [{ fid: '0', name: rootName }];
  if (curFid !== '0') {
    if (dp.get('reset') === '1') {
      trail.push({ fid: curFid, name: curName });
    } else {
      try {
        var saved = JSON.parse(sessionStorage.getItem(trailKey) || '[]');
        if (Array.isArray(saved) && saved.length) trail = saved;
      } catch (e5) {}
      var foundAt = -1;
      for (var ti = 0; ti < trail.length; ti++) {
        if (trail[ti].fid === curFid) { foundAt = ti; break; }
      }
      if (foundAt >= 0) {
        trail = trail.slice(0, foundAt + 1);
      } else {
        trail.push({ fid: curFid, name: curName });
      }
    }
  }
  try { sessionStorage.setItem(trailKey, JSON.stringify(trail)); } catch (e6) {}

  document.documentElement.setAttribute('data-state', isExternal ? 'external' : 'browse');

  var h1 = B.q('.head-title h1');
  if (h1) h1.textContent = curName;

  var subTarget = B.q(isExternal ? '.only-flex-external span:last-child' : '.only-flex-quark span:last-child');
  if (subTarget) subTarget.textContent = srcLabel;

  var crumbsEl = B.q('.crumbs');
  if (crumbsEl) {
    if (trail.length > 1) {
      var line = document.createElement('div');
      line.className = 'crumbs-line';
      trail.forEach(function (c, idx) {
        if (idx > 0) {
          var sep = document.createElement('span');
          sep.className = 'sep';
          sep.textContent = '\u203a';
          line.appendChild(sep);
        }
        if (idx < trail.length - 1) {
          var a = document.createElement('a');
          a.href = 'drive-files.html?src=' + encodeURIComponent(src) +
            '&fid=' + encodeURIComponent(c.fid) + '&name=' + encodeURIComponent(c.name);
          a.textContent = c.name;
          line.appendChild(a);
        } else {
          var curSpan = document.createElement('span');
          curSpan.className = 'cur';
          curSpan.textContent = c.name;
          line.appendChild(curSpan);
        }
      });
      crumbsEl.innerHTML = '';
      crumbsEl.appendChild(line);
      crumbsEl.classList.add('has-trail');
    } else {
      crumbsEl.innerHTML = '';
      crumbsEl.classList.remove('has-trail');
    }
  }

  function folderUrl(fid, name) {
    return 'drive-files.html?src=' + encodeURIComponent(src) +
      '&fid=' + encodeURIComponent(fid) + '&name=' + encodeURIComponent(name);
  }

  /* ============================================================
     长按重命名

     ## 规则照抄重构前的 DrivePage
     · 长按触发（不是点击）—— 早先拆成两个修饰符会互相抢事件，
       长按大概率不触发，所以这里用同一个监听器区分时长
     · **只有夸克源能长按**：外部源（WebDAV/SMB）的 fid 是路径，
       quark.rename 必然失败，还会弹误导性的「请先登录夸克」
     · **禁用项（其他文件）不给长按** —— 它们设计成不可交互，
       允许改名会破坏这个约定
     ============================================================ */

  var LONG_PRESS_MS = 550;
  var renamingFid = '';
  var renamingName = '';

  /* 打开重命名弹层：填真实原名 / 扩展名，光标停在扩展名前 */
  function openRename(fid, name) {
    renamingFid = fid;
    renamingName = name;

    var dot = name.lastIndexOf('.');
    /* 扩展名：点在开头（.gitignore）算没有扩展名 */
    var ext = dot > 0 ? name.substring(dot) : '';
    var base = dot > 0 ? name.substring(0, dot) : name;

    var origEl = B.q('[data-slot="rename-orig"]');
    if (origEl) origEl.textContent = name;
    var extEl = B.q('[data-slot="rename-ext"]');
    if (extEl) {
      extEl.textContent = ext;
      /* 没有扩展名时把扩展名槽藏起来 */
      extEl.style.display = ext ? '' : 'none';
    }
    var field = B.q('[data-slot="rename-field"]');
    if (field) {
      field.value = base;
      /* 光标默认落在扩展名前（用户直接改主名，后缀保留） */
      try { field.focus(); field.setSelectionRange(base.length, base.length); } catch (e) {}
    }

    /* 打开弹层：走设计稿预留的 #rn-toggle 通道（页内切换，不进返回栈） */
    var tgl = document.getElementById('rn-toggle');
    if (tgl && !tgl.checked) tgl.checked = true;
  }

  function closeRename() {
    var tgl = document.getElementById('rn-toggle');
    if (tgl) tgl.checked = false;
    renamingFid = '';
    renamingName = '';
    var errEl = B.q('.rename-err');
    if (errEl) errEl.textContent = '';
  }

  /* 原生重命名结果 */
  window.__onRenameResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      closeRename();
      /* 成功：重新拉目录，列表用新名字 */
      requestDir();
    } else {
      /* 失败：弹层留着，让用户能改（直接关掉等于让用户重填一遍） */
      var errEl = B.q('.rename-err');
      if (errEl) {
        errEl.textContent = (d && d.error) || '\u91cd\u547d\u540d\u5931\u8d25';
        errEl.classList.add('show');
        errEl.style.display = '';
      }
    }
  };

  /* 「确定」→ 真重命名 */
  function bindRenameConfirm() {
    var btn = B.q('[data-action="rename-confirm"]');
    if (btn) {
      btn.addEventListener('click', function (ev) {
        /* 阻止 label 自动切换 checkbox —— 失败时弹层要留着 */
        ev.preventDefault();
        if (!renamingFid) return;
        var field = B.q('[data-slot="rename-field"]');
        var extEl = B.q('[data-slot="rename-ext"]');
        var base = field ? field.value.trim() : '';
        var ext = extEl ? extEl.textContent.trim() : '';
        if (!base) {
          var e0 = B.q('.rename-err');
          if (e0) {
            e0.textContent = '\u540d\u5b57\u4e0d\u80fd\u4e3a\u7a7a';
            e0.classList.add('show');
            e0.style.display = '';
          }
          return;
        }
        var errEl = B.q('.rename-err');
        if (errEl) { errEl.textContent = ''; errEl.classList.remove('show'); errEl.style.display = 'none'; }
        try {
          AndroidBridge.rename(renamingFid, base + ext, src);
        } catch (e) {}
      });
    }

    /*
     * 「取消」/ 点遮罩：设计稿用 label 切 checkbox 关弹层，
     * 这里跟着清一次状态（否则下次长按会带着上次的 fid）。
     *
     * ## 必须排除「确定」按钮
     *
     * .btn-confirm 也是 .rn-inpage —— 一并绑上清理的话，
     * 点确定时清理监听器会在 confirm 监听器**之后**执行，
     * 把刚显示的错误提示又清掉（还把 fid 也清了）。
     * 所以这里只绑「取消」和遮罩。
     */
    B.qa('.rename-actions .btn-cancel.rn-inpage, .rename-backdrop.rn-inpage').forEach(function (el) {
      el.addEventListener('click', function () {
        renamingFid = '';
        renamingName = '';
        var errEl = B.q('.rename-err');
        if (errEl) { errEl.textContent = ''; errEl.classList.remove('show'); errEl.style.display = 'none'; }
      });
    });
  }

  /*
   * 给一行加长按重命名。
   * 点击照旧（进目录 / 播放），长按 550ms 弹重命名。
   */
  function bindLongPress(el, fid, name) {
    if (isExternal) return; /* 外部源不给长按 */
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
        openRename(fid, name);
      }, LONG_PRESS_MS);
    }, { passive: true });

    ['touchend', 'touchcancel', 'touchmove'].forEach(function (ev) {
      el.addEventListener(ev, clear, { passive: true });
    });

    /* 长按后紧跟的 click 要吞掉，否则会误触发「进目录」 */
    el.addEventListener('click', function (ev) {
      if (fired) {
        fired = false;
        ev.preventDefault();
        ev.stopPropagation();
        return;
      }
    }, true);

    /* 桌面端（无触摸）：右键也能改 */
    el.addEventListener('contextmenu', function (ev) {
      ev.preventDefault();
      openRename(fid, name);
    });
  }

  function requestDir() {
    var box = B.q('.dir-content');
    /*
     * 空数据态（未登录）根本不该发 listDir —— 发了必然 401，
     * 后端返回的 `require login [guest]` 是内部错误原文，
     * 直接上屏就是在用户面前暴露后端黑话。
     * 这里短路成引导空态，既不发无效请求，也不漏错误原文。
     */
    if (!isExternal && aInfo && !aInfo.loggedIn) {
      if (box) {
        B.emptyState(box, '\u8fd8\u6ca1\u6709\u8fde\u63a5\u5938\u514b\u7f51\u76d8\n\u8bf7\u5230\u300c\u7f51\u76d8\u300d\u9875\u5b8c\u6210\u8fde\u63a5\u540e\u518d\u6d4f\u89c8\u76ee\u5f55');
      }
      return;
    }
    if (box) B.emptyState(box, '\u6b63\u5728\u52a0\u8f7d\u76ee\u5f55...');
    try {
      AndroidBridge.listDir(curFid, src);
    } catch (e) {
      if (box) B.emptyState(box, '\u52a0\u8f7d\u76ee\u5f55\u5931\u8d25');
    }
  }

  B.qa('.rf-quark, .rf-ext, .rf-needs, .rf-empty').forEach(function (btn) {
    btn.setAttribute('data-bridge-manual', '1');
    btn.addEventListener('click', function (ev) {
      ev.preventDefault();
      requestDir();
    });
  });

  window.__onDir = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    var box = B.q('.dir-content');
    if (!box) return;

    if (!d || !d.ok) {
      document.documentElement.setAttribute('data-state', isExternal ? 'external' : 'browse');
      /*
       * 后端错误原文（require login / HTTP 401 / 超时…）不直接给用户看。
       * 只把「登录态失效」这一类翻成引导，其余统一中文兜底。
       */
      var err = String((d && d.error) || '');
      var msg = /login|auth|401|cookie/i.test(err)
        ? '\u767b\u5f55\u6001\u5df2\u5931\u6548\n\u8bf7\u5230\u300c\u7f51\u76d8\u300d\u9875\u91cd\u65b0\u8fde\u63a5'
        : '\u52a0\u8f7d\u76ee\u5f55\u5931\u8d25\n\u8bf7\u7a0d\u540e\u91cd\u8bd5';
      B.emptyState(box, msg);
      return;
    }

    var entries = d.entries || [];
    if (!entries.length) {
      if (!isExternal && curFid === '0') {
        document.documentElement.setAttribute('data-state', 'empty');
      } else {
        document.documentElement.setAttribute('data-state', isExternal ? 'external' : 'browse');
        B.emptyState(box, '\u8fd9\u4e2a\u76ee\u5f55\u662f\u7a7a\u7684');
      }
      return;
    }

    document.documentElement.setAttribute('data-state', isExternal ? 'external' : 'browse');
    box.innerHTML = '';

    var dirs = [];
    var videos = [];
    var audios = [];
    var others = [];
    entries.forEach(function (item) {
      if (item.isDir) dirs.push(item);
      /*
       * 视频判定用**后端给的 isVideo**，不要在前端自己写正则。
       *
       * 早先这里有个本地的 `VIDEO_EXT`（带 `$` 锚定、还多了个 iso），
       * 和后端 `VideoGuard` 的口径分裂：
       *
       *   100_MiU_Bubble_Gum_1080p.mp4 | Bunkr
       *
       * 后端改宽之后认得这是视频、`isVideo=true`，
       * 前端却按自己的旧正则判成「其他文件」——
       * 用户看到的就是「视频还在，但网盘页不把它当视频」
       * （实测云收藏 172 个文件里 60 个被这样错分类）。
       *
       * 判据收在后端一处（[VideoGuard.isVideoName]），
       * 前端只做展示，不再重复实现规则。
       */
      else if (item.isVideo) videos.push(item);
      else if (AUDIO_EXT.test(item.name || '')) audios.push(item);
      else others.push(item);
    });

    var summary = document.createElement('div');
    summary.className = 'dir-summary';
    var sumParts = [];
    if (dirs.length) sumParts.push(dirs.length + ' \u4e2a\u6587\u4ef6\u5939');
    if (videos.length) sumParts.push(videos.length + ' \u4e2a\u89c6\u9891');
    if (audios.length) sumParts.push(audios.length + ' \u4e2a\u97f3\u9891');
    if (others.length) sumParts.push(others.length + ' \u4e2a\u6587\u4ef6');
    var cntEl = document.createElement('div');
    cntEl.className = 'dir-count';
    cntEl.textContent = sumParts.join(' \u00b7 ');
    summary.appendChild(cntEl);
    if (isExternal) {
      var cap = document.createElement('span');
      cap.className = 'cap-tag';
      cap.textContent = '\u5916\u90e8\u6e90\u53ea\u8bfb';
      summary.appendChild(cap);
    }
    box.appendChild(summary);

    function addGroup(label, count) {
      var g = document.createElement('div');
      g.className = 'grp';
      g.innerHTML = esc(label) + ' <span class="n">' + count + '</span>';
      box.appendChild(g);
    }

    if (dirs.length) {
      addGroup('\u6587\u4ef6\u5939', dirs.length);
      dirs.forEach(function (f) {
        var a = document.createElement('a');
        a.className = 'folder';
        a.href = folderUrl(f.fid, f.name);
        a.innerHTML =
          '<div class="ico"><svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/></svg></div>' +
          '<div class="body"><div class="name"></div><div class="meta">\u76ee\u5f55</div></div>' +
          '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
        B.q('.name', a).textContent = f.name || '';
        /* 文件夹也能重命名（夸克源） */
        bindLongPress(a, f.fid, f.name || '');
        box.appendChild(a);
      });
    }

    if (videos.length) {
      addGroup('\u89c6\u9891', videos.length);
      videos.forEach(function (v) {
        var a = document.createElement('a');
        a.className = 'vid';
        a.href = 'javascript:void(0)';
        var sz = B.fmtFileSize(v.size);
        a.innerHTML =
          '<div class="thumb"><div class="play"><i></i></div></div>' +
          '<div class="body"><div class="name"></div><div class="meta"></div></div>';
        B.q('.name', a).textContent = v.name || '';
        B.q('.meta', a).textContent = sz || '\u89c6\u9891';
        a.addEventListener('click', function (ev) {
          ev.preventDefault();
          try { AndroidBridge.play(v.fid, v.name || '', false); } catch (err) {}
        });
        /* 视频也能重命名 */
        bindLongPress(a, v.fid, v.name || '');
        box.appendChild(a);
        /* 缩略图：异步拿，拿到再换掉渐变占位 */
        requestThumb(v.fid, B.q('.thumb', a));
      });
    }

    if (audios.length) {
      addGroup('\u97f3\u9891', audios.length);
      audios.forEach(function (au) {
        var a = document.createElement('a');
        a.className = 'audio-row';
        a.href = 'javascript:void(0)';
        var sz = B.fmtFileSize(au.size);
        a.innerHTML =
          '<div class="audio-ico"><svg width="19" height="19" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          '<path d="M9 18V5l12-2v13"/><circle cx="6" cy="18" r="3"/><circle cx="18" cy="16" r="3"/></svg></div>' +
          '<div class="body"><div class="name"></div><div class="meta"></div></div>' +
          '<span class="play-chip">\u64ad\u653e</span>';
        B.q('.name', a).textContent = au.name || '';
        B.q('.meta', a).textContent = sz || '\u97f3\u9891';
        a.addEventListener('click', function (ev) {
          ev.preventDefault();
          try { AndroidBridge.play(au.fid, au.name || '', false); } catch (err) {}
        });
        box.appendChild(a);
      });
    }

    if (others.length) {
      addGroup('\u5176\u4ed6\u6587\u4ef6', others.length);
      others.forEach(function (o) {
        var row = document.createElement('div');
        row.className = 'file';
        row.setAttribute('aria-disabled', 'true');
        var sz = B.fmtFileSize(o.size);
        row.innerHTML =
          '<div class="ico"><svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          '<path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><path d="M14 2v6h6"/></svg></div>' +
          '<div class="body"><div class="name"></div><div class="size"></div></div>' +
          '<span class="nonmedia-tag">\u975e\u5a92\u4f53</span>';
        B.q('.name', row).textContent = o.name || '';
        B.q('.size', row).textContent = sz || '\u6587\u4ef6';
        box.appendChild(row);
      });
    }
  };

  requestDir();
  bindRenameConfirm();
  /* ============================================================
     自建源管理：停用 / 启用 / 移除

     「更多」按钮 → 菜单 → 动作。
     移除是不可逆的（删掉连接配置），所以要二次确认。
     ============================================================ */

  var curSrc = null;

  function srcMenuState(s) {
    document.documentElement.setAttribute('data-state', s);
  }

  function openSrcMenu(id) {
    var s = null;
    for (var i = 0; i < srcs.length; i++) {
      if (srcs[i].id === id) { s = srcs[i]; break; }
    }
    if (!s) return;
    curSrc = s;
    var title = B.q('[data-slot="src-menu-title"]');
    if (title) title.textContent = s.displayName || s.id;
    var sub = B.q('[data-slot="src-menu-sub"]');
    if (sub) {
      sub.textContent = (s.kind || '').toUpperCase() + (s.baseUrl ? ' \u00b7 ' + s.baseUrl : '');
    }
    var label = B.q('[data-slot="src-toggle-label"]');
    if (label) {
      label.textContent = s.enabled ? '\u505c\u7528\u8fd9\u4e2a\u6e90' : '\u542f\u7528\u8fd9\u4e2a\u6e90';
    }
    srcMenuState('src-menu');
  }

  /* 「更多」按钮的点击 —— 委托到容器上绑定 */
  var srcList2 = B.q('.source-list');
  if (srcList2) {
    srcList2.addEventListener('click', function (ev) {
      var btn = ev.target.closest ? ev.target.closest('[data-src-more]') : null;
      if (!btn) return;
      ev.preventDefault();
      ev.stopPropagation();
      openSrcMenu(btn.getAttribute('data-src-more'));
    });
  }

  var srcToggleBtn = B.q('[data-action="src-toggle"]');
  if (srcToggleBtn) {
    srcToggleBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (!curSrc) return;
      var res = null;
      try {
        res = JSON.parse(AndroidBridge.setSourceEnabled(curSrc.id, !curSrc.enabled));
      } catch (e) {}
      if (res && res.ok) {
        srcMenuState('idle');
        /* 源状态变了 —— 重新拉数据再画，列表才跟得上 */
        reloadSources();
        renderSources();
      }
    });
  }

  var srcRemoveBtn = B.q('[data-action="src-remove"]');
  if (srcRemoveBtn) {
    srcRemoveBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (!curSrc) return;
      /* 移除不可逆 —— 二次确认 */
      var name = curSrc.displayName || curSrc.id;
      if (!window.confirm('\u786e\u5b9a\u8981\u79fb\u9664\u300c' + name + '\u300d\uff1f\n\u8fde\u63a5\u914d\u7f6e\u4f1a\u88ab\u5220\u6389\uff0c\u53ef\u4ee5\u4e4b\u540e\u91cd\u65b0\u6dfb\u52a0\u3002')) {
        return;
      }
      var res = null;
      try {
        res = JSON.parse(AndroidBridge.removeSource(curSrc.id));
      } catch (e) {}
      if (res && res.ok) {
        srcMenuState('idle');
        reloadSources();
        renderSources();
      }
    });
  }

  var srcCloseBtn = B.q('[data-action="src-menu-close"]');
  if (srcCloseBtn) {
    srcCloseBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      srcMenuState('idle');
    });
  }

  /* 点遮罩关菜单 */
  var srcMask = B.q('.src-menu');
  if (srcMask) {
    srcMask.addEventListener('click', function (ev) {
      if (ev.target !== srcMask) return;
      srcMenuState('idle');
    });
  }

  B.cleanFakes();
})();

