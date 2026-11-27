(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  var root = document.documentElement;
  var curFid = '0';
  var curName = '';
  /* 面包屑路径栈：[[fid, name], …]，根目录是 ["0", "我的网盘"] */
  var crumbPath = [['0', '\u6211\u7684\u7f51\u76d8']];

  /* ---------- 状态切换 ---------- */
  function setState(s) {
    root.setAttribute('data-state', s);
  }

  /*
   * 画面包屑：按真实路径逐级渲染，点某一级回退到那层。
   * 设计稿原来写死「我的网盘 › 影视 › 剧集/电影/纪录片」，那是底稿。
   */
  function paintCrumbs() {
    var nav = B.q('.crumbs');
    if (!nav) return;
    nav.innerHTML = '';
    crumbPath.forEach(function (node, i) {
      if (i > 0) {
        var sep = document.createElement('span');
        sep.className = 'sep';
        sep.textContent = '\u203a';
        nav.appendChild(sep);
      }
      var a = document.createElement('a');
      a.className = 'crumb-lbl';
      a.href = '#';
      a.textContent = node[1];
      a.addEventListener('click', function (ev) {
        ev.preventDefault();
        /* 回退到这一级：截断路径并拉那一层的目录 */
        crumbPath = crumbPath.slice(0, i + 1);
        paintCrumbs();
        paintTarget(node[0], node[1]);
        try { AndroidBridge.saveFolders(node[0]); } catch (e) {}
      });
      nav.appendChild(a);
    });
  }

  /* ---------- 目标路径显示（底部 + done 态） ---------- */
  function paintTarget(fid, name) {
    curFid = fid;
    curName = name;
    var href = 'drive-files.html?src=quark&fid=' + encodeURIComponent(fid);
    var link = B.q('.confirm .target-link');
    if (link) {
      link.setAttribute('href', href);
      var sp = B.q('span', link);
      if (sp) sp.textContent = name;
    }
    var saved = B.q('.done-view .saved-link');
    if (saved) {
      saved.setAttribute('href', href);
      saved.textContent = name;
    }
  }

  /* ---------- 文件夹列表 ---------- */
  window.__onSaveDirs = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) {
      var box0 = B.q('.folders');
      if (box0) {
        box0.innerHTML = '';
        B.emptyState(box0, (d && d.error) || '\u8bfb\u53d6\u76ee\u5f55\u5931\u8d25');
      }
      return;
    }
    var box = B.q('.folders');
    if (!box) return;
    box.innerHTML = '';
    var items = d.items || [];
    if (!items.length) {
      B.emptyState(box, '\u8fd9\u4e2a\u76ee\u5f55\u4e0b\u6ca1\u6709\u5b50\u6587\u4ef6\u5939');
      return;
    }
    items.forEach(function (it) {
      var lab = document.createElement('label');
      lab.className = 'folder';
      lab.innerHTML =
        '<div class="ico">' +
        '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
        'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
        '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
        '</svg></div>' +
        '<div class="body"><div class="name"></div><div class="meta"></div></div>' +
        '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" ' +
        'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" ' +
        'stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
      B.q('.name', lab).textContent = it.name;
      B.q('.meta', lab).textContent = it.itemCount > 0 ? (it.itemCount + ' \u4e2a\u5b50\u9879') : '\u76ee\u5f55';
      lab.addEventListener('click', function (ev) {
        ev.preventDefault();
        /* 点进子目录：压栈、画面包屑、更新目标路径，再拉那一层 */
        crumbPath.push([it.fid, it.name]);
        paintCrumbs();
        paintTarget(it.fid, it.name);
        try { AndroidBridge.saveFolders(it.fid); } catch (e) {}
      });
      box.appendChild(lab);
    });
  };

  /* ---------- 转存结果（原生异步推回） ---------- */
  window.__onSaveResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      /* 成功：填真实目标路径，切完成态 */
      if (d.target) paintTarget(d.target.fid, d.target.name);
      var nm = B.q('.done-view .t');
      if (nm) nm.textContent = '\u8f6c\u5b58\u5b8c\u6210';
      setState('done');
    } else {
      /* 失败：显示真实原因，切失败态 */
      var reason = B.q('[data-slot="fail-reason"]');
      if (reason) reason.textContent = (d && d.error) || '\u8f6c\u5b58\u5931\u8d25\uff0c\u8bf7\u91cd\u8bd5';
      setState('failed');
    }
  };

  /* ---------- 无待转存上下文：只留空态 ---------- */
  function showNoPending() {
    var browse = B.q('.browse-view');
    if (browse) {
      browse.innerHTML = '';
      B.emptyState(browse, '\u8fd8\u6ca1\u9009\u8981\u8f6c\u5b58\u7684\u4e1c\u897f\n\u4ece\u641c\u7d22\u7ed3\u679c\u6216\u7f51\u76d8\u91cc\u9009\u4e00\u4e2a');
    }
    B.qa('.save-bar, .save-footer, .bottom-bar').forEach(function (bar) {
      bar.style.display = 'none';
    });
  }

  /* ---------- 入口 ---------- */
  var hasPending = false;
  var target = null;
  try {
    var sc = JSON.parse(AndroidBridge.saveContext());
    if (sc && sc.ok) {
      target = sc.target || null;
      if (sc.hasPending) {
        hasPending = true;
        var tEl = B.q('[data-slot="entry-name"]');
        if (tEl) tEl.textContent = sc.entryName;
        var sEl = B.q('[data-slot="entry-sub"]');
        if (sEl) {
          var sizeTxt = B.fmtFileSize(sc.sizeBytes);
          sEl.textContent = (sizeTxt ? sizeTxt + ' \u00b7 ' : '') + (sc.originLabel || '');
        }
      }
    }
  } catch (e) {}

  if (!hasPending) {
    showNoPending();
    B.cleanFakes();
    return;
  }

  /* 目标路径先用原生给的当前值，再拉目录（目录回调会按实际点击更新） */
  if (target) {
    paintTarget(target.fid, target.name);
    /* 根目录固定是「我的网盘」；如果原生给的目标不是根，把它接在根后面 */
    if (target.fid && target.fid !== '0') {
      crumbPath = [['0', '\u6211\u7684\u7f51\u76d8'], [target.fid, target.name]];
    }
  }
  paintCrumbs();

  /* 「转存到当前文件夹」→ 真转存 */
  var goBtn = B.q('.confirm .go');
  if (goBtn) {
    goBtn.removeAttribute('href');
    goBtn.style.cursor = 'pointer';
    goBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (goBtn.getAttribute('data-busy') === '1') return; // 防连点
      goBtn.setAttribute('data-busy', '1');
      setState('saving');
      try {
        AndroidBridge.doSave();
      } catch (e) {
        goBtn.removeAttribute('data-busy');
        setState('browse');
      }
    });
  }

  /* 失败态「重试」→ 再转一次 */
  var retryBtn = B.q('.failed-view [data-action="retry"]');
  if (retryBtn) {
    retryBtn.removeAttribute('href');
    retryBtn.style.cursor = 'pointer';
    retryBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      setState('saving');
      try { AndroidBridge.doSave(); } catch (e) { setState('browse'); }
    });
  }

  /* 拉根目录（真实网盘目录） */
  try { AndroidBridge.saveFolders('0'); } catch (e2) {}

  B.cleanFakes();
})();
