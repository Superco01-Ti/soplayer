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

  /* ============================================================
     pick 态：浏览分享资源 + 多选（夸克原生能力）

     逐级打开、逐级返回、目录内容缓存 —— 和夸克网盘里一致。
     勾选跨目录保留（selected 是全局 map），最后一次性批量转存。
     ============================================================ */
  var shareUrl = '';
  var pickStack = [];              /* [[fid, name], …]，分享内路径 */
  var dirCache = {};               /* fid -> items，浏览过的目录缓存 */
  var selected = {};               /* fid -> {fid,fidToken,name,size,isDir} */

  function renderPickNav() {
    var box = B.q('[data-slot="pick-crumbs"]');
    var up = B.q('.pick-nav .up');
    if (up) up.disabled = pickStack.length === 0;
    if (!box) return;
    box.innerHTML = '';
    var nodes = [['0', '\u5171\u4eab\u6839\u76ee\u5f55']].concat(pickStack);
    nodes.forEach(function (node, i) {
      if (i > 0) {
        var sep = document.createElement('span');
        sep.className = 'sep';
        sep.textContent = '›';
        box.appendChild(sep);
      }
      var b = document.createElement('button');
      b.type = 'button';
      b.textContent = node[1] || '\u672a\u547d\u540d';
      if (i === nodes.length - 1) b.className = 'cur';
      /* 点任意一级回退到那一层（用缓存，不重拉） */
      b.addEventListener('click', (function (level) {
        return function () {
          pickStack = pickStack.slice(0, level);
          var fid = level === 0 ? '0' : pickStack[level - 1][0];
          showDir(fid);
        };
      })(i));
      box.appendChild(b);
    });
  }

  function renderPickList(items) {
    var host = B.q('[data-slot="pick-list"]');
    if (!host) return;
    host.innerHTML = '';
    if (!items || !items.length) {
      var em = document.createElement('div');
      em.className = 'pick-empty';
      em.textContent = '\u8fd9\u4e2a\u76ee\u5f55\u662f\u7a7a\u7684';
      host.appendChild(em);
      return;
    }
    var groups = [
      { key: 'isDir', label: '\u6587\u4ef6\u5939', list: items.filter(function (x) { return x.isDir; }) },
      { key: 'isVideo', label: '\u89c6\u9891', list: items.filter(function (x) { return !x.isDir && x.isVideo; }) },
      { key: 'other', label: '\u5176\u4ed6\u6587\u4ef6', list: items.filter(function (x) { return !x.isDir && !x.isVideo; }) },
    ];
    groups.forEach(function (g) {
      if (!g.list.length) return;
      var gh = document.createElement('div');
      gh.className = 'pick-grp';
      gh.textContent = g.label + ' \u00b7 ' + g.list.length;
      host.appendChild(gh);
      g.list.forEach(function (it) {
        var row = document.createElement('div');
        row.className = 'pick-row' + (selected[it.fid] ? ' on' : '');
        var savable = it.isDir || it.isVideo;
        row.innerHTML =
          '<span class="chk"><svg width="13" height="13" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="3" stroke-linecap="round" stroke-linejoin="round"><path d="m5 12 5 5L20 7"/></svg></span>' +
          '<span class="ico"><svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          (it.isDir
            ? '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>'
            : '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="m10 9 5 3-5 3z"/>') +
          '</svg></span>' +
          '<span class="body"><span class="nm"></span><span class="meta"></span></span>' +
          (it.isDir
            ? '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2.1" stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>'
            : '');
        B.q('.nm', row).textContent = it.name;
        B.q('.meta', row).textContent = it.isDir
          ? ((it.itemCount > 0 ? it.itemCount : 0) + ' \u4e2a\u6587\u4ef6')
          : (B.fmtFileSize(it.sizeBytes) || '\u6587\u4ef6');
        if (!savable) {
          /* 非视频文件不可转存，整行灰掉 */
          row.style.opacity = '.55';
          B.q('.chk', row).style.visibility = 'hidden';
        }
        /* 点勾选框：切换选中（ folders / videos 才可） */
        B.q('.chk', row).addEventListener('click', function (ev) {
          ev.stopPropagation();
          if (!savable) return;
          if (selected[it.fid]) delete selected[it.fid];
          else selected[it.fid] = {
            fid: it.fid, fidToken: it.fidToken || '', name: it.name,
            size: it.sizeBytes || 0, isDir: !!it.isDir,
          };
          row.classList.toggle('on', !!selected[it.fid]);
          refreshPickBar();
        });
        /* 点文件夹主体：进入下一级 */
        if (it.isDir) {
          row.addEventListener('click', function (ev) {
            ev.preventDefault();
            pickStack.push([it.fid, it.name]);
            showDir(it.fid);
          });
        }
        host.appendChild(row);
      });
    });
  }

  function refreshPickBar() {
    var n = Object.keys(selected).length;
    var next = B.q('[data-action="pick-next"]');
    if (next) {
      next.disabled = n === 0;
      next.textContent = '\u4e0b\u4e00\u6b65 \u00b7 \u5df2\u9009 ' + n + ' \u9879';
    }
  }

  /* 展示某个目录：命中缓存就秒显，否则拉（缓存态，返回不重拉） */
  function showDir(fid) {
    renderPickNav();
    if (dirCache[fid]) {
      renderPickList(dirCache[fid]);
      return;
    }
    var host = B.q('[data-slot="pick-list"]');
    if (host) {
      host.innerHTML = '';
      var loading = document.createElement('div');
      loading.className = 'pick-empty';
      loading.textContent = '\u6b63\u5728\u8bfb\u53d6\u76ee\u5f55\u2026';
      host.appendChild(loading);
    }
    try { AndroidBridge.listShare(shareUrl, fid || '0'); } catch (e) {}
  }

  /* 原生回调：分享目录内容（和 share-files 同一个 bridge） */
  window.__onShareListing = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) {
      var host = B.q('[data-slot="pick-list"]');
      if (host) {
        host.innerHTML = '';
        var em = document.createElement('div');
        em.className = 'pick-empty';
        em.textContent = (d && d.error) || '\u8bfb\u53d6\u76ee\u5f55\u5931\u8d25';
        host.appendChild(em);
      }
      return;
    }
    dirCache[d.fid || '0'] = d.items || [];
    renderPickList(dirCache[d.fid || '0']);
  };

  /* 把选中项提交为批量转存：先切 saving，结果由 __onSaveResult 接管 */
  function submitSelected(entries, allFolders) {
    if (!entries.length) return;
    setState('saving');
    try {
      AndroidBridge.saveShareEntries(
        shareUrl,
        JSON.stringify(entries),
        curFid || '0',   /* 当前选中的目标文件夹（browse 态点选后更新） */
      );
    } catch (e) {
      setState('pick');
    }
  }

  function bindPickActions() {
    /* 上一级 */
    var up = B.q('.pick-nav .up');
    if (up) up.addEventListener('click', function () {
      if (!pickStack.length) return;
      pickStack.pop();
      var fid = pickStack.length ? pickStack[pickStack.length - 1][0] : '0';
      showDir(fid);
    });

    /* 转存整个分享：把缓存里所有可转存条目都选上（跨目录） */
    var allBtn = B.q('[data-action="pick-all"]');
    if (allBtn) allBtn.addEventListener('click', function () {
      var all = [];
      Object.keys(dirCache).forEach(function (fid) {
        (dirCache[fid] || []).forEach(function (it) {
          if (it.isDir || it.isVideo) {
            all.push({
              fid: it.fid, fidToken: it.fidToken || '', name: it.name,
              size: it.sizeBytes || 0, isDir: !!it.isDir,
            });
          }
        });
      });
      if (!all.length) {
        var host = B.q('[data-slot="pick-list"]');
        if (host) host.setAttribute('data-hint', '\u8fd9\u4e2a\u5206\u4eab\u91cc\u6ca1\u6709\u53ef\u8f6c\u5b58\u7684\u5185\u5bb9');
        return;
      }
      submitSelected(all, true);
    });

    /* 下一步：把选中项带进 browse 态选目标文件夹 */
    var next = B.q('[data-action="pick-next"]');
    if (next) next.addEventListener('click', function () {
      var ids = Object.keys(selected);
      if (!ids.length) return;
      /* 选中项已存在 selected 里；browse 态的「转存」按钮改走批量 */
      setState('browse');
      var go = B.q('.confirm .go');
      if (go) go.textContent = '\u8f6c\u5b58 ' + ids.length + ' \u9879\u5230\u8fd9\u4e2a\u6587\u4ef6\u5939';
    });
  }

  /*
   * 内部返回栈：让手势返回在 save 页内逐级回退，
   * 而不是一步跳出到搜索主页（Master 强调的「逐级返回」）。
   * 返回 true 表示已处理；false 交给外层 WebView goBack。
   */
  window.__pageBack = function () {
    var st = root.getAttribute('data-state');
    if (st === 'pick') {
      if (pickStack.length) {
        /* 分享目录内逐级返回（用 dirCache，不重拉） */
        pickStack.pop();
        var fid2 = pickStack.length ? pickStack[pickStack.length - 1][0] : '0';
        showDir(fid2);
        return true;
      }
      return false; /* 已在分享根目录 → 退出 save 页 */
    }
    if (st === 'browse') {
      setState('pick');
      refreshPickBar();
      return true;
    }
    if (st === 'done' || st === 'failed') {
      /* 成功/失败页 → 回到选目标文件夹，保留已选内容 */
      var go = B.q('.confirm .go');
      if (go) go.removeAttribute('data-busy');
      setState('browse');
      return true;
    }
    if (st === 'saving') return true; /* 转存中吞掉返回，防误操作 */
    return false;
  };

  /* browse 态「转存」按钮：有分享来源就批量转存选中项，否则走原 doSave */
  function bindBrowseSave() {
    var goBtn = B.q('.confirm .go');
    if (!goBtn) return;
    goBtn.removeAttribute('href');
    goBtn.style.cursor = 'pointer';
    goBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      if (goBtn.getAttribute('data-busy') === '1') return;
      goBtn.setAttribute('data-busy', '1');
      setState('saving');
      var ids = Object.keys(selected);
      if (shareUrl && ids.length) {
        var entries = ids.map(function (k) { return selected[k]; });
        submitSelected(entries, false);
      } else {
        try { AndroidBridge.doSave(); }
        catch (e) { goBtn.removeAttribute('data-busy'); setState('browse'); }
      }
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
        shareUrl = sc.shareUrl || '';
        var tEl = B.q('[data-slot="entry-name"]');
        if (tEl) tEl.textContent = sc.entryName;
        var sEl = B.q('[data-slot="entry-sub"]');
        if (sEl) {
          var sizeTxt = B.fmtFileSize(sc.sizeBytes);
          sEl.textContent = (sizeTxt ? sizeTxt + ' \u00b7 ' : '') + (sc.originLabel || '');
        }
        var pickName = B.q('[data-slot="pick-share-name"]');
        if (pickName) pickName.textContent = sc.entryName;
      }
    }
  } catch (e) {}

  if (!hasPending) {
    showNoPending();
    B.cleanFakes();
    return;
  }

  /*
   * 搜索结果转存：必须带有效分享链接才能逐级浏览。
   * 个别上游结果是无效的（shareUrl 空 / 打不开）—— 明确提示，
   * 不让用户对着一个永远转不了的面板干瞪眼。
   */
  if (!shareUrl) {
    setState('invalid');
    B.cleanFakes();
    return;
  }

  /* 有分享链接 → 进入 pick 态，浏览分享根目录 */
  setState('pick');
  refreshPickBar();
  showDir('0');
  bindPickActions();

  /* 目标路径先用原生给的当前值，再拉目录（目录回调会按实际点击更新） */
  if (target) {
    paintTarget(target.fid, target.name);
    /* 根目录固定是「我的网盘」；如果原生给的目标不是根，把它接在根后面 */
    if (target.fid && target.fid !== '0') {
      crumbPath = [['0', '\u6211\u7684\u7f51\u76d8'], [target.fid, target.name]];
    }
  }
  paintCrumbs();

  /* 目标文件夹确认：有分享来源走批量转存，否则走原 doSave */
  bindBrowseSave();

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
