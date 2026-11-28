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

    async function testCurrentConnection(applyTemporarily) {
      const prevBase = api.getCustomBaseUrl();
      const prevToken = api.getToken();
      if (applyTemporarily) {
        api.setCustomBaseUrl(baseInput.value);
        api.setToken(tokenInput.value);
      }

      statusEl.innerHTML = '<div class="banner banner-info" style="margin-bottom:0;">正在测试连接到 <code class="mono">' + ui.escapeHtml(api.getBaseUrl()) + '</code> ...</div>';
      try {
        const t0 = performance.now();
        const [projects, mirrors] = await Promise.all([
          api.listProjects(),
          api.listMirrors().catch(() => [])
        ]);
        const ms = Math.round(performance.now() - t0);
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        statusEl.innerHTML =
          '<div class="banner banner-success" style="margin-bottom:0;">连接正常！响应耗时 ' + ms + ' ms，已加载 ' +
          projects.length + ' 个项目、' + mirrors.length + ' 个 Git 镜像。</div>';
        return true;
      } catch (err) {
        if (applyTemporarily) {
          api.setCustomBaseUrl(prevBase);
          api.setToken(prevToken);
        }
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
        statusEl.innerHTML =
          '<div class="banner banner-danger" style="margin-bottom:0;">连接失败: ' + ui.escapeHtml(err.message) + '</div>';
        return false;
      }
    }

    document.getElementById('btn-set-test').addEventListener('click', () => testCurrentConnection(true));

    document.getElementById('btn-set-save').addEventListener('click', async () => {
      api.setCustomBaseUrl(baseInput.value);
      api.setToken(tokenInput.value);
      ui.toast('success', '连接配置已保存', '生效地址: ' + api.getBaseUrl());
      await testCurrentConnection(false);
    });

    document.getElementById('btn-pref-save').addEventListener('click', () => {
      const theme = themeSel.value;
      const logLines = parseInt(linesSel.value, 10) || 200;
      const pollSec = Math.max(2, Math.min(120, parseInt(pollInput.value, 10) || 5));
      api.setPrefs({ theme, logLines, pollSec });
      ui.applyTheme(theme);
      ui.toast('success', '偏好设置已保存');
    });

    testCurrentConnection(false);
  });
})(window);
