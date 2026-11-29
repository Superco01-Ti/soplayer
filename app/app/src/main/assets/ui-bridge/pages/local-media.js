(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  /*
   * 本机媒体列表。
   *
   * ## 三种状态，别混
   *
   * 1. 没权限  → 显示授权引导（不是空列表，否则用户以为手机里没东西）
   * 2. 有权有文件 → 列表，点一条直接播
   * 3. 有权没文件 → 空态
   *
   * 授权结果由原生推 __onLocalMediaPermission 回来，这里收到就重拉。
   */

  var listEl = B.q('[data-slot="lm-list"]');
  var permEl = B.q('[data-slot="lm-perm"]');
  var emptyEl = B.q('[data-slot="lm-empty"]');
  var chipsEl = B.q('[data-slot="lm-chips"]');
  var authBtn = B.q('[data-slot="lm-auth"]');

  var all = [];
  var kind = 'all';

  function pad(n) { return n < 10 ? '0' + n : '' + n; }

  function fmtDur(ms) {
    if (!ms || ms <= 0) return '';
    var s = Math.round(ms / 1000);
    var h = Math.floor(s / 3600);
    var m = Math.floor((s % 3600) / 60);
    var sec = s % 60;
    return h > 0 ? h + ':' + pad(m) + ':' + pad(sec) : m + ':' + pad(sec);
  }

  function fmtSize(bytes) {
    if (!bytes || bytes <= 0) return '';
    var mb = bytes / (1024 * 1024);
    if (mb >= 1024) return (mb / 1024).toFixed(2) + ' GB';
    if (mb >= 10) return mb.toFixed(0) + ' MB';
    return mb.toFixed(1) + ' MB';
  }

  var VIDEO_ICON =
    '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">' +
    '<rect x="2.5" y="5" width="14" height="14" rx="2.5"/><path d="m17 10 4.5-2.5v9L17 14"/></svg>';
  var AUDIO_ICON =
    '<svg width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">' +
    '<path d="M9 18V5l10-2v13"/><circle cx="6.5" cy="18" r="2.5"/><circle cx="16.5" cy="16" r="2.5"/></svg>';

  function show(which) {
    if (permEl) permEl.hidden = which !== 'perm';
    if (listEl) listEl.hidden = which !== 'list';
    if (emptyEl) emptyEl.hidden = which !== 'empty';
    if (chipsEl) chipsEl.hidden = which === 'perm';
  }

  function renderList() {
    if (!listEl) return;
    var items = all.filter(function (m) {
      if (kind === 'video') return m.isVideo;
      if (kind === 'audio') return !m.isVideo;
      return true;
    });
    if (!items.length) { show('empty'); return; }
    listEl.innerHTML = '';
    items.forEach(function (m) {
      var a = document.createElement('a');
      a.className = 'lm-item';
      a.setAttribute('href', '#');   /* 拦下默认跳转，真正播放在 click 里做 */
      var meta = [];
      if (m.durationMs > 0) meta.push(fmtDur(m.durationMs));
      var sz = fmtSize(m.sizeBytes);
      if (sz) meta.push(sz);
      a.innerHTML =
        '<div class="ico' + (m.isVideo ? '' : ' audio') + '">' +
        (m.isVideo ? VIDEO_ICON : AUDIO_ICON) + '</div>' +
        '<div class="body">' +
        '<div class="nm"></div>' +
        '<div class="meta"></div>' +
        '</div>' +
        '<svg class="play" width="18" height="18" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="9"/><path d="m10 8.5 5 3.5-5 3.5z"/></svg>';
      a.querySelector('.nm').textContent = m.name || '未命名';
      a.querySelector('.meta').textContent = meta.join(' · ');
      a.addEventListener('click', function (e) {
        e.preventDefault();
        try { AndroidBridge.playLocal(m.uri, m.name || ''); } catch (err) {}
      });
      listEl.appendChild(a);
    });
    show('list');
  }

  function load() {
    var d = null;
    try { d = JSON.parse(AndroidBridge.localMedia()); } catch (e) { d = null; }
    if (!d || !d.ok) { all = []; show('empty'); return; }
    if (d.needPermission) { all = []; show('perm'); return; }
    all = d.items || [];
    if (!all.length) { show('empty'); return; }
    renderList();
  }

  /* 原生推授权结果 */
  window.__onLocalMediaPermission = function () {
    load();
  };

  if (authBtn) {
    authBtn.addEventListener('click', function (e) {
      e.preventDefault();
      try { AndroidBridge.requestLocalMediaPermission(); } catch (err) {}
    });
  }

  if (chipsEl) {
    Array.prototype.forEach.call(chipsEl.querySelectorAll('.chip'), function (chip) {
      chip.addEventListener('click', function (e) {
        e.preventDefault();
        kind = chip.getAttribute('data-kind') || 'all';
        Array.prototype.forEach.call(chipsEl.querySelectorAll('.chip'), function (c) {
          c.classList.toggle('on', c === chip);
        });
        renderList();
      });
    });
  }

  load();
  B.cleanFakes();
})();
