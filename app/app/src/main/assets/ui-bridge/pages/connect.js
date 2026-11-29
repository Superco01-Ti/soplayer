(function () {
  var B = window.SoBridge;
  if (!B || !B.hasBridge()) return;

  /*
   * 连接网盘页。
   *
   * ## 设计稿 vs 真实行为
   *
   * 设计稿的「打开网页登录」只是 `<a href="connect.html?state=testing">`，
   * 切到「正在验证」那个静态态就完了 —— 没有真登录。
   *
   * 真实登录要拉起独立 Activity（WebView + 输入法在 Compose 里不工作，
   * 所以登录界面不在 WebView 里，见 LoginWebActivity 的注释）。
   * 这里拦下点击调 AndroidBridge.login()，拿到结果后按真实账号状态切态。
   */

  var root = document.documentElement;

  /*
   * 本页承担两条完全不同的流程：
   *   · 连夸克网盘（state 缺省 / connect / testing）
   *   · 添加存储源 WebDAV / SMB（state=webdav / smb）
   * 后者是「加一个新的源」，跟「有没有登录过夸克」无关 ——
   * 已经登录过夸克时若照样弹「连接成功」，用户点添加就永远进不了表单。
   */
  var pageState = (B.query().get('state') || '').toLowerCase();
  var isAddSource = pageState === 'webdav' || pageState === 'smb';

  function account() {
    try { return JSON.parse(AndroidBridge.account()); } catch (e) { return null; }
  }

  /* 已有登录态时不该停在「连接」页，直接表明已连接（仅限连夸克那条流程） */
  var acc = isAddSource ? null : account();
  if (acc && acc.ok && acc.loggedIn) {
    var doneView = B.q('.view-done');
    var who = B.q('.view-done .s');
    if (who && acc.nickname) who.textContent = '已连接 ' + acc.nickname;
  }

  /* 主按钮：真正拉起登录 */
  var loginBtn = B.q('.view-connect .btn-fill');
  if (loginBtn) {
    loginBtn.removeAttribute('href');
    loginBtn.style.cursor = 'pointer';
    loginBtn.addEventListener('click', function (e) {
      e.preventDefault();
      /* 先切「正在验证」，让用户知道点到了 */
      root.setAttribute('data-state', 'testing');
      try {
        AndroidBridge.login();
      } catch (err) {
        root.setAttribute('data-state', 'connect');
        var note = B.q('.view-connect .safe-note span');
        if (note) note.textContent = '拉起登录失败，请重试';
      }
    });
  }

  function showDone(a) {
    root.setAttribute('data-state', 'done');
    var who = B.q('.view-done .s');
    if (who) who.textContent = a && a.nickname ? ('\u5df2\u8fde\u63a5 ' + a.nickname) : '\u5df2\u8fde\u63a5';
    /*
     * 「去媒体库」要带上刚登录的事实，否则进了媒体库还是旧数据。
     * 用 navigate 让原生重载页面，页面脚本会重新读 catalog/account。
     */
    var goBtn = B.q('.view-done .btn-fill');
    if (goBtn) {
      goBtn.removeAttribute('href');
      goBtn.style.cursor = 'pointer';
      goBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        try { AndroidBridge.navigate('home.html'); } catch (e) { location.href = 'home.html'; }
      });
    }
    var backBtn = B.q('.view-done .btn-sub');
    if (backBtn) {
      backBtn.removeAttribute('href');
      backBtn.style.cursor = 'pointer';
      backBtn.addEventListener('click', function (ev) {
        ev.preventDefault();
        try { AndroidBridge.navigate('drive.html'); } catch (e) { location.href = 'drive.html'; }
      });
    }
  }

  /*
   * 登录结果：**原生主动推**（window.__onLoginResult）。
   *
   * 早先靠 visibilitychange 猜，实测要切屏才生效 —— 登录完回到
   * App 仍停在「连接夸克网盘」，用户以为没成功。现在原生登录成功
   * 立刻推一份账号快照，这里收到就切「连接成功」。
   */
  window.__onLoginResult = function (json) {
    if (isAddSource) return;
    var a;
    try { a = JSON.parse(json); } catch (e) { return; }
    if (a && a.ok && a.loggedIn) showDone(a);
  };

  /* 兜底：进页面时若已是登录态，直接显示成功（添加存储源不适用，见文件头） */
  (function () {
    if (isAddSource) return;
    var a = account();
    if (a && a.ok && a.loggedIn) showDone(a);
  })();

  B.cleanFakes();
})();
