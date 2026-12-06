(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('git-mirrors');

    const state = {
      mirrors: [],
      selectedId: ui.getParam('id').trim(),
      creating: false,
      activeTab: 'ops',
      records: [],
      logs: [],
      logTimer: null,
      editingMirror: null
    };

    const bannerEl = document.getElementById('gm-banner');
    const listEl = document.getElementById('gm-list');
    const wsEl = document.getElementById('gm-workspace');

    function clearLogTimer() {
      if (state.logTimer) {
        clearInterval(state.logTimer);
        state.logTimer = null;
      }
    }

    global.addEventListener('beforeunload', clearLogTimer);

    document.getElementById('btn-gm-refresh').addEventListener('click', loadMirrors);
    document.getElementById('btn-gm-new').addEventListener('click', () => {
      clearLogTimer();
      state.creating = true;
      state.selectedId = '';
      state.activeTab = 'config';
      state.editingMirror = createEmptyMirror();
      renderList();
      renderWorkspace();
    });

    function createEmptyMirror() {
      return {
        mirrorId: '',
        name: '',
        targetRepoUrl: '',
        targetAuth: {
          authType: 'NONE',
          sshPrivateKeyPath: '',
          sshPrivateKeyPassphrase: '',
          httpsUsername: 'git',
          httpsToken: ''
        },
        inboxDir: '',
        autoWatchInbox: true,
        syncTags: true,
        pruneTargetRefs: true,
        forcePush: true,
        branchIncludePrefixes: [],
        branchExcludePrefixes: [],
        emailRewriteRule: {
          exactEmailMap: {},
          domainMap: {},
          fallbackMode: 'KEEP',
          fallbackDomain: '',
          fallbackEmail: '',
          fallbackName: '',
          rewriteAuthor: true,
          rewriteCommitter: true,
          rewriteTagger: true,
          rewriteTrailers: false
        }
      };
    }

    async function loadMirrors() {
      bannerEl.innerHTML = '';
      try {
        const list = await api.listMirrors();
        state.mirrors = Array.isArray(list) ? list : [];
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        document.getElementById('gm-count').textContent = String(state.mirrors.length);

        if (!state.creating) {
          if (state.mirrors.length > 0 && (!state.selectedId || !state.mirrors.some((m) => m.mirrorId === state.selectedId))) {
            state.selectedId = state.mirrors[0].mirrorId;
          }
          if (state.selectedId) {
            await loadSelectedDetails();
          }
        }
        renderList();
        renderWorkspace();
      } catch (err) {
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
        bannerEl.innerHTML =
          '<div class="banner banner-danger"><span>加载 Git 镜像失败: ' + ui.escapeHtml(err.message) + '</span>' +
          '<button type="button" class="btn btn-sm btn-primary" id="gm-conn-btn">配置连接</button></div>';
        document.getElementById('gm-conn-btn').addEventListener('click', () => ui.openConnectionModal(err.status === 401));
      }
    }

    async function loadSelectedDetails() {
      if (!state.selectedId) return;
      const [mirror, records, logs] = await Promise.all([
        api.getMirror(state.selectedId),
        api.listMirrorRecords(state.selectedId).catch(() => []),
        api.tailMirrorLogs(state.selectedId, api.getPrefs().logLines).catch(() => [])
      ]);
      state.editingMirror = JSON.parse(JSON.stringify(mirror));
      state.records = Array.isArray(records) ? records : [];
      state.logs = Array.isArray(logs) ? logs : [];
    }

    function renderList() {
      if (state.mirrors.length === 0) {
        listEl.innerHTML = '<div class="muted" style="padding:12px;text-align:center;">暂无镜像配置</div>';
        return;
      }

      listEl.innerHTML = state.mirrors.map((m) => {
        const active = !state.creating && m.mirrorId === state.selectedId;
        return (
          '<button type="button" class="list-item-btn' + (active ? ' active' : '') + '" data-id="' + ui.escapeHtml(m.mirrorId) + '">' +
          '  <div class="flex-between">' +
          '    <strong>' + ui.escapeHtml(m.name) + '</strong>' +
          ui.statusBadge(m.lastSyncStatus) +
          '  </div>' +
          '  <div class="mono muted" style="font-size:12px;">' + ui.escapeHtml(m.mirrorId) + ' · Seq #' + ui.escapeHtml(m.lastAppliedSeq) + '</div>' +
          '  <div class="mono muted" style="font-size:11px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">' + ui.escapeHtml(m.targetRepoUrl) + '</div>' +
          '</button>'
        );
      }).join('');

      listEl.querySelectorAll('.list-item-btn').forEach((btn) => {
        btn.addEventListener('click', async () => {
          clearLogTimer();
          state.creating = false;
          state.selectedId = btn.dataset.id;
          if (state.activeTab === 'config') state.activeTab = 'ops';
          await loadSelectedDetails();
          renderList();
          renderWorkspace();
        });
      });
    }

    function renderWorkspace() {
      if (!state.creating && !state.selectedId) {
        wsEl.innerHTML =
          '<div class="card"><div class="empty-state">' +
          '  <h3>尚未创建 Git 摆渡镜像</h3>' +
          '  <p>点击下方按钮创建第一个镜像，配置内网目标仓库与邮箱替换规则。</p>' +
          '  <button type="button" class="btn btn-primary" id="gm-empty-new">+ 新建 Git 镜像</button>' +
          '</div></div>';
        const btn = document.getElementById('gm-empty-new');
        if (btn) btn.addEventListener('click', () => document.getElementById('btn-gm-new').click());
        return;
      }

      if (state.creating) {
        wsEl.innerHTML =
          '<div class="card">' +
          '  <div class="card-header"><h2 class="card-title">新建 Git 镜像配置</h2></div>' +
          '  <div class="card-body" id="gm-config-host"></div>' +
          '</div>';
        renderConfigForm(document.getElementById('gm-config-host'), state.editingMirror, true);
        return;
      }

      const m = state.mirrors.find((x) => x.mirrorId === state.selectedId) || state.editingMirror;
      if (!m) return;

      wsEl.innerHTML =
        '<div class="card">' +
        '  <div class="card-header">' +
        '    <div>' +
        '      <h2 class="card-title">' + ui.escapeHtml(m.name) + ' <span class="tag-code">' + ui.escapeHtml(m.mirrorId) + '</span> ' + ui.statusBadge(m.lastSyncStatus) + '</h2>' +
        '      <div class="mono muted mt-1" style="font-size:12px;">目标仓库: ' + ui.escapeHtml(m.targetRepoUrl) + ' · 当前序号 Seq #' + ui.escapeHtml(m.lastAppliedSeq) + '</div>' +
        '    </div>' +
        '    <div class="toolbar-group">' +
        '      <button type="button" class="btn btn-sm" id="btn-gm-scan">扫描 Inbox</button>' +
        '      <button type="button" class="btn btn-sm btn-outline-primary" id="btn-gm-rebuild">重放规则并推送</button>' +
        '    </div>' +
        '  </div>' +
        (m.lastSyncError
          ? '<div class="card-body" style="padding-bottom:0;"><div class="banner banner-danger" style="margin-bottom:0;">最近错误: ' + ui.escapeHtml(m.lastSyncError) + '</div></div>'
          : '') +
        '  <div class="card-body">' +
        '    <div class="tabs" id="gm-tabs">' +
        '      <button type="button" class="tab-btn' + (state.activeTab === 'ops' ? ' active' : '') + '" data-tab="ops">同步包导入与记录</button>' +
        '      <button type="button" class="tab-btn' + (state.activeTab === 'logs' ? ' active' : '') + '" data-tab="logs">同步运行日志</button>' +
        '      <button type="button" class="tab-btn' + (state.activeTab === 'config' ? ' active' : '') + '" data-tab="config">镜像配置与邮箱规则</button>' +
        '    </div>' +
        '    <div id="gm-tab-body"></div>' +
        '  </div>' +
        '</div>';

      wsEl.querySelectorAll('#gm-tabs .tab-btn').forEach((btn) => {
        btn.addEventListener('click', () => {
          clearLogTimer();
          state.activeTab = btn.dataset.tab;
          renderWorkspace();
        });
      });

      document.getElementById('btn-gm-scan').addEventListener('click', handleScanInbox);
      document.getElementById('btn-gm-rebuild').addEventListener('click', handleRebuild);

      const tabBody = document.getElementById('gm-tab-body');
      if (state.activeTab === 'ops') {
        renderOpsTab(tabBody, m);
      } else if (state.activeTab === 'logs') {
        renderLogsTab(tabBody, m);
      } else {
        renderConfigForm(tabBody, state.editingMirror || m, false);
      }
    }

    function renderOpsTab(container, mirror) {
      container.innerHTML =
        '<div class="stack-lg">' +
        '  <div class="server-block stack-md">' +
        '    <div class="flex-between">' +
        '      <div>' +
        '        <strong>上传外网导出的同步包 (<code class="tag-code">POST /import</code>)</strong>' +
        '        <div class="muted" style="font-size:12px;">支持上传 <code class="mono">sync-000001-full.zip</code> 或增量 <code class="mono">sync-xxxxxx-inc.zip</code>（Inbox 目录: <code class="mono">' + ui.escapeHtml(mirror.inboxDir || ('workspaces/git-mirrors/' + mirror.mirrorId + '/inbox')) + '</code>）</div>' +
        '      </div>' +
        '      <button type="button" class="btn btn-primary" id="btn-gm-import">上传并导入同步</button>' +
        '    </div>' +
        '    <div class="dropzone" id="gm-dropzone">' +
        ui.iconUpload() +
        '      <div class="dropzone-title">点击选择或拖拽 sync-*.zip 同步包</div>' +
        '      <div id="gm-file-label"></div>' +
        '    </div>' +
        '    <input type="file" id="gm-file-input" accept=".zip" class="hidden">' +
        '    <div class="progress-wrap" id="gm-progress">' +
        '      <div class="progress-bar-bg"><div class="progress-bar-fill"></div></div>' +
        '      <div class="progress-meta"><span class="progress-left"></span><span class="progress-right"></span></div>' +
        '    </div>' +
        '  </div>' +
        '  <div>' +
        '    <div class="flex-between mb-2">' +
        '      <strong>历史同步记录 (' + state.records.length + ')</strong>' +
        '      <button type="button" class="btn btn-xs" id="btn-gm-reload-rec">刷新记录</button>' +
        '    </div>' +
        '    <div class="table-wrap">' +
        '      <table class="table">' +
        '        <thead><tr><th>Sync ID</th><th>动作 / 序号</th><th>包名</th><th>改写统计</th><th>推送 / 删除 Ref</th><th>状态 / 耗时</th><th>时间</th></tr></thead>' +
        '        <tbody>' +
        (state.records.length === 0
          ? '<tr><td colspan="7" class="muted" style="text-align:center;padding:22px;">暂无同步记录</td></tr>'
          : state.records.map((r) =>
            '<tr>' +
            '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(r.syncId) + '</td>' +
            '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(r.action) + ' #' + ui.escapeHtml(r.seq) + (r.isFull ? ' <span class="badge badge-info">FULL</span>' : '') + '</td>' +
            '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(r.sourceFileName || '-') + '</td>' +
            '  <td class="mono" style="font-size:12px;">Commits: ' + ui.escapeHtml(r.rewrittenCommits) + '<br>Tags: ' + ui.escapeHtml(r.rewrittenTags) + '</td>' +
            '  <td class="mono" style="font-size:12px;">+' + ui.escapeHtml(r.pushedRefs) + ' / -' + ui.escapeHtml(r.deletedRemoteRefs) + '<div class="muted">B:' + ui.escapeHtml(r.targetBranches) + ' T:' + ui.escapeHtml(r.targetTags) + '</div></td>' +
            '  <td>' + ui.statusBadge(r.status) + '<div class="mono muted" style="font-size:11.5px;">' + ui.fmtDuration(r.durationMillis) + '</div>' +
            (r.errorMessage ? '<div class="text-danger" style="font-size:11.5px;max-width:260px;">' + ui.escapeHtml(r.errorMessage) + '</div>' : '') + '</td>' +
            '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(ui.fmtDate(r.startTime)) + '</td>' +
            '</tr>'
          ).join('')) +
        '        </tbody>' +
        '      </table>' +
        '    </div>' +
        '  </div>' +
        '</div>';

      const dz = ui.initDropzone({
        zone: 'gm-dropzone',
        input: 'gm-file-input',
        label: 'gm-file-label'
      });

      document.getElementById('btn-gm-reload-rec').addEventListener('click', async () => {
        await loadSelectedDetails();
        renderWorkspace();
      });

      document.getElementById('btn-gm-import').addEventListener('click', async () => {
        const file = dz.getFile();
        if (!file) {
          ui.toast('warning', '请先选择 sync-*.zip 文件');
          return;
        }
        const btn = document.getElementById('btn-gm-import');
        const prog = document.getElementById('gm-progress');
        btn.disabled = true;
        try {
          const rec = await api.importMirrorPacket(mirror.mirrorId, file, (p) => ui.updateProgress(prog, p));
          ui.updateProgress(prog, null);
          ui.toast('success', '同步包导入成功', 'seq #' + rec.seq + ' · 改写提交 ' + rec.rewrittenCommits + ' · 推送 Ref ' + rec.pushedRefs);
          dz.clear();
          await loadMirrors();
        } catch (err) {
          ui.updateProgress(prog, null);
          ui.toast('error', '导入失败', err.message);
          await loadMirrors();
        } finally {
          btn.disabled = false;
        }
      });
    }

    function renderLogsTab(container, mirror) {
      const defLines = api.getPrefs().logLines;
      container.innerHTML =
        '<div class="stack-md">' +
        '  <div class="toolbar" style="margin-bottom:0;">' +
        '    <div class="toolbar-group">' +
        '      <select class="select" id="gm-log-lines" style="width:auto;">' +
        [100, 200, 500, 1000, 2000].map((n) => '<option value="' + n + '"' + (n === defLines ? ' selected' : '') + '>末尾 ' + n + ' 行</option>').join('') +
        '      </select>' +
        '      <button type="button" class="btn btn-sm btn-primary" id="btn-gm-log-fetch">刷新日志</button>' +
        '    </div>' +
        '  </div>' +
        '  <div class="terminal">' +
        '    <div class="terminal-toolbar">' +
        '      <div class="toolbar-group">' +
        '        <input type="search" class="input" id="gm-log-filter" placeholder="过滤关键字..." style="width:220px;padding:4px 8px;background:#0f172a;color:#e2e8f0;border-color:#334155;">' +
        '        <label class="check-row" style="color:#cbd5e1;font-size:12px;"><input type="checkbox" id="gm-log-wrap"> 自动换行</label>' +
        '        <label class="check-row" style="color:#cbd5e1;font-size:12px;"><input type="checkbox" id="gm-log-auto"> 自动刷新 (5s)</label>' +
        '      </div>' +
        '      <div class="toolbar-group">' +
        '        <button type="button" class="btn btn-xs" id="btn-gm-log-copy">复制</button>' +
        '        <button type="button" class="btn btn-xs" id="btn-gm-log-dl">下载 .log</button>' +
        '      </div>' +
        '    </div>' +
        '    <div class="terminal-body" id="gm-log-body"></div>' +
        '  </div>' +
        '</div>';

      const bodyEl = document.getElementById('gm-log-body');
      const filterEl = document.getElementById('gm-log-filter');
      ui.renderLogLines(bodyEl, state.logs);

      async function fetchLogs() {
        const lines = parseInt(document.getElementById('gm-log-lines').value, 10) || 200;
        const list = await api.tailMirrorLogs(mirror.mirrorId, lines);
        state.logs = Array.isArray(list) ? list : [];
        ui.renderLogLines(bodyEl, state.logs, { filter: filterEl.value });
      }

      document.getElementById('btn-gm-log-fetch').addEventListener('click', fetchLogs);
      document.getElementById('gm-log-lines').addEventListener('change', fetchLogs);
      filterEl.addEventListener('input', () => ui.renderLogLines(bodyEl, state.logs, { filter: filterEl.value, scrollToBottom: false }));
      document.getElementById('gm-log-wrap').addEventListener('change', (e) => bodyEl.classList.toggle('wrap', e.target.checked));
      document.getElementById('gm-log-auto').addEventListener('change', (e) => {
        clearLogTimer();
        if (e.target.checked) state.logTimer = setInterval(() => fetchLogs().catch(() => {}), 5000);
      });
      document.getElementById('btn-gm-log-copy').addEventListener('click', () => ui.copyText(state.logs.join('\n')));
      document.getElementById('btn-gm-log-dl').addEventListener('click', () => ui.downloadTextFile(mirror.mirrorId + '-sync.log', state.logs.join('\n')));
    }

    function renderConfigForm(container, data, isCreate) {
      const m = JSON.parse(JSON.stringify(data || createEmptyMirror()));
      const auth = m.targetAuth || {};
      const rule = m.emailRewriteRule || {};
      const exactRows = Object.entries(rule.exactEmailMap || {}).map(([src, id]) => ({
        src,
        email: (id && id.email) || '',
        name: (id && id.name) || ''
      }));
      const domainRows = Object.entries(rule.domainMap || {}).map(([src, dst]) => ({ src, dst }));

      container.innerHTML =
        '<form id="gm-form" class="stack-lg" novalidate>' +
        '  <div class="form-grid">' +
        '    <div class="form-group">' +
        '      <label class="form-label">镜像 ID (mirrorId) <span class="required">*</span></label>' +
        '      <input type="text" class="input mono" id="g-mirrorId" value="' + ui.escapeHtml(m.mirrorId || '') + '"' + (isCreate ? '' : ' readonly') + ' placeholder="例如 order-service">' +
        '    </div>' +
        '    <div class="form-group">' +
        '      <label class="form-label">镜像名称 (name) <span class="required">*</span></label>' +
        '      <input type="text" class="input" id="g-name" value="' + ui.escapeHtml(m.name || '') + '" placeholder="例如 订单服务私有 Git 镜像">' +
        '    </div>' +
        '    <div class="form-group full">' +
        '      <label class="form-label">内网目标仓库地址 (targetRepoUrl) <span class="required">*</span></label>' +
        '      <input type="text" class="input mono" id="g-targetRepoUrl" value="' + ui.escapeHtml(m.targetRepoUrl || '') + '" placeholder="ssh://git@gitlab.corp.internal:2222/team/order-service.git">' +
        '    </div>' +
        '    <div class="form-group">' +
        '      <label class="form-label">自定义摆渡 Inbox 目录 (可选)</label>' +
        '      <input type="text" class="input mono" id="g-inboxDir" value="' + ui.escapeHtml(m.inboxDir || '') + '" placeholder="留空默认 workspaces/git-mirrors/{mirrorId}/inbox">' +
        '    </div>' +
        '    <div class="form-group">' +
        '      <label class="form-label">目标仓库认证方式 (targetAuth.authType)</label>' +
        '      <select class="select" id="g-authType">' +
        '        <option value="NONE"' + (auth.authType === 'NONE' ? ' selected' : '') + '>NONE（无认证 / 本地裸库）</option>' +
        '        <option value="SSH_KEY"' + (auth.authType === 'SSH_KEY' ? ' selected' : '') + '>SSH_KEY（SSH 私钥）</option>' +
        '        <option value="HTTPS_TOKEN"' + (auth.authType === 'HTTPS_TOKEN' ? ' selected' : '') + '>HTTPS_TOKEN（HTTPS 令牌）</option>' +
        '      </select>' +
        '    </div>' +
        '    <div class="form-group auth-ssh' + (auth.authType === 'SSH_KEY' ? '' : ' hidden') + '">' +
        '      <label class="form-label">SSH 私钥路径 (sshPrivateKeyPath) <span class="required">*</span></label>' +
        '      <input type="text" class="input mono" id="g-sshKeyPath" value="' + ui.escapeHtml(auth.sshPrivateKeyPath || '') + '" placeholder="/root/.ssh/id_ed25519_gitlab">' +
        '    </div>' +
        '    <div class="form-group auth-ssh' + (auth.authType === 'SSH_KEY' ? '' : ' hidden') + '">' +
        '      <label class="form-label">SSH 私钥口令 (可选)</label>' +
        '      <input type="password" class="input mono" id="g-sshPassphrase" value="' + ui.escapeHtml(auth.sshPrivateKeyPassphrase || '') + '">' +
        '    </div>' +
        '    <div class="form-group auth-https' + (auth.authType === 'HTTPS_TOKEN' ? '' : ' hidden') + '">' +
        '      <label class="form-label">HTTPS 用户名</label>' +
        '      <input type="text" class="input mono" id="g-httpsUser" value="' + ui.escapeHtml(auth.httpsUsername || 'git') + '">' +
        '    </div>' +
        '    <div class="form-group auth-https' + (auth.authType === 'HTTPS_TOKEN' ? '' : ' hidden') + '">' +
        '      <label class="form-label">HTTPS Token <span class="required">*</span></label>' +
        '      <input type="password" class="input mono" id="g-httpsToken" value="' + ui.escapeHtml(auth.httpsToken || '') + '">' +
        '    </div>' +
        '    <div class="form-group">' +
        '      <label class="form-label">分支包含前缀 (逗号分隔，可选)</label>' +
        '      <input type="text" class="input mono" id="g-incPrefixes" value="' + ui.escapeHtml((m.branchIncludePrefixes || []).join(', ')) + '" placeholder="例如 main, release/">' +
        '    </div>' +
        '    <div class="form-group">' +
        '      <label class="form-label">分支排除前缀 (逗号分隔，可选)</label>' +
        '      <input type="text" class="input mono" id="g-excPrefixes" value="' + ui.escapeHtml((m.branchExcludePrefixes || []).join(', ')) + '" placeholder="例如 tmp/, sandbox/">' +
        '    </div>' +
        '    <div class="form-group full">' +
        '      <div class="toolbar-group" style="gap:18px;">' +
        '        <label class="check-row"><input type="checkbox" id="g-autoWatch"' + (m.autoWatchInbox !== false ? ' checked' : '') + '><span>自动扫描 Inbox 目录</span></label>' +
        '        <label class="check-row"><input type="checkbox" id="g-syncTags"' + (m.syncTags !== false ? ' checked' : '') + '><span>同步 Tags</span></label>' +
        '        <label class="check-row"><input type="checkbox" id="g-prune"' + (m.pruneTargetRefs !== false ? ' checked' : '') + '><span>清理目标端已删除分支/Tag</span></label>' +
        '        <label class="check-row"><input type="checkbox" id="g-force"' + (m.forcePush !== false ? ' checked' : '') + '><span>允许强制推送 (Force Push)</span></label>' +
        '      </div>' +
        '    </div>' +
        '  </div>' +

        '  <div class="server-block stack-md">' +
        '    <div class="server-block-head">' +
        '      <strong>内网邮箱改写规则 (emailRewriteRule)</strong>' +
        '    </div>' +
        '    <div class="form-grid-3">' +
        '      <div class="form-group">' +
        '        <label class="form-label">兜底策略 (fallbackMode)</label>' +
        '        <select class="select" id="g-fbMode">' +
        '          <option value="KEEP"' + (rule.fallbackMode === 'KEEP' ? ' selected' : '') + '>KEEP（保留原邮箱）</option>' +
        '          <option value="REPLACE_DOMAIN"' + (rule.fallbackMode === 'REPLACE_DOMAIN' ? ' selected' : '') + '>REPLACE_DOMAIN（替换邮箱域名）</option>' +
        '          <option value="FIXED"' + (rule.fallbackMode === 'FIXED' ? ' selected' : '') + '>FIXED（统一改为固定邮箱）</option>' +
        '        </select>' +
        '      </div>' +
        '      <div class="form-group fb-domain' + (rule.fallbackMode === 'REPLACE_DOMAIN' ? '' : ' hidden') + '">' +
        '        <label class="form-label">兜底目标域名 (fallbackDomain)</label>' +
        '        <input type="text" class="input mono" id="g-fbDomain" value="' + ui.escapeHtml(rule.fallbackDomain || '') + '" placeholder="sync.corp.internal">' +
        '      </div>' +
        '      <div class="form-group fb-fixed' + (rule.fallbackMode === 'FIXED' ? '' : ' hidden') + '">' +
        '        <label class="form-label">固定邮箱 (fallbackEmail)</label>' +
        '        <input type="text" class="input mono" id="g-fbEmail" value="' + ui.escapeHtml(rule.fallbackEmail || '') + '" placeholder="git-sync@corp.internal">' +
        '      </div>' +
        '      <div class="form-group fb-fixed' + (rule.fallbackMode === 'FIXED' ? '' : ' hidden') + '">' +
        '        <label class="form-label">固定姓名 (fallbackName)</label>' +
        '        <input type="text" class="input" id="g-fbName" value="' + ui.escapeHtml(rule.fallbackName || '') + '" placeholder="Git Sync Bot">' +
        '      </div>' +
        '    </div>' +
        '    <div class="toolbar-group" style="gap:18px;">' +
        '      <label class="check-row"><input type="checkbox" id="g-rwAuthor"' + (rule.rewriteAuthor !== false ? ' checked' : '') + '><span>改写 Author</span></label>' +
        '      <label class="check-row"><input type="checkbox" id="g-rwCommitter"' + (rule.rewriteCommitter !== false ? ' checked' : '') + '><span>改写 Committer</span></label>' +
        '      <label class="check-row"><input type="checkbox" id="g-rwTagger"' + (rule.rewriteTagger !== false ? ' checked' : '') + '><span>改写 Tag Tagger</span></label>' +
        '      <label class="check-row"><input type="checkbox" id="g-rwTrailers"' + (rule.rewriteTrailers ? ' checked' : '') + '><span>改写 Commit Trailers (Signed-off-by 等)</span></label>' +
        '    </div>' +
        '    <div>' +
        '      <div class="flex-between mb-2">' +
        '        <span class="form-label">精确邮箱映射 (exactEmailMap)</span>' +
        '        <button type="button" class="btn btn-xs" id="btn-add-exact">+ 添加映射</button>' +
        '      </div>' +
        '      <div id="g-exact-list" class="stack-md" style="gap:8px;"></div>' +
        '    </div>' +
        '    <div>' +
        '      <div class="flex-between mb-2">' +
        '        <span class="form-label">域名批量映射 (domainMap)</span>' +
        '        <button type="button" class="btn btn-xs" id="btn-add-domain">+ 添加域名映射</button>' +
        '      </div>' +
        '      <div id="g-domain-list" class="stack-md" style="gap:8px;"></div>' +
        '    </div>' +
        '  </div>' +

        '  <div class="flex-between">' +
        '    <button type="button" class="btn" id="btn-gm-json">导入 / 导出 JSON</button>' +
        '    <button type="submit" class="btn btn-primary" id="btn-gm-save">保存镜像配置</button>' +
        '  </div>' +
        '</form>';

      function renderExactRows() {
        const host = document.getElementById('g-exact-list');
        if (exactRows.length === 0) {
          host.innerHTML = '<div class="muted" style="font-size:12px;">暂无精确邮箱映射</div>';
          return;
        }
        host.innerHTML = exactRows.map((r, i) =>
          '<div class="grid-3" style="grid-template-columns:1fr 1fr 1fr auto;gap:8px;align-items:center;" data-idx="' + i + '">' +
          '  <input type="text" class="input mono ex-src" value="' + ui.escapeHtml(r.src) + '" placeholder="源邮箱 alice@gmail.com">' +
          '  <input type="text" class="input mono ex-email" value="' + ui.escapeHtml(r.email) + '" placeholder="目标邮箱 alice@corp.internal">' +
          '  <input type="text" class="input ex-name" value="' + ui.escapeHtml(r.name) + '" placeholder="目标姓名 (可选)">' +
          '  <button type="button" class="btn btn-xs btn-outline-danger ex-del">&times;</button>' +
          '</div>'
        ).join('');
        host.querySelectorAll('.ex-del').forEach((btn) => {
          btn.addEventListener('click', () => {
            syncDynamicMaps();
            exactRows.splice(Number(btn.parentElement.dataset.idx), 1);
            renderExactRows();
          });
        });
      }

      function renderDomainRows() {
        const host = document.getElementById('g-domain-list');
        if (domainRows.length === 0) {
          host.innerHTML = '<div class="muted" style="font-size:12px;">暂无域名映射</div>';
          return;
        }
        host.innerHTML = domainRows.map((r, i) =>
          '<div class="grid-3" style="grid-template-columns:1fr 1fr auto;gap:8px;align-items:center;" data-idx="' + i + '">' +
          '  <input type="text" class="input mono dm-src" value="' + ui.escapeHtml(r.src) + '" placeholder="源域名 vendor-ext.com">' +
          '  <input type="text" class="input mono dm-dst" value="' + ui.escapeHtml(r.dst) + '" placeholder="目标域名 corp.internal">' +
          '  <button type="button" class="btn btn-xs btn-outline-danger dm-del">&times;</button>' +
          '</div>'
        ).join('');
        host.querySelectorAll('.dm-del').forEach((btn) => {
          btn.addEventListener('click', () => {
            syncDynamicMaps();
            domainRows.splice(Number(btn.parentElement.dataset.idx), 1);
            renderDomainRows();
          });
        });
      }

      function syncDynamicMaps() {
        document.querySelectorAll('#g-exact-list > div[data-idx]').forEach((row) => {
          const i = Number(row.dataset.idx);
          exactRows[i] = {
            src: row.querySelector('.ex-src').value.trim(),
            email: row.querySelector('.ex-email').value.trim(),
            name: row.querySelector('.ex-name').value.trim()
          };
        });
        document.querySelectorAll('#g-domain-list > div[data-idx]').forEach((row) => {
          const i = Number(row.dataset.idx);
          domainRows[i] = {
            src: row.querySelector('.dm-src').value.trim(),
            dst: row.querySelector('.dm-dst').value.trim()
          };
        });
      }

      renderExactRows();
      renderDomainRows();

      document.getElementById('btn-add-exact').addEventListener('click', () => {
        syncDynamicMaps();
        exactRows.push({ src: '', email: '', name: '' });
        renderExactRows();
      });
      document.getElementById('btn-add-domain').addEventListener('click', () => {
        syncDynamicMaps();
        domainRows.push({ src: '', dst: '' });
        renderDomainRows();
      });

      document.getElementById('g-authType').addEventListener('change', (e) => {
        const val = e.target.value;
        container.querySelectorAll('.auth-ssh').forEach((el) => el.classList.toggle('hidden', val !== 'SSH_KEY'));
        container.querySelectorAll('.auth-https').forEach((el) => el.classList.toggle('hidden', val !== 'HTTPS_TOKEN'));
      });

      document.getElementById('g-fbMode').addEventListener('change', (e) => {
        const val = e.target.value;
        container.querySelectorAll('.fb-domain').forEach((el) => el.classList.toggle('hidden', val !== 'REPLACE_DOMAIN'));
        container.querySelectorAll('.fb-fixed').forEach((el) => el.classList.toggle('hidden', val !== 'FIXED'));
      });

      function collectMirrorPayload() {
        syncDynamicMaps();
        const exactEmailMap = {};
        exactRows.forEach((r) => {
          if (r.src && r.email) {
            exactEmailMap[r.src] = { email: r.email, name: r.name || undefined };
          }
        });
        const domainMap = {};
        domainRows.forEach((r) => {
          if (r.src && r.dst) domainMap[r.src] = r.dst;
        });
        const splitCsv = (val) => val.split(',').map((s) => s.trim()).filter(Boolean);

        return {
          mirrorId: document.getElementById('g-mirrorId').value.trim(),
          name: document.getElementById('g-name').value.trim(),
          targetRepoUrl: document.getElementById('g-targetRepoUrl').value.trim(),
          inboxDir: document.getElementById('g-inboxDir').value.trim() || undefined,
          autoWatchInbox: document.getElementById('g-autoWatch').checked,
          syncTags: document.getElementById('g-syncTags').checked,
          pruneTargetRefs: document.getElementById('g-prune').checked,
          forcePush: document.getElementById('g-force').checked,
          branchIncludePrefixes: splitCsv(document.getElementById('g-incPrefixes').value),
          branchExcludePrefixes: splitCsv(document.getElementById('g-excPrefixes').value),
          targetAuth: {
            authType: document.getElementById('g-authType').value,
            sshPrivateKeyPath: document.getElementById('g-sshKeyPath').value.trim(),
            sshPrivateKeyPassphrase: document.getElementById('g-sshPassphrase').value,
            httpsUsername: document.getElementById('g-httpsUser').value.trim() || 'git',
            httpsToken: document.getElementById('g-httpsToken').value
          },
          emailRewriteRule: {
            exactEmailMap,
            domainMap,
            fallbackMode: document.getElementById('g-fbMode').value,
            fallbackDomain: document.getElementById('g-fbDomain').value.trim(),
            fallbackEmail: document.getElementById('g-fbEmail').value.trim(),
            fallbackName: document.getElementById('g-fbName').value.trim(),
            rewriteAuthor: document.getElementById('g-rwAuthor').checked,
            rewriteCommitter: document.getElementById('g-rwCommitter').checked,
            rewriteTagger: document.getElementById('g-rwTagger').checked,
            rewriteTrailers: document.getElementById('g-rwTrailers').checked
          }
        };
      }

      document.getElementById('btn-gm-json').addEventListener('click', () => {
        const current = collectMirrorPayload();
        ui.openModal({
          title: '导入 / 导出 GitMirrorRequest JSON',
          large: true,
          bodyHtml: '<textarea class="textarea mono" id="gm-json-box" style="min-height:320px;">' + ui.escapeHtml(JSON.stringify(current, null, 2)) + '</textarea>',
          buttons: [
            { label: '复制 JSON', className: 'btn', onClick: () => ui.copyText(document.getElementById('gm-json-box').value) },
            { label: '取消', className: 'btn', onClick: ui.closeModal },
            {
              label: '应用到表单',
              className: 'btn btn-primary',
              onClick: () => {
                try {
                  const parsed = JSON.parse(document.getElementById('gm-json-box').value);
                  if (!isCreate) parsed.mirrorId = m.mirrorId;
                  state.editingMirror = parsed;
                  ui.closeModal();
                  renderConfigForm(container, parsed, isCreate);
                  ui.toast('success', 'JSON 已应用');
                } catch (err) {
                  ui.toast('error', 'JSON 无效', err.message);
                }
              }
            }
          ]
        });
      });

      document.getElementById('gm-form').addEventListener('submit', async (e) => {
        e.preventDefault();
        const payload = collectMirrorPayload();
        if (!/^[a-zA-Z0-9_-]{2,64}$/.test(payload.mirrorId)) {
          ui.toast('warning', '校验失败', 'mirrorId 须为 2-64 位字母、数字、下划线或短横线');
          return;
        }
        if (!payload.name || !payload.targetRepoUrl) {
          ui.toast('warning', '校验失败', 'name 与 targetRepoUrl 不能为空');
          return;
        }
        if (payload.targetAuth.authType === 'SSH_KEY' && !payload.targetAuth.sshPrivateKeyPath) {
          ui.toast('warning', '校验失败', '选择 SSH_KEY 认证时必须填写 sshPrivateKeyPath');
          return;
        }
        if (payload.targetAuth.authType === 'HTTPS_TOKEN' && !payload.targetAuth.httpsToken) {
          ui.toast('warning', '校验失败', '选择 HTTPS_TOKEN 认证时必须填写 httpsToken');
          return;
        }
        const btn = document.getElementById('btn-gm-save');
        btn.disabled = true;
        try {
          const saved = await api.saveMirror(payload);
          state.creating = false;
          state.selectedId = saved.mirrorId;
          state.activeTab = 'ops';
          ui.toast('success', '镜像配置已保存', saved.mirrorId);
          await loadMirrors();
        } catch (err) {
          ui.toast('error', '保存失败', err.message);
        } finally {
          btn.disabled = false;
        }
      });
    }

    async function handleScanInbox() {
      if (!state.selectedId) return;
      const btn = document.getElementById('btn-gm-scan');
      btn.disabled = true;
      btn.textContent = '扫描中...';
      try {
        const records = await api.scanMirrorInbox(state.selectedId);
        const cnt = Array.isArray(records) ? records.length : 0;
        ui.toast('success', 'Inbox 扫描完成', cnt > 0 ? ('共导入 ' + cnt + ' 个同步包') : 'Inbox 暂无待处理同步包');
        await loadMirrors();
      } catch (err) {
        ui.toast('error', '扫描 Inbox 失败', err.message);
        await loadMirrors();
      } finally {
        btn.disabled = false;
        btn.textContent = '扫描 Inbox';
      }
    }

    async function handleRebuild() {
      if (!state.selectedId) return;
      const ok = await ui.confirmAction({
        title: '确认全量重放邮箱改写规则',
        message: '将基于 refs/upstream/* 按最新 emailRewriteRule 重新改写 Commit/Tag 并强制推送至内网目标仓库。\n确认继续吗？'
      });
      if (!ok) return;

      const btn = document.getElementById('btn-gm-rebuild');
      btn.disabled = true;
      btn.textContent = '重放推送中...';
      try {
        const rec = await api.rebuildMirror(state.selectedId);
        ui.toast('success', '重放并推送完成', 'Commits: ' + rec.rewrittenCommits + ' · Pushed: ' + rec.pushedRefs);
        await loadMirrors();
      } catch (err) {
        ui.toast('error', '重放失败', err.message);
        await loadMirrors();
      } finally {
        btn.disabled = false;
        btn.textContent = '重放规则并推送';
      }
    }

    loadMirrors();
  });
})(window);
