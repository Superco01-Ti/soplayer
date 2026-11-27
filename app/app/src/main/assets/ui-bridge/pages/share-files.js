(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  var root = document.documentElement;
  var shareUrl = '';
  var curFid = '0';
  /* 路径栈：[[fid, name], …]，根是分享根目录 */
  var crumbPath = [];

  function setState(s) {
    root.setAttribute('data-state', s);
  }

  /* ---------- 顶栏标题：当前目录名；根目录用分享根名 ----------
   * 设计稿原有写死的「谷雨 2026 全 30 集…」是底稿 ——
   * 真机没有 mock 运行时会原样露出，已清空为槽位，这里按真实数据填。
   */
  function paintTitle() {
    var tt = B.q('[data-slot="share-title"]');
    if (!tt) return;
    var last = crumbPath[crumbPath.length - 1];
    /* 根目录（fid=0）时用分享根名，子目录用当前目录名 */
    tt.textContent = (last && last[1]) || '';
  }

  /* 文件数 / 总大小：从真实条目统计，不用设计稿假值 */
  function paintMeta(items) {
    var el = B.q('[data-slot="share-meta"]');
    if (!el) return;
    el.innerHTML = '';
    var list = items || [];
    var n = document.createElement('span');
    n.textContent = list.length + ' 个文件';
    el.appendChild(n);
    var size = B.fmtFileSize(list.reduce(function (sum, x) { return sum + (x.sizeBytes || 0); }, 0));
    if (size) {
      var sep = document.createElement('span');
      sep.className = 'sep';
      sep.textContent = '·';
      var sz = document.createElement('span');
      sz.textContent = size;
      el.appendChild(sep);
      el.appendChild(sz);
    }
  }

  /* ---------- 底部统计 ---------- */
  function paintSummary(items) {
    var folders = 0;
    var videos = 0;
    var bytes = 0;
    (items || []).forEach(function (it) {
      if (it.isDir) folders++;
      else if (it.isVideo) videos++;
      if (it.sizeBytes) bytes += it.sizeBytes;
    });
    var el = B.q('[data-slot="share-summary"]');
    if (!el) return;
    var parts = [];
    if (folders) parts.push(folders + ' \u4e2a\u6587\u4ef6\u5939');
    if (videos) parts.push(videos + ' \u4e2a\u89c6\u9891');
    var sizeTxt = B.fmtFileSize(bytes);
    if (sizeTxt) parts.push(sizeTxt);
    el.textContent = parts.join(' \u00b7 ') || '\u7a7a\u5206\u4eab';
  }

  /* ---------- 渲染列表 ---------- */
  function renderList(d) {
    var host = B.q('[data-slot="share-list"]');
    if (!host) return;
    host.innerHTML = '';

    var items = (d.items || []);
    if (!items.length) {
      setState('empty');
      return;
    }

    var folders = items.filter(function (x) { return x.isDir; });
    var videos = items.filter(function (x) { return x.isVideo; });
    var others = items.filter(function (x) { return !x.isDir && !x.isVideo; });

    function group(label, n) {
      var g = document.createElement('div');
      g.className = 'grp';
      g.innerHTML = label + ' <span class="n">' + n + '</span>';
      return g;
    }

    /* 文件夹 */
    if (folders.length) {
      host.appendChild(group('\u6587\u4ef6\u5939', folders.length));
      folders.forEach(function (it) {
        var a = document.createElement('a');
        a.className = 'folder';
        a.href = '#';
        a.innerHTML =
          '<div class="ico">' +
          '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
          'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
          '</svg></div>' +
          '<div class="body"><div class="name"></div><div class="meta"></div></div>' +
          '<svg class="arrow" width="17" height="17" viewBox="0 0 24 24" fill="none" ' +
          'stroke="currentColor" stroke-width="2.1" stroke-linecap="round" ' +
          'stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>';
        B.q('.name', a).textContent = it.name;
        var meta = B.q('.meta', a);
        var cnt = it.itemCount > 0 ? ('\u5171 ' + it.itemCount + ' \u4e2a\u6587\u4ef6') : '\u76ee\u5f55';
        meta.textContent = cnt;
        a.addEventListener('click', function (ev) {
          ev.preventDefault();
          /* 进下一层：压栈再拉 */
          crumbPath.push([it.fid, it.name]);
          paintTitle();
          setState('loading');
          try { AndroidBridge.listShare(shareUrl, it.fid); } catch (e) {}
        });
        host.appendChild(a);
      });
    }

    /* 视频：每个都能转存 */
    if (videos.length) {
      host.appendChild(group('\u89c6\u9891', videos.length));
      videos.forEach(function (it) {
        var div = document.createElement('div');
        div.className = 'vid';
        div.innerHTML =
          '<div class="thumb"><div class="play"><i></i></div></div>' +
          '<div class="body"><div class="name"></div><div class="meta"></div>' +
          '<a class="preview-chip" data-action="save">\u8f6c\u5b58\u5230\u7f51\u76d8</a></div>';
        B.q('.name', div).textContent = it.name;
        var sizeTxt = B.fmtFileSize(it.sizeBytes);
        B.q('.meta', div).textContent = sizeTxt || '\u89c6\u9891';
        var chip = B.q('.preview-chip', div);
        chip.addEventListener('click', function (ev) {
          ev.preventDefault();
          if (chip.getAttribute('data-busy') === '1') return;
          chip.setAttribute('data-busy', '1');
          chip.textContent = '\u6b63\u5728\u8f6c\u5b58\u2026';
          setState('sent');
          try { AndroidBridge.saveShareEntry(shareUrl, it.fid); } catch (e) {
            chip.removeAttribute('data-busy');
            setState('browse');
          }
        });
        host.appendChild(div);
      });
    }

    /* 其它（图片/文档）：不可转存 */
    if (others.length) {
      host.appendChild(group('\u65e0\u6cd5\u8f6c\u5b58', others.length));
      others.forEach(function (it) {
        var div = document.createElement('div');
        div.className = 'folder disabled';
        div.setAttribute('aria-disabled', 'true');
        div.innerHTML =
          '<div class="ico">' +
          '<svg width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" ' +
          'stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">' +
          '<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>' +
          '</svg></div>' +
          '<div class="body"><div class="name"></div><div class="meta">\u975e\u89c6\u9891\u6587\u4ef6</div></div>' +
          '<span class="tag-warn">\u4e0d\u53ef\u8f6c\u5b58</span>';
        B.q('.name', div).textContent = it.name;
        host.appendChild(div);
      });
    }

    setState('browse');
  }

  /* ---------- 原生回调：目录内容 ---------- */
  window.__onShareListing = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) {
      /* 读取失败：显示空态，把原因写进去 */
      setState('empty');
      var ss = B.q('.only-empty .ss');
      if (ss) ss.textContent = (d && d.error) || '\u8bfb\u53d6\u5206\u4eab\u5931\u8d25';
      return;
    }
    curFid = d.fid || '0';
    /* 原生给的面包屑是权威的（它知道真实路径） */
    if (d.crumbs && d.crumbs.length) {
      crumbPath = d.crumbs.map(function (c) { return [c.fid, c.name]; });
    }
    paintTitle();
    paintMeta(d.items);
    paintSummary(d.items);
    renderList(d);
  };

  /* ---------- 原生回调：转存结果 ---------- */
  window.__onSaveResult = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (d && d.ok) {
      setState('saved');
      var banner = B.q('[data-slot="saved-banner-text"]');
      if (banner && d.target && d.target.name) {
        banner.textContent = '\u5df2\u8f6c\u5b58\u5230\u300c' + d.target.name + '\u300d\uff0c\u53ef\u4ee5\u5728\u7f51\u76d8\u91cc\u76f4\u63a5\u64ad\u653e\u4e86';
      }
      /* 重置所有按钮的忙碌态 */
      B.qa('[data-action="save"]').forEach(function (c) {
        c.removeAttribute('data-busy');
        c.textContent = '\u8f6c\u5b58\u5230\u7f51\u76d8';
      });
    } else {
      setState('browse');
      var chip = B.q('[data-action="save"][data-busy]');
      if (chip) {
        chip.removeAttribute('data-busy');
        chip.textContent = (d && d.error) ? d.error.slice(0, 12) : '\u8f6c\u5b58\u5931\u8d25';
      }
    }
  };

  /* ---------- 入口 ---------- */
  var q = B.query();
  shareUrl = q.get('share') || q.get('shareUrl') || '';

  if (!shareUrl) {
    setState('empty');
    var ss0 = B.q('.only-empty .ss');
    if (ss0) ss0.textContent = '\u6ca1\u6709\u8981\u6253\u5f00\u7684\u5206\u4eab\u94fe\u63a5';
    B.cleanFakes();
    return;
  }

  /* 底部「转存整份分享」：转存当前目录的第一个文件夹/视频 */
  var saveAllBtn = B.q('.save-bar .btn-save');
  if (saveAllBtn) {
    saveAllBtn.addEventListener('click', function (ev) {
      ev.preventDefault();
      var first = B.q('[data-slot="share-list"] .folder, [data-slot="share-list"] .vid');
      if (!first) return;
      var chip = B.q('[data-action="save"]', first);
      if (chip) chip.click();
      else first.click();
    });
  }

  setState('loading');
  try { AndroidBridge.listShare(shareUrl, '0'); } catch (e) { setState('empty'); }

  B.cleanFakes();
})();
