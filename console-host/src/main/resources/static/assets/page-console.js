(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    const form = document.getElementById('plugin-upload');
    const status = document.getElementById('console-status');
    const cards = document.getElementById('console-plugins');
    const phaseLabels = {
      INACTIVE: '未启用', LOADING: '正在加载', WAITING_FOR_IDLE: '等待旧版空闲',
      ACTIVE: '运行中', FAILED: '版本操作失败'
    };
    let previous = '';
    let loading = false;
    ui.initShell(form ? 'plugins' : 'dashboard');

    function render(plugins) {
      const snapshot = JSON.stringify(plugins);
      if (snapshot === previous) return;
      previous = snapshot;
      const selected = new Map(Array.from(cards.querySelectorAll('select'), control => [control.id, control.value]));
      cards.innerHTML = plugins.map(plugin => {
        const id = ui.escapeHtml(plugin.id);
        const active = plugin.activeVersion;
        const pending = plugin.pendingVersion;
        const options = plugin.versions.map(version =>
          '<option value="' + ui.escapeHtml(version) + '">' + ui.escapeHtml(version) + '</option>'
        ).join('');
        const locked = pending || plugin.phase === 'LOADING';
        return '<article class="card"><div class="card-header"><h2 class="card-title">' + ui.escapeHtml(plugin.label)
          + '</h2></div><div class="card-body stack-md">'
          + '<div>活动版本 <strong class="mono">' + ui.escapeHtml(active || '—') + '</strong></div>'
          + '<div class="secondary">' + ui.escapeHtml(phaseLabels[plugin.phase] || plugin.phase)
          + (pending ? ' · ' + ui.escapeHtml(pending) : '') + '</div>'
          + (plugin.message ? '<div class="banner banner-danger" role="alert">' + ui.escapeHtml(plugin.message) + '</div>' : '')
          + (active ? '<a class="btn" href="' + ui.escapeHtml(plugin.entryPage) + '">打开插件</a>' : '')
          + (form && options ? '<div><label class="form-label" for="version-' + id + '">已安装版本</label>'
            + '<div class="input-group"><select id="version-' + id + '" class="select">' + options + '</select>'
            + '<button type="button" class="btn btn-primary" data-activate="' + id + '"' + (locked ? ' disabled' : '')
            + '>启用版本</button></div></div>' : '')
          + '</div></article>';
      }).join('');
      for (const [id, value] of selected) {
        const control = document.getElementById(id);
        if (control && Array.from(control.options).some(option => option.value === value)) control.value = value;
      }
    }

    async function refresh() {
      if (loading) return;
      loading = true;
      try {
        render(await api.listPlugins());
        status.textContent = '';
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
      } catch (error) {
        status.innerHTML = '<div class="banner banner-warning">' + ui.escapeHtml(error.message)
          + ' <a href="settings.html">连接设置</a></div>';
        ui.updateConnectionPill(error.status === 401 ? 'warn' : 'err', '连接异常');
      } finally {
        loading = false;
      }
    }

    if (form) {
      const adminToken = document.getElementById('plugin-admin-token');
      const file = document.getElementById('plugin-file');
      const uploadButton = document.getElementById('plugin-upload-submit');
      const uploadStatus = document.getElementById('plugin-upload-status');
      document.getElementById('plugins-refresh').addEventListener('click', refresh);
      form.addEventListener('submit', async event => {
        event.preventDefault();
        if (!file.files.length) return;
        uploadButton.disabled = true;
        try {
          const id = document.getElementById('plugin-id').value;
          const result = await api.uploadPlugin(id, file.files[0], adminToken.value, progress => {
            if (progress.phase === 'processing') {
              uploadStatus.textContent = '正在校验版本包';
            } else {
              const action = progress.phase === 'encrypting' ? '正在加密版本包' : '正在上传';
              uploadStatus.textContent = action + (progress.percent == null ? '' : ' ' + progress.percent + '%');
            }
          });
          file.value = '';
          uploadStatus.textContent = '版本 ' + result.version + ' 已上传，可在上方启用。';
          await refresh();
        } catch (error) {
          uploadStatus.textContent = error.message;
        } finally {
          uploadButton.disabled = false;
        }
      });
      cards.addEventListener('click', async event => {
        const button = event.target.closest('button[data-activate]');
        if (!button) return;
        if (!adminToken.reportValidity()) return;
        const id = button.dataset.activate;
        const version = document.getElementById('version-' + id).value;
        button.disabled = true;
        try {
          await api.activatePlugin(id, version, adminToken.value);
          ui.toast('info', '已提交版本 ' + version, '管理页会显示装载和切换结果。');
          await refresh();
        } catch (error) {
          ui.toast('error', '无法启用版本', error.message);
        } finally {
          button.disabled = false;
        }
      });
    }

    refresh();
    const poll = global.setInterval(refresh, 2500);
    global.addEventListener('pagehide', () => global.clearInterval(poll), { once: true });
  });
})(window);
