(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('dashboard');

    const state = {
      projects: [],
      mirrors: [],
      statusByProject: {},
      probing: {},
      filterTool: 'ALL',
      search: '',
      viewMode: localStorage.getItem('qd_dash_view') || 'cards'
    };

    const bannerEl = document.getElementById('dashboard-banner');
    const projectsContainer = document.getElementById('projects-container');
    const mirrorsBody = document.getElementById('mirrors-summary-body');
    const searchInput = document.getElementById('search-input');

    // Sync view switch initial state
    document.querySelectorAll('#view-switch .seg-btn').forEach((btn) => {
      btn.classList.toggle('active', btn.dataset.view === state.viewMode);
      btn.addEventListener('click', () => {
        state.viewMode = btn.dataset.view;
        localStorage.setItem('qd_dash_view', state.viewMode);
        document.querySelectorAll('#view-switch .seg-btn').forEach((b) => b.classList.toggle('active', b === btn));
        renderProjects();
      });
    });

    document.querySelectorAll('#tool-filter .seg-btn').forEach((btn) => {
      btn.addEventListener('click', () => {
        state.filterTool = btn.dataset.tool;
        document.querySelectorAll('#tool-filter .seg-btn').forEach((b) => b.classList.toggle('active', b === btn));
        renderProjects();
      });
    });

    searchInput.addEventListener('input', () => {
      state.search = searchInput.value.trim().toLowerCase();
      renderProjects();
    });

    document.getElementById('btn-refresh-all').addEventListener('click', loadDashboard);
    document.getElementById('btn-probe-all').addEventListener('click', probeAllProjects);

    async function loadDashboard() {
      bannerEl.innerHTML = '';
      try {
        const [projects, mirrors] = await Promise.all([
          api.listProjects(),
          api.listMirrors().catch(() => [])
        ]);
        state.projects = Array.isArray(projects) ? projects : [];
        state.mirrors = Array.isArray(mirrors) ? mirrors : [];
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        renderKpis();
        renderProjects();
        renderMirrorsSummary();
      } catch (err) {
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', err.status === 401 ? '需要 Token' : '连接异常');
        bannerEl.innerHTML =
          '<div class="banner banner-danger">' +
          '  <div>' +
          '    <strong>无法加载服务端数据</strong>' +
          '    <div class="mt-1">' + ui.escapeHtml(err.message) + '</div>' +
          '  </div>' +
          '  <div class="toolbar-group">' +
          '    <button type="button" class="btn btn-sm btn-primary" id="banner-conn-btn">配置服务地址 / Token</button>' +
          '    <button type="button" class="btn btn-sm" id="banner-retry-btn">重试</button>' +
          '  </div>' +
          '</div>';
        document.getElementById('banner-conn-btn').addEventListener('click', () => ui.openConnectionModal(err.status === 401));
        document.getElementById('banner-retry-btn').addEventListener('click', loadDashboard);

        projectsContainer.innerHTML =
          '<div class="card"><div class="empty-state">' +
          '  <h3>暂未连接到 Quick-Deploy 服务</h3>' +
          '  <p>请检查服务端是否运行，或在右上角配置正确的 Base URL 与 X-Deploy-Token。</p>' +
          '</div></div>';
        mirrorsBody.innerHTML = '<span class="muted">暂无数据</span>';
      }
    }

    function renderKpis() {
      const list = state.projects;
      const counts = { MAVEN: 0, GRADLE: 0, STATIC: 0 };
      let totalServers = 0;
      const hostSet = new Set();

      list.forEach((p) => {
        const t = String(p.buildTool || 'MAVEN').toUpperCase();
        if (counts[t] !== undefined) counts[t]++;
        (p.remoteServers || []).forEach((s) => {
          totalServers++;
          if (s.host) hostSet.add(s.host);
        });
      });

      document.getElementById('kpi-projects').textContent = String(list.length);
      document.getElementById('kpi-projects-sub').textContent =
        'MAVEN ' + counts.MAVEN + ' · GRADLE ' + counts.GRADLE + ' · STATIC ' + counts.STATIC;

      document.getElementById('kpi-servers').textContent = String(totalServers);
      document.getElementById('kpi-servers-sub').textContent = '覆盖 ' + hostSet.size + ' 台独立主机';

      const probedEntries = Object.values(state.statusByProject);
      if (probedEntries.length === 0) {
        document.getElementById('kpi-running').textContent = '未探测';
        document.getElementById('kpi-running-sub').textContent = '点击“探测全部运行状态”检查进程';
      } else {
        const running = probedEntries.filter((s) => s.overallStatus === 'RUNNING').length;
        const failed = probedEntries.filter((s) => s.overallStatus === 'FAILED').length;
        document.getElementById('kpi-running').textContent = running + ' / ' + probedEntries.length;
        document.getElementById('kpi-running-sub').textContent =
          'RUNNING ' + running + ' · FAILED ' + failed + ' · 其他 ' + (probedEntries.length - running - failed);
      }

      const mirrors = state.mirrors;
      const mSuccess = mirrors.filter((m) => m.lastSyncStatus === 'SUCCESS').length;
      const mFail = mirrors.filter((m) => m.lastSyncStatus === 'FAILED').length;
      document.getElementById('kpi-mirrors').textContent = String(mirrors.length);
      if (mirrors.length > 0) {
        document.getElementById('kpi-mirrors-sub').innerHTML =
          '正常 ' + mSuccess + ' · 失败 ' + mFail + ' · <a href="git-mirrors.html">进入镜像中心 &rarr;</a>';
      }
    }

    function getFilteredProjects() {
      return state.projects.filter((p) => {
        if (state.filterTool !== 'ALL' && String(p.buildTool || '').toUpperCase() !== state.filterTool) {
          return false;
        }
        if (!state.search) return true;
        const hay = [
          p.projectId,
          p.name,
          p.subModulePath,
          p.buildTool,
          ...(p.remoteServers || []).map((s) => (s.serverId || '') + ' ' + (s.host || ''))
        ].join(' ').toLowerCase();
        return hay.includes(state.search);
      });
    }

    function renderProjects() {
      const list = getFilteredProjects();
      if (list.length === 0) {
        projectsContainer.innerHTML =
          '<div class="card"><div class="empty-state">' +
          '  <h3>' + (state.projects.length === 0 ? '尚未注册任何项目' : '没有匹配过滤条件的项目') + '</h3>' +
          '  <p>' + (state.projects.length === 0
            ? '点击下方按钮创建您的第一个 Maven、Gradle 或 STATIC 前端部署项目。'
            : '请尝试修改搜索关键词或重置筛选条件。') + '</p>' +
          (state.projects.length === 0
            ? '<a href="project-edit.html" class="btn btn-primary">+ 创建第一个项目</a>'
            : '') +
          '</div></div>';
        return;
      }

      if (state.viewMode === 'table') {
        renderTableView(list);
      } else {
        renderCardsView(list);
      }
    }

    function renderStatusCell(projectId) {
      if (state.probing[projectId]) {
        return '<span class="badge badge-info"><span class="spinner" style="width:10px;height:10px;"></span> 探测中</span>';
      }
      const st = state.statusByProject[projectId];
      if (!st) {
        return '<span class="badge badge-neutral">未探测</span>';
      }
      const nodes = st.nodes || [];
      const runningCount = nodes.filter((n) => n.status === 'RUNNING').length;
      return ui.statusBadge(st.overallStatus) +
        ' <span class="muted" style="font-size:11.5px;">(' + runningCount + '/' + nodes.length + ' 节点)</span>';
    }

    function renderCardsView(list) {
      projectsContainer.innerHTML = '<div class="cards-grid">' +
        list.map((p) => {
          const servers = p.remoteServers || [];
          const projectUrl = 'project.html?id=' + encodeURIComponent(p.projectId);
          const editUrl = 'project-edit.html?id=' + encodeURIComponent(p.projectId);
          return (
            '<article class="project-card" data-pid="' + ui.escapeHtml(p.projectId) + '">' +
            '  <div class="project-card-top">' +
            '    <div style="min-width:0;">' +
            '      <h3 class="project-card-title"><a href="' + projectUrl + '" style="color:inherit;">' + ui.escapeHtml(p.name) + '</a></h3>' +
            '      <div class="project-card-id">' + ui.escapeHtml(p.projectId) +
            (p.subModulePath ? ' · 子模块: ' + ui.escapeHtml(p.subModulePath) : '') +
            '      </div>' +
            '    </div>' +
            '    <div class="flex-center" style="flex-shrink:0;">' +
            ui.buildToolBadge(p.buildTool) +
            '    </div>' +
            '  </div>' +
            '  <div class="flex-between" style="font-size:12.5px;">' +
            '    <span>实时状态: ' + renderStatusCell(p.projectId) + '</span>' +
            '    <span class="muted">更新: ' + ui.escapeHtml(ui.fmtDate(p.updatedAt)) + '</span>' +
            '  </div>' +
            '  <div class="kv-list">' +
            '    <div class="kv-item"><span class="kv-k">最新源码版本</span><span class="kv-v mono">' + ui.escapeHtml(p.latestSourceVersion || '-') + '</span></div>' +
            '    <div class="kv-item"><span class="kv-k">最新成功构建</span><span class="kv-v mono">' + ui.escapeHtml(p.latestBuildId || '-') + '</span></div>' +
            '    <div class="kv-item"><span class="kv-k">当前已部署构建</span><span class="kv-v mono">' + ui.escapeHtml(p.currentDeployedBuildId || '-') + '</span></div>' +
            '    <div class="kv-item"><span class="kv-k">目标节点数</span><span class="kv-v">' + servers.length + ' 台</span></div>' +
            '  </div>' +
            '  <div class="server-chips">' +
            servers.slice(0, 4).map((s) =>
              '<span class="server-chip" title="' + ui.escapeHtml(s.remoteDeployDir || '') + '">' +
              ui.escapeHtml(s.serverId || 'node') + ' @ ' + ui.escapeHtml(s.host) + ':' + ui.escapeHtml(s.port || 22) +
              '</span>'
            ).join('') +
            (servers.length > 4 ? '<span class="server-chip">+' + (servers.length - 4) + ' 更多</span>' : '') +
            '  </div>' +
            '  <div class="project-card-actions">' +
            '    <a href="' + projectUrl + '" class="btn btn-sm btn-primary">工作台</a>' +
            '    <button type="button" class="btn btn-sm btn-outline-primary act-pipeline" data-id="' + ui.escapeHtml(p.projectId) + '">一键发布</button>' +
            '    <button type="button" class="btn btn-sm act-probe" data-id="' + ui.escapeHtml(p.projectId) + '">探测状态</button>' +
            '    <a href="' + editUrl + '" class="btn btn-sm">配置</a>' +
            '  </div>' +
            '</article>'
          );
        }).join('') +
        '</div>';

      bindProjectRowActions();
    }

    function renderTableView(list) {
      projectsContainer.innerHTML =
        '<div class="table-wrap">' +
        '  <table class="table">' +
        '    <thead><tr>' +
        '      <th>项目</th><th>构建类型</th><th>目标节点</th><th>源码 / 构建 / 当前部署</th><th>实时状态</th><th>操作</th>' +
        '    </tr></thead>' +
        '    <tbody>' +
        list.map((p) => {
          const servers = p.remoteServers || [];
          const projectUrl = 'project.html?id=' + encodeURIComponent(p.projectId);
          const editUrl = 'project-edit.html?id=' + encodeURIComponent(p.projectId);
          return (
            '<tr>' +
            '  <td>' +
            '    <div><strong><a href="' + projectUrl + '">' + ui.escapeHtml(p.name) + '</a></strong></div>' +
            '    <div class="mono muted" style="font-size:12px;">' + ui.escapeHtml(p.projectId) +
            (p.subModulePath ? ' / ' + ui.escapeHtml(p.subModulePath) : '') + '</div>' +
            '  </td>' +
            '  <td>' + ui.buildToolBadge(p.buildTool) + '</td>' +
            '  <td>' +
            servers.map((s) =>
              '<div class="mono" style="font-size:12px;">' + ui.escapeHtml(s.serverId || 'node') + ': ' + ui.escapeHtml(s.host) + ':' + (s.port || 22) + '</div>'
            ).join('') +
            '  </td>' +
            '  <td class="mono" style="font-size:12px;">' +
            '    <div>源码: ' + ui.escapeHtml(p.latestSourceVersion || '-') + '</div>' +
            '    <div>构建: ' + ui.escapeHtml(p.latestBuildId || '-') + '</div>' +
            '    <div>线上: ' + ui.escapeHtml(p.currentDeployedBuildId || '-') + '</div>' +
            '  </td>' +
            '  <td>' + renderStatusCell(p.projectId) + '</td>' +
            '  <td>' +
            '    <div class="toolbar-group">' +
            '      <a href="' + projectUrl + '" class="btn btn-xs btn-primary">工作台</a>' +
            '      <button type="button" class="btn btn-xs btn-outline-primary act-pipeline" data-id="' + ui.escapeHtml(p.projectId) + '">一键发布</button>' +
            '      <button type="button" class="btn btn-xs act-probe" data-id="' + ui.escapeHtml(p.projectId) + '">探测</button>' +
            '      <a href="' + editUrl + '" class="btn btn-xs">配置</a>' +
            '    </div>' +
            '  </td>' +
            '</tr>'
          );
        }).join('') +
        '    </tbody>' +
        '  </table>' +
        '</div>';

      bindProjectRowActions();
    }

    function bindProjectRowActions() {
      projectsContainer.querySelectorAll('.act-probe').forEach((btn) => {
        btn.addEventListener('click', () => probeProject(btn.dataset.id));
      });
      projectsContainer.querySelectorAll('.act-pipeline').forEach((btn) => {
        btn.addEventListener('click', () => openQuickPipelineModal(btn.dataset.id));
      });
    }

    async function probeProject(projectId, silent) {
      state.probing[projectId] = true;
      renderProjects();
      try {
        const status = await api.getStatus(projectId);
        state.statusByProject[projectId] = status;
        if (!silent) {
          ui.toast('success', '状态探测完成: ' + projectId, '整体状态: ' + status.overallStatus);
        }
      } catch (err) {
        if (!silent) {
          ui.toast('error', '探测失败: ' + projectId, err.message);
        }
      } finally {
        state.probing[projectId] = false;
        renderKpis();
        renderProjects();
      }
    }

    async function probeAllProjects() {
      const list = getFilteredProjects();
      if (list.length === 0) return;
      const btn = document.getElementById('btn-probe-all');
      btn.disabled = true;
      btn.textContent = '探测中...';
      try {
        await Promise.all(list.map((p) => probeProject(p.projectId, true)));
        ui.toast('success', '全部项目状态探测完成', '共检查 ' + list.length + ' 个项目');
      } finally {
        btn.disabled = false;
        btn.textContent = '探测全部运行状态';
      }
    }

    function openQuickPipelineModal(projectId) {
      const project = state.projects.find((p) => p.projectId === projectId);
      if (!project) return;
      const isStatic = project.buildTool === 'STATIC';

      ui.openModal({
        title: '一键全链路发布 — ' + project.name + ' (' + projectId + ')',
        bodyHtml:
          '<div class="stack-md">' +
          '  <div class="banner banner-info" style="margin-bottom:0;">' +
          (isStatic
            ? '当前项目为 <strong>STATIC 前端静态站点</strong>：上传 dist 压缩包后，将自动归档并 SFTP 分发解压至目标目录。'
            : '当前项目为 <strong>' + ui.escapeHtml(project.buildTool) + '</strong>：上传源码 ZIP 后，将串行执行解压 -> 编译打包 -> SFTP 上传 -> SSH 优雅重启。') +
          '  </div>' +
          '  <div class="form-group">' +
          '    <label class="form-label">版本号 (可选)</label>' +
          '    <input type="text" class="input mono" id="qm-version" placeholder="例如 v1.0.2（留空自动生成时间戳版本）">' +
          '  </div>' +
          '  <div class="form-group">' +
          '    <label class="form-label">选择压缩包 (.zip) <span class="required">*</span></label>' +
          '    <div class="dropzone" id="qm-dropzone">' +
          ui.iconUpload() +
          '      <div class="dropzone-title">点击选择或拖拽 .zip 文件到此处</div>' +
          '      <div class="dropzone-sub">' + (isStatic ? '上传 dist.zip 或前端静态产物目录打包文件' : '上传净室源码压缩包（排除 .git / target / node_modules）') + '</div>' +
          '      <div id="qm-file-label"></div>' +
          '    </div>' +
          '    <input type="file" id="qm-file-input" accept=".zip" class="hidden">' +
          '  </div>' +
          '  <div class="progress-wrap" id="qm-progress">' +
          '    <div class="progress-bar-bg"><div class="progress-bar-fill"></div></div>' +
          '    <div class="progress-meta"><span class="progress-left">准备上传</span><span class="progress-right">0%</span></div>' +
          '  </div>' +
          '  <div id="qm-result"></div>' +
          '</div>',
        buttons: [
          { label: '关闭', className: 'btn', onClick: ui.closeModal },
          {
            label: '开始一键发布',
            className: 'btn btn-primary',
            onClick: async (_, submitBtn) => {
              const file = dz.getFile();
              if (!file) {
                ui.toast('warning', '请先选择 .zip 文件');
                return;
              }
              const version = document.getElementById('qm-version').value.trim();
              const progEl = document.getElementById('qm-progress');
              const resEl = document.getElementById('qm-result');
              submitBtn.disabled = true;
              const startTs = Date.now();
              let timer = null;
              resEl.innerHTML = '';

              try {
                const result = await api.runPipeline(projectId, file, version, (p) => {
                  if (p.phase === 'processing' && !timer) {
                    timer = setInterval(() => {
                      const sec = Math.floor((Date.now() - startTs) / 1000);
                      ui.updateProgress(progEl, {
                        phase: 'processing',
                        processingText: isStatic ? '服务端正在归档并 SFTP 解压部署...' : '服务端正在编译打包并 SSH 远程重启...',
                        elapsedText: '已耗时 ' + sec + 's'
                      });
                    }, 500);
                  }
                  ui.updateProgress(progEl, p);
                });
                if (timer) clearInterval(timer);
                ui.updateProgress(progEl, null);

                const buildId = result && result.buildRecord ? result.buildRecord.buildId : '-';
                const overall = result && result.runtimeStatus ? result.runtimeStatus.overallStatus : '-';
                resEl.innerHTML =
                  '<div class="banner banner-success" style="margin-bottom:0;">' +
                  '  <div>' +
                  '    <strong>全链路发布成功！</strong>' +
                  '    <div class="mt-1 mono" style="font-size:12px;">构建号: ' + ui.escapeHtml(buildId) + ' · 运行状态: ' + ui.escapeHtml(overall) + '</div>' +
                  '  </div>' +
                  '  <a href="project.html?id=' + encodeURIComponent(projectId) + '" class="btn btn-sm btn-primary">前往项目详情</a>' +
                  '</div>';
                ui.toast('success', '发布成功: ' + projectId, '构建号: ' + buildId);
                if (result && result.runtimeStatus) {
                  state.statusByProject[projectId] = result.runtimeStatus;
                }
                loadDashboard();
              } catch (err) {
                if (timer) clearInterval(timer);
                ui.updateProgress(progEl, null);
                resEl.innerHTML =
                  '<div class="banner banner-danger" style="margin-bottom:0;white-space:pre-wrap;word-break:break-word;">' +
                  '<strong>发布失败：</strong>' + ui.escapeHtml(err.message) +
                  '</div>';
                ui.toast('error', '发布失败: ' + projectId, err.message);
              } finally {
                submitBtn.disabled = false;
              }
            }
          }
        ]
      });

      const dz = ui.initDropzone({
        zone: 'qm-dropzone',
        input: 'qm-file-input',
        label: 'qm-file-label'
      });
    }

    function renderMirrorsSummary() {
      const mirrors = state.mirrors;
      if (!mirrors.length) {
        mirrorsBody.innerHTML =
          '<div class="flex-between">' +
          '  <span class="muted">尚未配置 Git 离线摆渡镜像。</span>' +
          '  <a href="git-mirrors.html" class="btn btn-sm btn-outline-primary">+ 新建 Git 镜像</a>' +
          '</div>';
        return;
      }

      mirrorsBody.innerHTML =
        '<div class="table-wrap">' +
        '  <table class="table">' +
        '    <thead><tr><th>镜像 ID / 名称</th><th>内网目标仓库</th><th>最新序号 (Seq)</th><th>同步状态</th><th>自动扫包</th><th>操作</th></tr></thead>' +
        '    <tbody>' +
        mirrors.map((m) =>
          '<tr>' +
          '  <td><strong>' + ui.escapeHtml(m.name) + '</strong><div class="mono muted" style="font-size:12px;">' + ui.escapeHtml(m.mirrorId) + '</div></td>' +
          '  <td class="mono" style="font-size:12px;max-width:340px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;">' + ui.escapeHtml(m.targetRepoUrl) + '</td>' +
          '  <td class="mono">#' + ui.escapeHtml(m.lastAppliedSeq) + '</td>' +
          '  <td>' + ui.statusBadge(m.lastSyncStatus) + '</td>' +
          '  <td>' + (m.autoWatchInbox ? '<span class="badge badge-info">开启</span>' : '<span class="badge badge-neutral">关闭</span>') + '</td>' +
          '  <td><a href="git-mirrors.html?id=' + encodeURIComponent(m.mirrorId) + '" class="btn btn-xs">管理镜像</a></td>' +
          '</tr>'
        ).join('') +
        '    </tbody>' +
        '  </table>' +
        '</div>';
    }

    loadDashboard();
  });
})(window);
