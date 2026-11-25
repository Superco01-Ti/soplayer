(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  window.__onSaveDirs = function (json) {
    var d;
    try { d = JSON.parse(json); } catch (e) { return; }
    if (!d || !d.ok) return;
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
        try { AndroidBridge.saveFolders(it.fid); } catch (e) {}
      });
      box.appendChild(lab);
    });
  };

  /*
   * 没有任何待转存上下文时，把设计稿残留的「我的网盘 / 影视」面包屑、
   * 假文件夹、底部「转存到当前文件夹」路径全部清掉，只留一句空态。
   * 真实网盘里根本没有「影视」这个目录 —— 这些底稿不该出现在真实场景。
   */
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

  var hasPending = false;
  try {
    var sc = JSON.parse(AndroidBridge.saveContext());
    if (sc && sc.ok && sc.hasPending) {
      hasPending = true;
      var tEl = B.q('.txt .t');
      if (tEl) tEl.textContent = sc.entryName;
      var sEl = B.q('.txt .s');
      if (sEl) {
        var sizeTxt = B.fmtFileSize(sc.sizeBytes);
        sEl.textContent = (sizeTxt ? sizeTxt + ' \u00b7 ' : '') + (sc.originLabel || '');
      }
    }
  } catch (e) {}

  if (hasPending) {
    /* 有上下文才拉真实目录列表重建文件夹选择 */
    try { AndroidBridge.saveFolders('0'); } catch (e2) {}
  } else {
    showNoPending();
  }

  B.cleanFakes();
})();
