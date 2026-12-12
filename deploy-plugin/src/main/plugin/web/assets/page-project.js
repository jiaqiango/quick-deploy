(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('projects');

    const state = {
      projectId: ui.getParam('id').trim(),
      projects: [],
      project: null,
      builds: [],
      runtimeStatus: null,
      selectedBuildId: null,
      buildLogLines: [],
      asyncLogLines: [],
      runtimeLogLines: [],
      shellRunning: false,
      shellHistory: [],
      lastShellOutput: '',
      deploymentPollBusy: false,
      activeDeploymentIds: new Set(),
      timers: {
        asyncBuild: null,
        buildLog: null,
        runtimePoll: null,
        runtimeLog: null,
        deploymentPoll: null
      }
    };

    const projectSelect = document.getElementById('pw-project-select');
    const bannerEl = document.getElementById('pw-banner');
    document.getElementById('pipe-icon').innerHTML = ui.iconUpload();

    // 节点位置展示：本地节点不显示 host:port
    function nodeLocation(server) {
      if (!server) return '未知节点';
      return server.nodeType === 'LOCAL' ? '本机节点' : (server.host + ':' + (server.port || 22));
    }

    function nodeConfig(serverId) {
      const servers = (state.project && state.project.remoteServers) || [];
      return servers.find((s) => s.serverId === serverId) || null;
    }

    // Set default lines preference
    const prefs = api.getPrefs();
    document.getElementById('bl-lines').value = String(prefs.logLines);
    document.getElementById('rl-lines').value = String(prefs.logLines);

    // Tab switching
    function activateTab(tabName) {
      document.querySelectorAll('#pw-tabs .tab-btn').forEach((b) => {
        b.classList.toggle('active', b.dataset.tab === tabName);
      });
      document.querySelectorAll('.tab-panel').forEach((p) => {
        p.classList.toggle('active', p.id === 'tab-' + tabName);
      });
      if (tabName === 'builds' && state.projectId) {
        loadBuilds();
      } else if (tabName === 'runtime' && state.projectId && !state.runtimeStatus) {
        loadRuntimeStatus();
      } else if (tabName === 'logs' && state.projectId && state.runtimeLogLines.length === 0) {
        fetchRuntimeLogs();
      }
    }

    document.querySelectorAll('#pw-tabs .tab-btn').forEach((btn) => {
      btn.addEventListener('click', () => activateTab(btn.dataset.tab));
    });

    // Dropzones
    const pipeDz = ui.initDropzone({
      zone: 'pipe-dropzone',
      input: 'pipe-file-input',
      label: 'pipe-file-label'
    });
    const upDz = ui.initDropzone({
      zone: 'up-dropzone',
      input: 'up-file-input',
      label: 'up-file-label'
    });

    function clearTimer(key) {
      if (state.timers[key]) {
        clearInterval(state.timers[key]);
        state.timers[key] = null;
      }
    }

    global.addEventListener('beforeunload', () => {
      Object.keys(state.timers).forEach(clearTimer);
    });

    async function bootstrap() {
      bannerEl.innerHTML = '';
      try {
        const list = await api.listProjects();
        state.projects = Array.isArray(list) ? list : [];
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));

        projectSelect.innerHTML = '';
        if (state.projects.length === 0) {
          document.getElementById('pw-title').textContent = '暂无已注册项目';
          document.getElementById('pw-subtitle').textContent = '请先创建一个项目配置。';
          bannerEl.innerHTML =
            '<div class="banner banner-info"><span>当前还没有任何项目，请先新建项目配置。</span><a href="project-edit.html" class="btn btn-sm btn-primary">+ 新建项目</a></div>';
          return;
        }

        if (!state.projectId || !state.projects.some((p) => p.projectId === state.projectId)) {
          state.projectId = state.projects[0].projectId;
          if (global.history && global.history.replaceState) {
            const url = new URL(global.location.href);
            url.searchParams.set('id', state.projectId);
            global.history.replaceState(null, '', url.toString());
          }
        }

        state.projects.forEach((p) => {
          const opt = document.createElement('option');
          opt.value = p.projectId;
          opt.textContent = p.name + ' (' + p.projectId + ')';
          opt.selected = p.projectId === state.projectId;
          projectSelect.appendChild(opt);
        });

        projectSelect.onchange = () => {
          global.location.href = 'project.html?id=' + encodeURIComponent(projectSelect.value);
        };

        await loadProjectAll();

        const initTab = ui.getParam('tab');
        if (initTab && ['release', 'builds', 'runtime', 'logs'].includes(initTab)) {
          activateTab(initTab);
        }
      } catch (err) {
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
        bannerEl.innerHTML =
          '<div class="banner banner-danger"><span>加载项目失败: ' + ui.escapeHtml(err.message) + '</span>' +
          '<button type="button" class="btn btn-sm btn-primary" id="pw-conn-retry">配置连接</button></div>';
        document.getElementById('pw-conn-retry').addEventListener('click', () => ui.openConnectionModal(err.status === 401));
      }
    }

    async function loadProjectAll() {
      if (!state.projectId) return;
      const [project, builds] = await Promise.all([
        api.getProject(state.projectId),
        api.listBuilds(state.projectId).catch(() => [])
      ]);
      state.project = project;
      state.builds = Array.isArray(builds) ? builds : [];
      renderProjectMeta();
      renderBuildsTable();
      populateDeploySelectors();
      if (project.deploymentMode === 'REMOTE_PLUGIN') {
        refreshDeployments().catch(() => {});
        if (!state.timers.deploymentPoll) {
          state.timers.deploymentPoll = setInterval(() => refreshDeployments().catch(() => {}), 3000);
        }
      } else {
        clearTimer('deploymentPoll');
      }
    }

    function renderProjectMeta() {
      const p = state.project;
      if (!p) return;
      const isStatic = p.buildTool === 'STATIC';
      const isPlugin = p.deploymentMode === 'REMOTE_PLUGIN';
      document.getElementById('plugin-card').classList.toggle('hidden', !isPlugin);

      document.title = p.name + ' (' + p.projectId + ') — Quick-Deploy';
      document.getElementById('pw-title').textContent = p.name;
      document.getElementById('pw-tool-badge').innerHTML = ui.buildToolBadge(p.buildTool);
      document.getElementById('pw-subtitle').textContent =
        'projectId: ' + p.projectId + (p.subModulePath ? ' · 子模块: ' + p.subModulePath : '') +
        ' · 更新时间: ' + ui.fmtDate(p.updatedAt);

      document.getElementById('btn-pw-edit').href = 'project-edit.html?id=' + encodeURIComponent(p.projectId);
      document.getElementById('pw-src-ver').textContent = p.latestSourceVersion || '-';
      document.getElementById('pw-submod-meta').textContent = p.subModulePath ? ('子模块: ' + p.subModulePath) : '根目录工程';
      document.getElementById('pw-latest-build').textContent = p.latestBuildId || '-';
      document.getElementById('pw-build-args-meta').textContent = isStatic ? 'STATIC 静态归档' : (p.buildArgs || '-');
      document.getElementById('pw-deployed-build').textContent = p.currentDeployedBuildId || '-';

      const servers = p.remoteServers || [];
      document.getElementById('pw-nodes-meta').textContent =
        '节点数: ' + servers.length + ' (' + servers.map((s) => s.serverId || s.host).join(', ') + ')';

      // Adapt UI for STATIC vs Java
      document.getElementById('pipe-targets-readonly').value =
        servers.map((s) => (s.serverId || 'node') + ' @ ' + nodeLocation(s)).join(' ; ') || '未配置节点';
      document.getElementById('pipe-desc').textContent = isPlugin
        ? (isStatic ? '上传静态包 → 归档 → 验证资源 → 切换版本目录' : '上传源码 → 编译 → 候选就绪检查 → 切流 → 旧请求排空')
        : isStatic
        ? '上传静态包 ZIP -> 归档 dist.zip -> 分发到目标节点 -> 解压替换站点目录'
        : '上传源码 ZIP -> 同步编译打包 -> 分发到目标节点 -> 优雅重启与存活校验';
      document.getElementById('pipe-drop-hint').textContent = isStatic
        ? '直接上传前端打包产物 dist.zip（支持自动剥离外层单层目录），限制 500MB'
        : '请排除 .git / target / build / node_modules / .idea，限制 500MB';

      document.getElementById('grp-step-build-args').classList.toggle('hidden', isStatic);
      document.getElementById('grp-dep-jvm').classList.toggle('hidden', isStatic);
      document.getElementById('grp-dep-app').classList.toggle('hidden', isStatic);
      document.getElementById('rl-path-hint').textContent = isStatic
        ? '(.quickdeploy/deploy.log)'
        : '(logs/app.log)';
      const historical = Boolean(p.consoleSelfUpdate);
      document.getElementById('pw-legacy-note').classList.toggle('hidden', !historical);
      for (const id of ['btn-run-pipeline', 'btn-step-upload', 'btn-step-build', 'btn-step-deploy',
          'btn-rt-restart-all', 'btn-rt-stop-all', 'btn-plugin-install']) {
        document.getElementById(id).disabled = historical;
      }
    }

    const deploymentPhases = {
      UPLOADING: '上传产物', PREPARING: '准备产物', STARTING: '启动候选版本', READY: '候选版本就绪',
      SWITCHING: '切换入口', OBSERVING: '观察新版本', DRAINING: '等待旧请求完成',
      SUCCEEDED: '发布完成', FAILED: '发布失败', ROLLED_BACK: '已恢复旧版本', UNKNOWN: '连接中断，待核验目标机结果',
      INTERRUPTED: '插件重启，需检查当前版本', PENDING_CLEANUP: '旧实例待回收'
    };

    async function refreshDeployments() {
      if (!state.project || state.project.deploymentMode !== 'REMOTE_PLUGIN' || state.deploymentPollBusy) return;
      state.deploymentPollBusy = true;
      try {
        const records = await api.listDeployments(state.projectId);
        const list = Array.isArray(records) ? await Promise.all(records.map(async (record) => {
          if (record.terminal) return record;
          try { return await api.getDeployment(state.projectId, record.deploymentId); } catch (_) { return record; }
        })) : [];
        const justFinished = list.some((r) => r.terminal && state.activeDeploymentIds.has(r.deploymentId));
        state.activeDeploymentIds = new Set(list.filter((r) => !r.terminal).map((r) => r.deploymentId));
        list.sort((a, b) => String(b.startedAt || '').localeCompare(String(a.startedAt || '')));
        document.getElementById('deployment-progress').innerHTML = list.length
          ? list.slice(0, 12).map((r) =>
            '<div class="server-block" style="margin-bottom:8px;font-size:12.5px;">' +
            '<div class="flex-between"><strong>' + ui.escapeHtml(r.serverId || '-') + ' · ' + ui.escapeHtml(r.buildId || '-') + '</strong>' + ui.statusBadge(r.phase) + '</div>' +
            '<div>' + ui.escapeHtml(deploymentPhases[r.phase] || r.phase || '等待状态') +
            (r.message ? ' · ' + ui.escapeHtml(r.message) : '') + '</div>' +
            '<div class="mono muted" style="word-break:break-all;">部署编号: ' + ui.escapeHtml(r.deploymentId || '-') + '</div>' +
            '<button type="button" class="btn btn-xs act-check-deployment" data-did="' + ui.escapeHtml(r.deploymentId || '') + '">核验目标机结果</button>' +
            '</div>').join('')
          : '<span class="muted">暂无部署记录；发布开始后会自动刷新。</span>';
        document.querySelectorAll('.act-check-deployment').forEach((button) => {
          button.addEventListener('click', async () => {
            button.disabled = true;
            try {
              const r = await api.getDeployment(state.projectId, button.dataset.did);
              ui.toast(r.terminal && !r.success ? 'warning' : 'info', deploymentPhases[r.phase] || r.phase || '部署状态',
                (r.message || '') + ' · ' + r.deploymentId);
              await refreshDeployments();
            } catch (err) {
              ui.toast('error', '核验失败', err.message);
            } finally {
              button.disabled = false;
            }
          });
        });
        if (justFinished) {
          const freshProject = await api.getProject(state.projectId).catch(() => null);
          if (freshProject) {
            state.project = freshProject;
            renderProjectMeta();
            renderBuildsTable();
            populateDeploySelectors();
          }
        }
      } finally {
        state.deploymentPollBusy = false;
      }
    }

    function renderPluginStatus(nodes) {
      document.getElementById('plugin-status').innerHTML = (Array.isArray(nodes) ? nodes : []).map((n) =>
        '<div style="margin-bottom:6px;"><strong>' + ui.escapeHtml(n.serverId || '-') + '</strong> ' +
        ui.statusBadge(n.running ? 'RUNNING' : (n.installed ? 'STOPPED' : 'PENDING')) +
        ' <span>' + ui.escapeHtml(n.message || (n.running ? '插件运行中' : '尚未就绪')) + '</span></div>'
      ).join('') || '<span class="muted">未返回节点信息。</span>';
    }

    document.getElementById('btn-plugin-status').addEventListener('click', async (event) => {
      event.currentTarget.disabled = true;
      try {
        renderPluginStatus(await api.getPluginStatus(state.projectId));
      } catch (err) {
        document.getElementById('plugin-status').textContent = '检查失败: ' + err.message;
      } finally {
        document.getElementById('btn-plugin-status').disabled = false;
      }
    });
    document.getElementById('btn-plugin-install').addEventListener('click', async () => {
      const button = document.getElementById('btn-plugin-install');
      button.disabled = true;
      document.getElementById('plugin-status').textContent = '正在检查 Java 并安装、启动插件…';
      try {
        renderPluginStatus(await api.installPlugin(state.projectId));
      } catch (err) {
        document.getElementById('plugin-status').textContent = '安装失败: ' + err.message;
      } finally {
        button.disabled = false;
      }
    });
    document.getElementById('btn-deployments-refresh').addEventListener('click', () => {
      refreshDeployments().catch((err) => ui.toast('error', '刷新部署记录失败', err.message));
    });

    function populateDeploySelectors() {
      const p = state.project;
      if (!p) return;

      const buildSel = document.getElementById('dep-build-id');
      const prevBuild = buildSel.value;
      buildSel.innerHTML = '<option value="">默认最新成功构建 (' + ui.escapeHtml(p.latestBuildId || '无') + ')</option>';
      state.builds.filter((b) => b.status === 'SUCCESS').forEach((b) => {
        const opt = document.createElement('option');
        opt.value = b.buildId;
        opt.textContent = b.buildId + (b.sourceVersion ? ' [' + b.sourceVersion + ']' : '') +
          (b.buildId === p.currentDeployedBuildId ? ' (当前线上)' : '');
        if (b.buildId === prevBuild) opt.selected = true;
        buildSel.appendChild(opt);
      });

      const serverSel = document.getElementById('dep-server-id');
      const rlServerSel = document.getElementById('rl-server');
      const shTargetSel = document.getElementById('sh-target');
      const prevDepSrv = serverSel.value;
      const prevRlSrv = rlServerSel.value;
      const prevShTarget = shTargetSel.value;

      serverSel.innerHTML = '<option value="">全部节点 (' + (p.remoteServers || []).length + ' 个)</option>';
      rlServerSel.innerHTML = '';
      shTargetSel.innerHTML = '<option value="__BUILD_HOST__">编译机本机（项目源码目录）</option>';

      (p.remoteServers || []).forEach((s) => {
        const label = (s.serverId || 'default') + ' (' + nodeLocation(s) + ')';
        const o1 = document.createElement('option');
        o1.value = s.serverId;
        o1.textContent = label;
        if (s.serverId === prevDepSrv) o1.selected = true;
        serverSel.appendChild(o1);

        const o2 = document.createElement('option');
        o2.value = s.serverId;
        o2.textContent = label;
        if (s.serverId === prevRlSrv) o2.selected = true;
        rlServerSel.appendChild(o2);

        const o3 = document.createElement('option');
        o3.value = s.serverId;
        o3.textContent = '节点: ' + label;
        if (s.serverId === prevShTarget) o3.selected = true;
        shTargetSel.appendChild(o3);
      });
      document.getElementById('btn-rl-download-files').disabled = !rlServerSel.value;
      updateShellWorkdirPlaceholder();
    }

    // ==================== TAB 1: PIPELINE & STEP-BY-STEP ====================
    document.getElementById('btn-run-pipeline').addEventListener('click', async () => {
      const file = pipeDz.getFile();
      if (!file) {
        ui.toast('warning', '请先选择 .zip 压缩包');
        return;
      }
      const btn = document.getElementById('btn-run-pipeline');
      const progEl = document.getElementById('pipe-progress');
      const resEl = document.getElementById('pipe-result');
      const version = document.getElementById('pipe-version').value.trim();
      const isStatic = state.project && state.project.buildTool === 'STATIC';

      btn.disabled = true;
      resEl.innerHTML = '';
      const startTs = Date.now();
      let timer = null;

      try {
        const result = await api.runPipeline(state.projectId, file, version, (p) => {
          if (p.phase === 'processing' && !timer) {
            timer = setInterval(() => {
              const sec = Math.floor((Date.now() - startTs) / 1000);
              ui.updateProgress(progEl, {
                phase: 'processing',
                processingText: state.project.deploymentMode === 'REMOTE_PLUGIN'
                  ? '正在构建并发布，插件阶段见上方“部署记录与进度”…'
                  : isStatic
                  ? '正在归档静态包并 SFTP 上传解压...'
                  : '正在编译打包、SFTP 上传产物并执行 SSH 远程重启...',
                elapsedText: '已耗时 ' + sec + 's'
              });
            }, 500);
          }
          ui.updateProgress(progEl, p);
        });
        if (timer) clearInterval(timer);
        ui.updateProgress(progEl, null);

        const up = result.uploadResult || {};
        const bld = result.buildRecord || {};
        const rt = result.runtimeStatus || {};
        state.runtimeStatus = rt;
        renderRuntimeTable();

        resEl.innerHTML =
          '<div class="banner ' + (rt.overallStatus === 'STARTING' ? 'banner-info' : 'banner-success') + '" style="margin-bottom:0;flex-direction:column;align-items:stretch;">' +
          '  <div class="flex-between"><strong>' + (rt.overallStatus === 'STARTING' ? '构建成功，部署任务已受理！' : '全链路发布完成！') + '</strong>' + ui.statusBadge(rt.overallStatus) + '</div>' +
          '  <div class="grid-3 mt-1" style="font-size:12.5px;">' +
          '    <div><strong>1. 源码上传</strong><div class="mono">版本: ' + ui.escapeHtml(up.sourceVersion || '-') + '<br>文件数: ' + ui.escapeHtml(up.extractedFileCount) + ' (' + ui.fmtBytes(up.archiveSizeBytes) + ')</div></div>' +
          '    <div><strong>2. 构建归档</strong><div class="mono">构建号: ' + ui.escapeHtml(bld.buildId || '-') + '<br>产物: ' + ui.escapeHtml(bld.artifactFileName || '-') + ' (' + ui.fmtDuration(bld.durationMillis) + ')</div></div>' +
          '    <div><strong>3. 远程节点</strong><div class="mono">' +
          (rt.nodes || []).map((n) => ui.escapeHtml(n.serverId) + ': ' + ui.escapeHtml(n.status) + (n.pid ? ' (PID ' + n.pid + ')' : '')).join('<br>') +
          '    </div></div>' +
          '  </div>' +
          '</div>';

        ui.toast(rt.overallStatus === 'STARTING' ? 'info' : 'success', rt.overallStatus === 'STARTING' ? '构建成功，部署任务已受理' : '全链路发布成功', '构建号: ' + (bld.buildId || ''));
        pipeDz.clear();
        await loadProjectAll();
      } catch (err) {
        if (timer) clearInterval(timer);
        ui.updateProgress(progEl, null);
        resEl.innerHTML =
          '<div class="banner banner-danger" style="margin-bottom:0;white-space:pre-wrap;word-break:break-word;">' +
          '<strong>全链路发布失败：</strong>' + ui.escapeHtml(err.message) +
          '</div>';
        ui.toast('error', '全链路发布失败', err.message);
      } finally {
        btn.disabled = false;
      }
    });

    // Step 1: Upload
    document.getElementById('btn-step-upload').addEventListener('click', async () => {
      const file = upDz.getFile();
      if (!file) {
        ui.toast('warning', '请先选择源码 .zip 文件');
        return;
      }
      const btn = document.getElementById('btn-step-upload');
      const progEl = document.getElementById('up-progress');
      const resEl = document.getElementById('up-result');
      const version = document.getElementById('up-version').value.trim();

      btn.disabled = true;
      resEl.innerHTML = '';
      try {
        const res = await api.uploadSource(state.projectId, file, version, (p) => ui.updateProgress(progEl, p));
        ui.updateProgress(progEl, null);
        resEl.innerHTML =
          '<div class="text-success">上传成功！版本 <code class="mono">' + ui.escapeHtml(res.sourceVersion) +
          '</code> · 解压 ' + ui.escapeHtml(res.extractedFileCount) + ' 个文件</div>';
        ui.toast('success', '源码上传完成', '版本: ' + res.sourceVersion);
        upDz.clear();
        await loadProjectAll();
      } catch (err) {
        ui.updateProgress(progEl, null);
        resEl.innerHTML = '<div class="text-danger">' + ui.escapeHtml(err.message) + '</div>';
        ui.toast('error', '上传失败', err.message);
      } finally {
        btn.disabled = false;
      }
    });

    // Step 2: Build
    document.getElementById('btn-step-build').addEventListener('click', async () => {
      const btn = document.getElementById('btn-step-build');
      const resEl = document.getElementById('bld-result');
      const asyncMode = document.getElementById('bld-async').checked;
      const autoDeploy = document.getElementById('bld-auto-deploy').checked;
      const customBuildArgs = document.getElementById('bld-custom-args').value.trim();

      btn.disabled = true;
      resEl.innerHTML = asyncMode ? '<span class="muted">提交异步构建任务中...</span>' : '<span class="muted">正在同步执行编译打包，请稍候...</span>';

      try {
        const record = await api.triggerBuild(state.projectId, {
          async: asyncMode,
          autoDeploy: autoDeploy,
          customBuildArgs: customBuildArgs || undefined
        });

        if (asyncMode) {
          resEl.innerHTML = '已提交异步构建：<code class="mono">' + ui.escapeHtml(record.buildId) + '</code>';
          ui.toast('info', '已提交异步编译任务', '构建号: ' + record.buildId);
          startAsyncBuildMonitor(record.buildId, autoDeploy);
        } else {
          resEl.innerHTML =
            '<div class="text-success">构建成功！<code class="mono">' + ui.escapeHtml(record.buildId) +
            '</code> (' + ui.fmtDuration(record.durationMillis) + ')</div>';
          ui.toast('success', '编译完成', '构建号: ' + record.buildId + (autoDeploy ? '（已触发自动部署）' : ''));
          await loadProjectAll();
          if (autoDeploy) await loadRuntimeStatus();
        }
      } catch (err) {
        resEl.innerHTML = '<div class="text-danger" style="white-space:pre-wrap;">' + ui.escapeHtml(err.message) + '</div>';
        ui.toast('error', '编译失败', err.message);
        await loadProjectAll();
      } finally {
        btn.disabled = false;
      }
    });

    function startAsyncBuildMonitor(buildId, autoDeploy) {
      clearTimer('asyncBuild');
      const box = document.getElementById('async-build-monitor');
      const titleEl = document.getElementById('async-build-title');
      const metaEl = document.getElementById('async-build-meta');
      const bodyEl = document.getElementById('async-build-log-body');
      box.classList.remove('hidden');
      titleEl.innerHTML = '实时编译追踪 — <code class="mono">' + ui.escapeHtml(buildId) + '</code>';

      async function tick() {
        try {
          const [rec, logLines] = await Promise.all([
            api.getBuild(state.projectId, buildId),
            api.getBuildLog(state.projectId, buildId, 300).catch(() => [])
          ]);
          state.asyncLogLines = Array.isArray(logLines) ? logLines : [];
          metaEl.innerHTML = '状态: ' + ui.statusBadge(rec.status) +
            ' · 命令: ' + ui.escapeHtml(rec.commandExecuted || '准备中') +
            (rec.durationMillis ? ' · 耗时: ' + ui.fmtDuration(rec.durationMillis) : '');
          ui.renderLogLines(bodyEl, state.asyncLogLines);

          if (rec.status === 'SUCCESS' || rec.status === 'FAILED') {
            clearTimer('asyncBuild');
            if (rec.status === 'SUCCESS') {
              ui.toast('success', '异步编译成功: ' + buildId, autoDeploy ? '已自动触发部署（可到“远程状态”核验）' : '产物: ' + (rec.artifactFileName || ''));
            } else {
              ui.toast('error', '异步编译失败: ' + buildId, rec.errorMessage || '请查看下方日志');
            }
            await loadProjectAll();
            if (rec.status === 'SUCCESS' && autoDeploy) {
              setTimeout(loadRuntimeStatus, 1500);
            }
          }
        } catch (err) {
          metaEl.textContent = '轮询失败: ' + err.message;
        }
      }

      tick();
      state.timers.asyncBuild = setInterval(tick, 2000);
    }

    document.getElementById('btn-stop-build-poll').addEventListener('click', () => {
      clearTimer('asyncBuild');
      ui.toast('info', '已停止实时编译日志刷新');
    });

    document.getElementById('btn-copy-async-log').addEventListener('click', () => {
      ui.copyText((state.asyncLogLines || []).join('\n'));
    });

    // Step 3: Deploy / Rollback
    document.getElementById('btn-step-deploy').addEventListener('click', async () => {
      const buildId = document.getElementById('dep-build-id').value.trim();
      const serverId = document.getElementById('dep-server-id').value.trim();
      const customJvmOpts = document.getElementById('dep-custom-jvm').value.trim();
      const customAppArgs = document.getElementById('dep-custom-app').value.trim();

      const ok = await ui.confirmAction({
        title: '确认部署 / 回滚',
        message:
          '项目: ' + state.projectId + '\n' +
          '目标构建号: ' + (buildId || '默认最新成功构建') + '\n' +
          '目标节点: ' + (serverId || '全部配置节点') + '\n\n确认投放产物并在目标节点执行部署？'
      });
      if (!ok) return;

      const btn = document.getElementById('btn-step-deploy');
      const resEl = document.getElementById('dep-result');
      btn.disabled = true;
      resEl.innerHTML = '<span class="muted">' + (state.project.deploymentMode === 'REMOTE_PLUGIN'
        ? '正在发布；候选检查、切流和排空阶段见上方部署记录。'
        : '正在 SFTP 分发产物并 SSH 远程重启，请稍候...') + '</span>';

      try {
        const status = await api.deploy(state.projectId, {
          buildId: buildId || undefined,
          serverId: serverId || undefined,
          customJvmOpts: customJvmOpts || undefined,
          customAppArgs: customAppArgs || undefined
        });
        state.runtimeStatus = status;
        renderRuntimeTable();
        resEl.innerHTML = status.overallStatus === 'STARTING'
          ? '<div class="secondary">更新任务已受理！整体状态: STARTING，请在上方“部署记录与进度”查看最终结果。</div>'
          : '<div class="text-success">部署完成！整体状态: ' + ui.escapeHtml(status.overallStatus) + '</div>';
        ui.toast(status.overallStatus === 'STARTING' ? 'info' : 'success', status.overallStatus === 'STARTING' ? '更新任务已受理，请查看部署记录' : '部署成功', '构建号: ' + (status.deployedBuildId || ''));
        await loadProjectAll();
      } catch (err) {
        resEl.innerHTML = '<div class="text-danger" style="white-space:pre-wrap;">' + ui.escapeHtml(err.message) + '</div>';
        ui.toast('error', '部署失败', err.message);
      } finally {
        btn.disabled = false;
      }
    });

    // ==================== TAB 2: BUILDS & LOGS ====================
    async function loadBuilds() {
      if (!state.projectId) return;
      const list = await api.listBuilds(state.projectId);
      state.builds = Array.isArray(list) ? list : [];
      renderBuildsTable();
      populateDeploySelectors();
    }

    function renderBuildsTable() {
      const tbody = document.getElementById('builds-tbody');
      const list = state.builds;
      document.getElementById('builds-count').textContent = String(list.length);

      if (list.length === 0) {
        tbody.innerHTML = '<tr><td colspan="7" class="muted" style="text-align:center;padding:24px;">暂无构建记录，请在“发布与流水线”页上传并编译源码。</td></tr>';
        return;
      }

      const currentDeployed = state.project ? state.project.currentDeployedBuildId : null;
      tbody.innerHTML = list.map((b) => {
        const isCurrent = b.buildId === currentDeployed;
        return (
          '<tr>' +
          '  <td class="mono">' +
          '    <strong>' + ui.escapeHtml(b.buildId) + '</strong>' +
          (isCurrent ? ' <span class="badge badge-primary">线上当前</span>' : '') +
          '  </td>' +
          '  <td class="mono">' + ui.escapeHtml(b.sourceVersion || '-') + '</td>' +
          '  <td>' + ui.statusBadge(b.status) + '</td>' +
          '  <td>' +
          '    <div class="mono" style="font-size:12px;">' + ui.escapeHtml(b.artifactFileName || '-') + '</div>' +
          '    <div class="muted" style="font-size:11.5px;">' + ui.fmtBytes(b.artifactSizeBytes) + '</div>' +
          '  </td>' +
          '  <td class="mono" style="font-size:12px;">' + ui.fmtDuration(b.durationMillis) +
          (b.exitCode !== null && b.exitCode !== undefined ? ' · exit ' + b.exitCode : '') + '</td>' +
          '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(ui.fmtDate(b.startTime)) + '</td>' +
          '  <td>' +
          '    <div class="toolbar-group">' +
          '      <button type="button" class="btn btn-xs act-view-blog" data-bid="' + ui.escapeHtml(b.buildId) + '">日志</button>' +
          (b.status === 'SUCCESS'
            ? '<button type="button" class="btn btn-xs btn-outline-primary act-rollback" data-bid="' + ui.escapeHtml(b.buildId) + '">部署/回滚</button>'
            : '') +
          '    </div>' +
          '  </td>' +
          '</tr>'
        );
      }).join('');

      tbody.querySelectorAll('.act-view-blog').forEach((btn) => {
        btn.addEventListener('click', () => openBuildLog(btn.dataset.bid));
      });
      tbody.querySelectorAll('.act-rollback').forEach((btn) => {
        btn.addEventListener('click', () => openRollbackModal(btn.dataset.bid));
      });
    }

    async function openBuildLog(buildId) {
      state.selectedBuildId = buildId;
      const card = document.getElementById('build-log-card');
      card.classList.remove('hidden');
      document.getElementById('bl-title-id').textContent = buildId;
      await fetchBuildLog();
      card.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
    }

    async function fetchBuildLog() {
      if (!state.selectedBuildId) return;
      const lines = parseInt(document.getElementById('bl-lines').value, 10) || 200;
      const [detail, logLines] = await Promise.all([
        api.getBuild(state.projectId, state.selectedBuildId),
        api.getBuildLog(state.projectId, state.selectedBuildId, lines)
      ]);
      state.buildLogLines = Array.isArray(logLines) ? logLines : [];
      document.getElementById('bl-detail-meta').innerHTML =
        '状态: ' + ui.statusBadge(detail.status) +
        ' · 执行命令: <code class="tag-code">' + ui.escapeHtml(detail.commandExecuted || '-') + '</code>' +
        (detail.errorMessage ? '<div class="text-danger mt-1" style="white-space:pre-wrap;">错误: ' + ui.escapeHtml(detail.errorMessage) + '</div>' : '');

      ui.renderLogLines(document.getElementById('bl-body'), state.buildLogLines, {
        filter: document.getElementById('bl-filter').value
      });
    }

    document.getElementById('btn-refresh-builds').addEventListener('click', loadBuilds);
    document.getElementById('btn-bl-refresh').addEventListener('click', fetchBuildLog);
    document.getElementById('bl-lines').addEventListener('change', fetchBuildLog);
    document.getElementById('bl-filter').addEventListener('input', () => {
      ui.renderLogLines(document.getElementById('bl-body'), state.buildLogLines, {
        filter: document.getElementById('bl-filter').value,
        scrollToBottom: false
      });
    });
    document.getElementById('bl-wrap').addEventListener('change', (e) => {
      document.getElementById('bl-body').classList.toggle('wrap', e.target.checked);
    });
    document.getElementById('bl-auto').addEventListener('change', (e) => {
      clearTimer('buildLog');
      if (e.target.checked) {
        state.timers.buildLog = setInterval(() => {
          if (state.selectedBuildId) fetchBuildLog().catch(() => {});
        }, 3000);
      }
    });
    document.getElementById('btn-bl-copy').addEventListener('click', () => {
      ui.copyText((state.buildLogLines || []).join('\n'));
    });
    document.getElementById('btn-bl-download').addEventListener('click', () => {
      ui.downloadTextFile(state.projectId + '-' + state.selectedBuildId + '-build.log', (state.buildLogLines || []).join('\n'));
    });

    function openRollbackModal(buildId) {
      const servers = (state.project && state.project.remoteServers) || [];
      ui.openModal({
        title: '部署 / 回滚历史构建 — ' + buildId,
        bodyHtml:
          '<div class="stack-md">' +
          '  <p class="secondary" style="margin:0;">将构建产物 <code class="tag-code">' + ui.escapeHtml(buildId) + '</code> 通过 SFTP 重新上传并 SSH 重启到选定服务器。</p>' +
          '  <div class="form-group">' +
          '    <label class="form-label">目标部署节点</label>' +
          '    <select class="select mono" id="rb-server-id">' +
          '      <option value="">全部节点 (' + servers.length + ' 个)</option>' +
          servers.map((s) => '<option value="' + ui.escapeHtml(s.serverId) + '">' + ui.escapeHtml(s.serverId) + ' (' + ui.escapeHtml(nodeLocation(s)) + ')</option>').join('') +
          '    </select>' +
          '  </div>' +
          '</div>',
        buttons: [
          { label: '取消', className: 'btn', onClick: ui.closeModal },
          {
            label: '确认部署 / 回滚',
            className: 'btn btn-primary',
            onClick: async (_, btn) => {
              const serverId = document.getElementById('rb-server-id').value;
              btn.disabled = true;
              btn.textContent = '部署中...';
              try {
                const status = await api.deploy(state.projectId, {
                  buildId: buildId,
                  serverId: serverId || undefined
                });
                state.runtimeStatus = status;
                ui.closeModal();
                ui.toast(status.overallStatus === 'STARTING' ? 'info' : 'success',
                  status.overallStatus === 'STARTING' ? '更新任务已受理' : '回滚/部署成功',
                  status.overallStatus === 'STARTING' ? ('目标构建: ' + buildId + '，请在部署记录查看进度') : ('当前已部署: ' + buildId));
                await loadProjectAll();
                activateTab('runtime');
                renderRuntimeTable();
              } catch (err) {
                ui.toast('error', '部署失败', err.message);
                btn.disabled = false;
                btn.textContent = '确认部署 / 回滚';
              }
            }
          }
        ]
      });
    }

    // ==================== TAB 3: RUNTIME STATUS & OPS ====================
    async function loadRuntimeStatus() {
      if (!state.projectId) return;
      const btn = document.getElementById('btn-rt-refresh');
      btn.disabled = true;
      btn.textContent = 'SSH 探测中...';
      try {
        const status = await api.getStatus(state.projectId);
        state.runtimeStatus = status;
        renderRuntimeTable();
      } catch (err) {
        ui.toast('error', '探测远程状态失败', err.message);
      } finally {
        btn.disabled = false;
        btn.textContent = '立即 SSH 探测状态';
      }
    }

    function renderRuntimeTable() {
      const st = state.runtimeStatus;
      const tbody = document.getElementById('rt-tbody');
      if (!st) return;

      document.getElementById('pw-runtime-badge').innerHTML = ui.statusBadge(st.overallStatus);
      document.getElementById('rt-checked-at').textContent = '最近检查: ' + ui.fmtDate(st.checkedAt);

      const nodes = st.nodes || [];
      if (nodes.length === 0) {
        tbody.innerHTML = '<tr><td colspan="6" class="muted" style="text-align:center;padding:24px;">无部署节点数据</td></tr>';
        return;
      }

      const historical = Boolean(state.project && state.project.consoleSelfUpdate);
      tbody.innerHTML = nodes.map((n) =>
        '<tr>' +
        '  <td>' +
        '    <div><strong class="mono">' + ui.escapeHtml(n.serverId) + '</strong></div>' +
        '    <div class="mono muted" style="font-size:12px;">' + ui.escapeHtml(nodeLocation(nodeConfig(n.serverId) || n)) + '</div>' +
        '  </td>' +
        '  <td>' + ui.statusBadge(n.status) + '</td>' +
        '  <td class="mono" style="font-size:12px;">' +
        '    <div>PID: ' + (n.pid ? ui.escapeHtml(n.pid) : '-') + '</div>' +
        '    <div class="muted">时长: ' + ui.escapeHtml(n.uptime || '-') + '</div>' +
        (n.entryPort ? '<div class="muted">入口端口: ' + ui.escapeHtml(n.entryPort) + '</div>' : '') +
        '  </td>' +
        '  <td class="mono" style="font-size:12px;">' + ui.escapeHtml(n.deployedBuildId || '-') + '</td>' +
        '  <td style="max-width:400px;">' +
        '    <div style="font-size:12.5px;">' + ui.escapeHtml(n.message || '-') + '</div>' +
        (n.phase ? '<div>' + ui.escapeHtml(deploymentPhases[n.phase] || n.phase) + '</div>' : '') +
        (n.pendingCleanup ? '<div class="text-warning">旧实例待回收，未完成前不能复用其槽位。</div>' : '') +
        (n.deploymentId ? '<div class="mono muted" style="font-size:11px;word-break:break-all;">部署编号: ' + ui.escapeHtml(n.deploymentId) + '</div>' : '') +
        (n.commandLine ? '<div class="mono muted" style="font-size:11px;word-break:break-all;margin-top:3px;">' + ui.escapeHtml(n.commandLine) + '</div>' : '') +
        '  </td>' +
        '  <td>' +
        '    <div class="toolbar-group">' +
        '      <button type="button" class="btn btn-xs act-node-restart" data-sid="' + ui.escapeHtml(n.serverId) + '"' + (historical ? ' disabled' : '') + '>重启</button>' +
        '      <button type="button" class="btn btn-xs btn-outline-danger act-node-stop" data-sid="' + ui.escapeHtml(n.serverId) + '"' + (historical ? ' disabled' : '') + '>停止</button>' +
        '      <button type="button" class="btn btn-xs act-node-logs" data-sid="' + ui.escapeHtml(n.serverId) + '">日志</button>' +
        '    </div>' +
        '  </td>' +
        '</tr>'
      ).join('');

      tbody.querySelectorAll('.act-node-restart').forEach((b) => {
        b.addEventListener('click', () => handleRestart(b.dataset.sid));
      });
      tbody.querySelectorAll('.act-node-stop').forEach((b) => {
        b.addEventListener('click', () => handleStop(b.dataset.sid));
      });
      tbody.querySelectorAll('.act-node-logs').forEach((b) => {
        b.addEventListener('click', () => {
          document.getElementById('rl-server').value = b.dataset.sid;
          activateTab('logs');
          fetchRuntimeLogs();
        });
      });
    }

    async function handleRestart(serverId) {
      const target = serverId ? ('节点 [' + serverId + ']') : '全部节点';
      const ok = await ui.confirmAction({
        title: '确认远程重启',
        message: '确定通过 SSH 重启项目 [' + state.projectId + '] 的 ' + target + ' 吗？'
      });
      if (!ok) return;

      try {
        ui.toast('info', '正在执行远程重启...', target);
        const status = await api.restart(state.projectId, serverId || undefined);
        state.runtimeStatus = status;
        renderRuntimeTable();
        ui.toast(status.overallStatus === 'STARTING' ? 'info' : 'success',
          status.overallStatus === 'STARTING' ? '更新任务已受理' : '远程重启完成',
          target + ' 当前状态: ' + status.overallStatus);
        await loadProjectAll();
      } catch (err) {
        ui.toast('error', '远程重启失败', err.message);
      }
    }

    async function handleStop(serverId) {
      const target = serverId ? ('节点 [' + serverId + ']') : '全部节点';
      const ok = await ui.confirmAction({
        title: '确认远程停止',
        message: '确定通过 SSH 停止项目 [' + state.projectId + '] 的 ' + target + ' 吗？服务将中断直到重新启动。',
        danger: true,
        confirmText: '确认停止'
      });
      if (!ok) return;

      try {
        const status = await api.stop(state.projectId, serverId || undefined);
        state.runtimeStatus = status;
        renderRuntimeTable();
        ui.toast('success', '已停止远程应用', target + ' 当前状态: ' + status.overallStatus);
      } catch (err) {
        ui.toast('error', '停止失败', err.message);
      }
    }

    document.getElementById('btn-pw-quick-probe').addEventListener('click', async () => {
      await loadRuntimeStatus();
      activateTab('runtime');
    });
    document.getElementById('btn-rt-refresh').addEventListener('click', loadRuntimeStatus);
    document.getElementById('btn-rt-restart-all').addEventListener('click', () => handleRestart(''));
    document.getElementById('btn-rt-stop-all').addEventListener('click', () => handleStop(''));
    document.getElementById('rt-auto-poll').addEventListener('change', (e) => {
      clearTimer('runtimePoll');
      if (e.target.checked) {
        state.timers.runtimePoll = setInterval(() => {
          loadRuntimeStatus().catch(() => {});
        }, 10000);
      }
    });

    // ==================== TAB 4: REMOTE LOGS ====================
    function openRuntimeLogFiles(event) {
      const trigger = event.currentTarget;
      const serverId = document.getElementById('rl-server').value;
      if (!serverId) return;

      const content = document.getElementById('rl-files-template').content.cloneNode(true);
      content.querySelector('#rl-files-location').textContent = serverId + ' · logs/';
      const refresh = content.querySelector('#btn-rl-files-refresh');
      const tbody = content.querySelector('#rl-files-tbody');
      const loadFiles = () => loadRuntimeLogFiles(serverId, tbody, refresh);
      refresh.addEventListener('click', loadFiles);
      ui.openModal({
        title: '下载日志',
        large: true,
        bodyNode: content,
        onClose: () => trigger.focus()
      });
      document.getElementById('qd-modal-close').focus();
      loadFiles();
    }

    async function loadRuntimeLogFiles(serverId, tbody, refresh) {
      const showMessage = (message) => {
        tbody.innerHTML = '<tr><td colspan="4" class="muted" style="text-align:center;padding:24px;">' +
          ui.escapeHtml(message) + '</td></tr>';
      };
      refresh.disabled = true;
      showMessage('正在读取日志文件…');
      try {
        const files = await api.listRuntimeLogFiles(state.projectId, serverId);
        if (!files.length) {
          showMessage('logs/ 目录下暂无日志文件');
          return;
        }
        tbody.innerHTML = files.map((file) =>
          '<tr><td class="mono">' + ui.escapeHtml(file.path) + '</td>' +
          '<td>' + ui.fmtBytes(file.sizeBytes) + '</td>' +
          '<td>' + ui.escapeHtml(new Date(file.modifiedAt).toLocaleString()) + '</td>' +
          '<td><button type="button" class="btn btn-xs" aria-label="下载 ' + ui.escapeHtml(file.path) + '">下载</button></td></tr>'
        ).join('');
        tbody.querySelectorAll('button').forEach((button, index) => {
          button.addEventListener('click', () => downloadRuntimeLogFile(button, serverId, files[index].path));
        });
      } catch (err) {
        showMessage('读取日志文件列表失败（' + err.message + '）');
      } finally {
        refresh.disabled = false;
      }
    }

    async function downloadRuntimeLogFile(button, serverId, path) {
      button.disabled = true;
      button.textContent = '下载中…';
      try {
        const file = await api.downloadRuntimeLogFile(state.projectId, serverId, path);
        const url = URL.createObjectURL(file);
        const link = document.createElement('a');
        link.href = url;
        link.download = path.slice(path.lastIndexOf('/') + 1);
        document.body.appendChild(link);
        link.click();
        link.remove();
        setTimeout(() => URL.revokeObjectURL(url), 1000);
      } catch (err) {
        ui.toast('error', '下载日志文件失败', err.message);
      } finally {
        button.disabled = false;
        button.textContent = '下载';
      }
    }

    async function fetchRuntimeLogs() {
      if (!state.projectId) return;
      const serverId = document.getElementById('rl-server').value;
      const lines = parseInt(document.getElementById('rl-lines').value, 10) || 200;
      const btn = document.getElementById('btn-rl-fetch');
      btn.disabled = true;

      try {
        const list = await api.tailRuntimeLogs(state.projectId, serverId || undefined, lines);
        state.runtimeLogLines = Array.isArray(list) ? list : [];
        ui.renderLogLines(document.getElementById('rl-body'), state.runtimeLogLines, {
          filter: document.getElementById('rl-filter').value
        });
        document.getElementById('rl-updated-at').textContent = '更新于 ' + new Date().toLocaleTimeString();
      } catch (err) {
        document.getElementById('rl-body').innerHTML =
          '<div class="log-line is-error"><span class="log-text">拉取日志失败: ' + ui.escapeHtml(err.message) + '</span></div>';
        ui.toast('error', '拉取远程日志失败', err.message);
      } finally {
        btn.disabled = false;
      }
    }

    document.getElementById('btn-rl-fetch').addEventListener('click', fetchRuntimeLogs);
    document.getElementById('btn-rl-download-files').addEventListener('click', openRuntimeLogFiles);
    document.getElementById('rl-server').addEventListener('change', fetchRuntimeLogs);
    document.getElementById('rl-lines').addEventListener('change', fetchRuntimeLogs);
    document.getElementById('rl-filter').addEventListener('input', () => {
      ui.renderLogLines(document.getElementById('rl-body'), state.runtimeLogLines, {
        filter: document.getElementById('rl-filter').value,
        scrollToBottom: false
      });
    });
    document.getElementById('rl-wrap').addEventListener('change', (e) => {
      document.getElementById('rl-body').classList.toggle('wrap', e.target.checked);
    });
    document.getElementById('rl-auto').addEventListener('change', (e) => {
      clearTimer('runtimeLog');
      if (e.target.checked) {
        const sec = api.getPrefs().pollSec || 5;
        state.timers.runtimeLog = setInterval(() => {
          fetchRuntimeLogs().catch(() => {});
        }, sec * 1000);
      }
    });
    document.getElementById('btn-rl-copy').addEventListener('click', () => {
      ui.copyText((state.runtimeLogLines || []).join('\n'));
    });
    document.getElementById('btn-rl-download').addEventListener('click', () => {
      const srv = document.getElementById('rl-server').value || 'node';
      ui.downloadTextFile(state.projectId + '-' + srv + '-runtime.log', (state.runtimeLogLines || []).join('\n'));
    });

    // ==================== TAB 5: SHELL EXECUTION ====================
    function updateShellWorkdirPlaceholder() {
      const target = document.getElementById('sh-target').value;
      const input = document.getElementById('sh-workdir');
      if (!target || target === '__BUILD_HOST__') {
        input.placeholder = '留空默认 workspaces/' + (state.projectId || '{projectId}') + '/src';
      } else {
        const srv = nodeConfig(target);
        input.placeholder = srv && srv.remoteDeployDir
          ? ('留空默认 ' + srv.remoteDeployDir)
          : '留空默认节点部署目录';
      }
    }

    function recordShellHistory(command) {
      state.shellHistory = [command, ...state.shellHistory.filter((item) => item !== command)].slice(0, 20);
      const sel = document.getElementById('sh-history');
      sel.innerHTML = '<option value="">-- 最近执行的命令 --</option>';
      state.shellHistory.forEach((cmd, idx) => {
        const opt = document.createElement('option');
        opt.value = String(idx);
        const firstLine = cmd.split(/\r?\n/)[0];
        opt.textContent = firstLine.length > 60 ? firstLine.slice(0, 60) + '…' : firstLine;
        sel.appendChild(opt);
      });
    }

    function renderShellResult(res) {
      const metaEl = document.getElementById('sh-meta');
      const bodyEl = document.getElementById('sh-body');
      const ok = res.exitCode === 0;
      const badge = '<span class="badge ' + (ok ? 'badge-success' : 'badge-danger') + '"><span class="badge-dot"></span>EXIT ' + res.exitCode + '</span>';
      metaEl.innerHTML =
        badge +
        '<span class="tag-code">' + ui.escapeHtml(res.targetDescription || res.targetType) + '</span>' +
        '<span class="tag-code">' + ui.escapeHtml(res.workingDir || '-') + '</span>' +
        '<span class="muted" style="font-size:12px;">耗时 ' + ui.escapeHtml(ui.fmtDuration(res.durationMillis)) + '</span>' +
        (res.truncated ? '<span class="badge badge-warning">输出已截断（仅显示末尾 512 KB）</span>' : '');

      const sections = [];
      const plainSections = [];
      if (res.stdout) {
        sections.push('<pre style="margin:0;white-space:inherit;font:inherit;">' + ui.escapeHtml(res.stdout) + '</pre>');
        plainSections.push(res.stdout);
      }
      if (res.stderr) {
        sections.push('<pre class="log-line is-error" style="margin:8px 0 0;white-space:inherit;font:inherit;"><span class="log-text">[stderr]\n' + ui.escapeHtml(res.stderr) + '</span></pre>');
        plainSections.push('[stderr]\n' + res.stderr);
      }
      if (sections.length === 0) {
        sections.push('<div class="muted">（命令执行完成，无标准输出）</div>');
      }
      bodyEl.innerHTML = sections.join('');
      bodyEl.scrollTop = bodyEl.scrollHeight;
      state.lastShellOutput = plainSections.join('\n');
    }

    async function runShellCommand() {
      if (!state.projectId || state.shellRunning) return;
      const cmdEl = document.getElementById('sh-command');
      const command = cmdEl.value;
      if (!command || !command.trim()) {
        ui.toast('warning', '请输入要执行的 Shell 命令');
        cmdEl.focus();
        return;
      }

      const target = document.getElementById('sh-target').value;
      const workingDir = document.getElementById('sh-workdir').value.trim();
      const timeoutSeconds = parseInt(document.getElementById('sh-timeout').value, 10) || 120;
      const runBtn = document.getElementById('btn-sh-run');

      state.shellRunning = true;
      runBtn.disabled = true;
      runBtn.textContent = '执行中…';
      document.getElementById('sh-meta').innerHTML = '<span class="spinner"></span><span class="muted" style="font-size:12px;">正在执行命令…</span>';

      try {
        const res = await api.executeShell(state.projectId, {
          targetType: target === '__BUILD_HOST__' ? 'BUILD_HOST' : 'NODE',
          serverId: target === '__BUILD_HOST__' ? null : target,
          workingDir: workingDir || null,
          command,
          timeoutSeconds
        });
        recordShellHistory(command);
        renderShellResult(res);
        if (res.exitCode !== 0) {
          ui.toast('warning', '命令退出码 ' + res.exitCode, '请在下方终端区域查看详细输出。');
        }
      } catch (err) {
        document.getElementById('sh-meta').innerHTML = '<span class="badge badge-danger">执行异常</span>';
        document.getElementById('sh-body').innerHTML =
          '<div class="log-line is-error"><span class="log-text">执行失败: ' + ui.escapeHtml(err.message) + '</span></div>';
        state.lastShellOutput = '执行失败: ' + err.message;
        ui.toast('error', 'Shell 执行失败', err.message);
      } finally {
        state.shellRunning = false;
        runBtn.disabled = false;
        runBtn.textContent = '执行命令';
      }
    }

    document.getElementById('sh-target').addEventListener('change', updateShellWorkdirPlaceholder);
    document.querySelectorAll('[data-sh-tpl]').forEach((btn) => {
      btn.addEventListener('click', () => {
        const tpl = btn.dataset.shTpl;
        const cmdEl = document.getElementById('sh-command');
        const sub = state.project && state.project.subModulePath ? state.project.subModulePath.trim() : '';
        const templates = {
          ls: 'pwd && ls -la',
          env: 'java -version && mvn -version',
          ps: 'ps -ef | grep java | grep -v grep',
          mvn: sub
            ? ('mvn -pl ' + sub + ' -am clean package -DskipTests')
            : 'mvn clean package -DskipTests'
        };
        cmdEl.value = templates[tpl] || '';
        cmdEl.focus();
      });
    });
    document.getElementById('sh-history').addEventListener('change', (e) => {
      const idx = e.target.value;
      if (idx !== '' && state.shellHistory[Number(idx)] !== undefined) {
        const cmdEl = document.getElementById('sh-command');
        cmdEl.value = state.shellHistory[Number(idx)];
        cmdEl.focus();
      }
    });
    document.getElementById('btn-sh-run').addEventListener('click', runShellCommand);
    document.getElementById('sh-command').addEventListener('keydown', (e) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') {
        e.preventDefault();
        runShellCommand();
      }
    });
    document.getElementById('sh-wrap').addEventListener('change', (e) => {
      document.getElementById('sh-body').classList.toggle('wrap', e.target.checked);
    });
    document.getElementById('btn-sh-clear').addEventListener('click', () => {
      state.lastShellOutput = '';
      document.getElementById('sh-meta').innerHTML = '<span class="muted" style="font-size:12px;">已清空</span>';
      document.getElementById('sh-body').innerHTML = '<div class="muted">输出已清空。</div>';
    });
    document.getElementById('btn-sh-copy').addEventListener('click', () => {
      ui.copyText(state.lastShellOutput || '');
    });
    document.getElementById('btn-sh-download').addEventListener('click', () => {
      ui.downloadTextFile((state.projectId || 'project') + '-shell.log', state.lastShellOutput || '');
    });

    document.getElementById('btn-pw-refresh').addEventListener('click', async () => {
      await loadProjectAll();
      ui.toast('success', '项目数据已刷新');
    });

    bootstrap();
  });
})(window);
