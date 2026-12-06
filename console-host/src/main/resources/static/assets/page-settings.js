(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('settings');

    const baseInput = document.getElementById('set-base-url');
    const tokenInput = document.getElementById('set-token');
    const themeSel = document.getElementById('set-theme');
    const linesSel = document.getElementById('set-log-lines');
    const pollInput = document.getElementById('set-poll-sec');
    const statusEl = document.getElementById('set-conn-status');
    let currentTest = 0;

    document.getElementById('set-auto-preview').textContent = api.resolveDefaultBaseUrl();
    baseInput.value = api.getCustomBaseUrl();
    tokenInput.value = api.getToken();

    const prefs = api.getPrefs();
    themeSel.value = prefs.theme;
    linesSel.value = String(prefs.logLines);
    pollInput.value = String(prefs.pollSec);

    document.getElementById('btn-set-auto').addEventListener('click', () => {
      baseInput.value = '';
    });

    document.getElementById('btn-toggle-token').addEventListener('click', (e) => {
      const show = tokenInput.type === 'password';
      tokenInput.type = show ? 'text' : 'password';
      e.target.textContent = show ? '隐藏' : '显示';
    });

    async function testCurrentConnection() {
      const test = ++currentTest;
      const base = api.getBaseUrl(baseInput.value);
      statusEl.innerHTML = '<div class="banner banner-info" style="margin-bottom:0;">正在测试连接到 <code class="mono">' + ui.escapeHtml(base) + '</code> ...</div>';
      try {
        const t0 = performance.now();
        await api.testConnection(base, tokenInput.value);
        if (test !== currentTest) return;
        const ms = Math.round(performance.now() - t0);
        ui.updateConnectionPill('ok', base.replace(/^https?:\/\//, ''));
        statusEl.innerHTML =
          '<div class="banner banner-success" style="margin-bottom:0;">连接正常！响应耗时 ' + ms + ' ms。</div>';
      } catch (err) {
        if (test !== currentTest) return;
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
        statusEl.innerHTML =
          '<div class="banner banner-danger" style="margin-bottom:0;">连接失败: ' + ui.escapeHtml(err.message) + '</div>';
      }
    }

    document.getElementById('btn-set-test').addEventListener('click', testCurrentConnection);

    document.getElementById('btn-set-save').addEventListener('click', async () => {
      api.setCustomBaseUrl(baseInput.value);
      api.setToken(tokenInput.value);
      ui.toast('success', '连接配置已保存', '生效地址: ' + api.getBaseUrl());
      await testCurrentConnection();
    });

    document.getElementById('btn-pref-save').addEventListener('click', () => {
      const theme = themeSel.value;
      const logLines = parseInt(linesSel.value, 10) || 200;
      const pollSec = Math.max(2, Math.min(120, parseInt(pollInput.value, 10) || 5));
      api.setPrefs({ theme, logLines, pollSec });
      ui.applyTheme(theme);
      ui.toast('success', '偏好设置已保存');
    });

    testCurrentConnection();
  });
})(window);
