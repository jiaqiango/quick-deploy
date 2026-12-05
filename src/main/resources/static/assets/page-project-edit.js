(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('project-edit');

    const editId = ui.getParam('id').trim();
    const isEditMode = Boolean(editId);

    const form = document.getElementById('project-form');
    const existingSelect = document.getElementById('pe-existing-select');
    const serversListEl = document.getElementById('servers-list');
    const buildToolEl = document.getElementById('f-buildTool');
    const deploymentModeEl = document.getElementById('f-deploymentMode');
    const consoleSelfUpdateEl = document.getElementById('f-consoleSelfUpdate');
    const readinessPathEl = document.getElementById('f-readinessPath');
    const projectIdEl = document.getElementById('f-projectId');
    const bannerEl = document.getElementById('pe-banner');

    let serverRows = [];

    if (isEditMode) {
      document.getElementById('pe-crumb').textContent = '编辑: ' + editId;
      document.getElementById('pe-title').textContent = '编辑项目配置 — ' + editId;
      projectIdEl.readOnly = true;
      document.getElementById('pe-presets-bar').classList.add('hidden');
    }

    function createEmptyServer(idx) {
      return {
        serverId: 'node-' + idx,
        nodeType: 'SSH',
        host: '',
        port: 22,
        username: 'root',
        authType: 'PASSWORD',
        password: '',
        privateKeyPath: '',
        privateKeyPassphrase: '',
        remoteDeployDir: '',
        remoteJavaBin: 'java',
        entryPort: 8080,
        pluginJavaBin: 'java',
        trustedProxyAddresses: [],
        customRestartCommand: '',
        customStopCommand: ''
      };
    }

    function updateToolVisibility() {
      const tool = buildToolEl.value;
      const isStatic = tool === 'STATIC';
      const isMaven = tool === 'MAVEN';
      const isPlugin = deploymentModeEl.value === 'REMOTE_PLUGIN';
      const isSelfUpdate = consoleSelfUpdateEl.checked;

      document.getElementById('sec-build-opts').classList.toggle('hidden', isStatic);
      document.getElementById('sec-runtime-opts').classList.toggle('hidden', isStatic);
      document.getElementById('grp-mavenSettings').classList.toggle('hidden', !isMaven);
      document.getElementById('grp-healthCheckUrl').classList.toggle('hidden', isPlugin);
      document.getElementById('grp-readinessPath').classList.toggle('hidden', !isPlugin);
      if (isSelfUpdate) {
        readinessPathEl.value = '/internal/self-update/ready';
      }
      readinessPathEl.readOnly = isSelfUpdate;
      document.getElementById('deployment-mode-hint').textContent = isPlugin
        ? '目标机安装一个 Java 17 常驻插件；发布时自动检查候选版本、切换入口并等待旧请求完成。首次接入需调整访问入口。'
        : '按原有方式停止旧进程后再启动新进程，保留自定义启停命令。';

      const hintSub = document.getElementById('hint-subModulePath');
      hintSub.textContent = isStatic
        ? '若压缩包内需取特定子目录（如 dist），可在此填写相对子路径；常规情况留空即可。'
        : (isMaven ? '多模块工程填目标子模块路径（如 policy-admin），自动追加 -pl xxx -am。' : '多模块工程子项目目录（可选）。');

      // Update default buildArgs if untouched
      const buildArgsEl = document.getElementById('f-buildArgs');
      const v = buildArgsEl.value.trim();
      if (isMaven && (!v || v === 'clean build -x test')) {
        buildArgsEl.value = 'clean package -DskipTests';
      } else if (tool === 'GRADLE' && (!v || v === 'clean package -DskipTests')) {
        buildArgsEl.value = 'clean build -x test';
      }

      renderServers();
    }

    buildToolEl.addEventListener('change', () => {
      syncAllServersFromDom();
      updateToolVisibility();
    });
    deploymentModeEl.addEventListener('change', () => {
      syncAllServersFromDom();
      const pathEl = readinessPathEl;
      if (!pathEl.value && deploymentModeEl.value === 'REMOTE_PLUGIN') {
        try {
          const url = new URL(document.getElementById('f-healthCheckUrl').value);
          pathEl.value = url.pathname + url.search;
        } catch (_) { /* The user supplies an actual readiness endpoint. */ }
      }
      updateToolVisibility();
    });
    consoleSelfUpdateEl.addEventListener('change', () => {
      syncAllServersFromDom();
      if (consoleSelfUpdateEl.checked) {
        deploymentModeEl.value = 'REMOTE_PLUGIN';
        readinessPathEl.value = '/internal/self-update/ready';
      }
      updateToolVisibility();
    });

    function syncServerFromDom(idx) {
      const block = serversListEl.querySelector('.server-block[data-idx="' + idx + '"]');
      if (!block || !serverRows[idx]) return;
      const get = (cls) => {
        const el = block.querySelector('.' + cls);
        return el ? el.value : '';
      };
      serverRows[idx] = {
        serverId: get('s-serverId').trim(),
        nodeType: get('s-nodeType') || 'SSH',
        host: get('s-host').trim(),
        port: parseInt(get('s-port'), 10) || 22,
        username: get('s-username').trim(),
        authType: get('s-authType') || 'PASSWORD',
        password: get('s-password'),
        privateKeyPath: get('s-privateKeyPath').trim(),
        privateKeyPassphrase: get('s-privateKeyPassphrase'),
        remoteDeployDir: get('s-remoteDeployDir').trim(),
        remoteJavaBin: get('s-remoteJavaBin').trim() || 'java',
        entryPort: Number(get('s-entryPort')) || 0,
        pluginJavaBin: get('s-pluginJavaBin').trim() || 'java',
        trustedProxyAddresses: get('s-trustedProxyAddresses').split(',').map((value) => value.trim()).filter(Boolean),
        customRestartCommand: get('s-customRestartCommand').trim(),
        customStopCommand: get('s-customStopCommand').trim()
      };
    }

    function syncAllServersFromDom() {
      serverRows.forEach((_, idx) => syncServerFromDom(idx));
    }

    function renderServers() {
      const isStatic = buildToolEl.value === 'STATIC';
      const isPlugin = deploymentModeEl.value === 'REMOTE_PLUGIN';
      document.getElementById('server-count-label').textContent = String(serverRows.length);

      serversListEl.innerHTML = serverRows.map((s, idx) => {
        const isKey = s.authType === 'PRIVATE_KEY';
        const isLocal = s.nodeType === 'LOCAL';
        const sshOnly = isLocal ? ' hidden' : '';
        const star = isLocal ? '' : ' <span class="required">*</span>';
        return (
          '<div class="server-block" data-idx="' + idx + '">' +
          '  <div class="server-block-head">' +
          '    <strong>节点 #' + (idx + 1) + ' <span class="mono muted">' + ui.escapeHtml(s.serverId || '') + '</span>' +
          (isLocal ? ' <span class="badge badge-info">本地节点</span>' : '') + '</strong>' +
          '    <div class="toolbar-group">' +
          '      <button type="button" class="btn btn-xs act-dup-server" data-idx="' + idx + '">复制节点</button>' +
          (serverRows.length > 1
            ? '<button type="button" class="btn btn-xs btn-outline-danger act-del-server" data-idx="' + idx + '">删除</button>'
            : '') +
          '    </div>' +
          '  </div>' +
          '  <div class="form-grid-3">' +
          '    <div class="form-group">' +
          '      <label class="form-label">节点标识 (serverId)</label>' +
          '      <input type="text" class="input mono s-serverId" value="' + ui.escapeHtml(s.serverId || '') + '" placeholder="node-' + (idx + 1) + '">' +
          '    </div>' +
          '    <div class="form-group">' +
          '      <label class="form-label">部署位置 (nodeType)</label>' +
          '      <select class="select s-nodeType" data-idx="' + idx + '">' +
          '        <option value="SSH"' + (!isLocal ? ' selected' : '') + '>SSH（远程服务器）</option>' +
          '        <option value="LOCAL"' + (isLocal ? ' selected' : '') + '>LOCAL（本机节点）</option>' +
          '      </select>' +
          '    </div>' +
          '    <div class="form-group' + sshOnly + '">' +
          '      <label class="form-label">服务器主机/IP (host)' + star + '</label>' +
          '      <input type="text" class="input mono s-host" value="' + ui.escapeHtml(s.host || '') + '" placeholder="192.168.10.21">' +
          '    </div>' +
          '    <div class="form-group' + sshOnly + '">' +
          '      <label class="form-label">SSH 端口 (port)</label>' +
          '      <input type="number" class="input mono s-port" value="' + ui.escapeHtml(s.port || 22) + '" min="1" max="65535">' +
          '    </div>' +
          '    <div class="form-group' + sshOnly + '">' +
          '      <label class="form-label">SSH 用户名 (username)' + star + '</label>' +
          '      <input type="text" class="input mono s-username" value="' + ui.escapeHtml(s.username || 'root') + '">' +
          '    </div>' +
          '    <div class="form-group' + sshOnly + '">' +
          '      <label class="form-label">认证方式 (authType)</label>' +
          '      <select class="select s-authType" data-idx="' + idx + '">' +
          '        <option value="PASSWORD"' + (!isKey ? ' selected' : '') + '>PASSWORD（密码认证）</option>' +
          '        <option value="PRIVATE_KEY"' + (isKey ? ' selected' : '') + '>PRIVATE_KEY（编译机私钥）</option>' +
          '      </select>' +
          '    </div>' +
          '    <div class="form-group' + (isKey && !isLocal ? '' : ' hidden') + ' grp-pw">' +
          '      <label class="form-label">SSH 密码 (password) <span class="required">*</span></label>' +
          '      <div class="input-group">' +
          '        <input type="password" class="input mono s-password" value="' + ui.escapeHtml(s.password || '') + '" placeholder="输入 SSH 密码">' +
          '        <button type="button" class="btn btn-xs toggle-pw">显示</button>' +
          '      </div>' +
          '    </div>' +
          '    <div class="form-group' + (!isKey || isLocal ? ' hidden' : '') + ' grp-key">' +
          '      <label class="form-label">私钥路径 (privateKeyPath) <span class="required">*</span></label>' +
          '      <input type="text" class="input mono s-privateKeyPath" value="' + ui.escapeHtml(s.privateKeyPath || '') + '" placeholder="/root/.ssh/id_rsa">' +
          '    </div>' +
          '    <div class="form-group' + (!isKey || isLocal ? ' hidden' : '') + ' grp-key">' +
          '      <label class="form-label">私钥口令 (passphrase，可选)</label>' +
          '      <input type="password" class="input mono s-privateKeyPassphrase" value="' + ui.escapeHtml(s.privateKeyPassphrase || '') + '">' +
          '    </div>' +
          (isLocal
            ? '    <div class="form-group" style="grid-column:span 3;">' +
              '      <span class="form-hint">本机节点：直接在 Quick-Deploy 服务所在机器上部署，无需 SSH 账号密码；目录结构与远程一致（releases / run / logs），依赖 bash。</span>' +
              '    </div>'
            : '') +
          '    <div class="form-group" style="grid-column:span 2;">' +
          '      <label class="form-label">' + (isLocal ? '本地部署目录' : '远程部署目录') + ' (remoteDeployDir) <span class="required">*</span></label>' +
          '      <input type="text" class="input mono s-remoteDeployDir" value="' + ui.escapeHtml(s.remoteDeployDir || '') + '" placeholder="' + (isStatic ? '/usr/share/nginx/html/demo-web' : '/opt/apps/order-service') + '" required>' +
          '    </div>' +
          '    <div class="form-group' + (isStatic ? ' hidden' : '') + '">' +
          '      <label class="form-label">' + (isLocal ? '本地 Java 路径' : '远程 Java 路径') + ' (remoteJavaBin)</label>' +
          '      <input type="text" class="input mono s-remoteJavaBin" value="' + ui.escapeHtml(s.remoteJavaBin || 'java') + '" placeholder="java 或 /usr/local/jdk17/bin/java">' +
          '    </div>' +
          '    <div class="form-group' + (isPlugin ? '' : ' hidden') + '">' +
          '      <label class="form-label">固定访问端口 (entryPort) <span class="required">*</span></label>' +
          '      <input type="number" class="input mono s-entryPort" value="' + ui.escapeHtml(s.entryPort || '') + '" min="1024" max="65535" placeholder="例如 8080">' +
          '      <span class="form-hint">由插件监听；业务内部端口自动分配。需确保端口可用。</span>' +
          '    </div>' +
          '    <div class="form-group' + (isPlugin ? '' : ' hidden') + '" style="grid-column:span 2;">' +
          '      <label class="form-label">插件 Java 17+ 路径 (pluginJavaBin)</label>' +
          '      <input type="text" class="input mono s-pluginJavaBin" value="' + ui.escapeHtml(s.pluginJavaBin || 'java') + '" placeholder="java 或 /usr/local/jdk17/bin/java">' +
          '      <span class="form-hint">前端静态项目也需要 Java 运行常驻插件。</span>' +
          '    </div>' +
          '    <div class="form-group' + (isPlugin ? '' : ' hidden') + '" style="grid-column:span 3;">' +
          '      <label class="form-label">可信 HTTPS 网关 IP（可选，逗号分隔）</label>' +
          '      <input type="text" class="input mono s-trustedProxyAddresses" value="' + ui.escapeHtml((s.trustedProxyAddresses || []).join(', ')) + '" placeholder="例如 192.168.10.10, 192.168.10.11">' +
          '      <span class="form-hint">使用已有 HTTPS 网关时填写其实际连接来源 IP，以保留 HTTPS 协议和主机信息；直接使用 HTTP 时留空。</span>' +
          '    </div>' +
          '    <div class="form-group' + (isPlugin ? ' hidden' : '') + '" style="grid-column:span 2;">' +
          '      <label class="form-label">自定义重启/重载命令 (customRestartCommand，可选)</label>' +
          '      <input type="text" class="input mono s-customRestartCommand" value="' + ui.escapeHtml(s.customRestartCommand || '') + '" placeholder="' + (isStatic ? '留空仅替换静态文件，或填 nginx -s reload' : '留空启用默认 PID 托管启停，或填 systemctl restart xxx') + '">' +
          '    </div>' +
          '    <div class="form-group' + (isStatic || isPlugin ? ' hidden' : '') + '">' +
          '      <label class="form-label">自定义停止命令 (customStopCommand，可选)</label>' +
          '      <input type="text" class="input mono s-customStopCommand" value="' + ui.escapeHtml(s.customStopCommand || '') + '" placeholder="留空按 app.pid 优雅停机">' +
          '    </div>' +
          '  </div>' +
          '</div>'
        );
      }).join('');

      serversListEl.querySelectorAll('.s-nodeType').forEach((sel) => {
        sel.addEventListener('change', (e) => {
          syncAllServersFromDom();
          renderServers();
        });
      });
      serversListEl.querySelectorAll('.s-authType').forEach((sel) => {
        sel.addEventListener('change', (e) => {
          syncAllServersFromDom();
          renderServers();
        });
      });
      serversListEl.querySelectorAll('.toggle-pw').forEach((btn) => {
        btn.addEventListener('click', () => {
          const inp = btn.parentElement.querySelector('input');
          const show = inp.type === 'password';
          inp.type = show ? 'text' : 'password';
          btn.textContent = show ? '隐藏' : '显示';
        });
      });
      serversListEl.querySelectorAll('.act-del-server').forEach((btn) => {
        btn.addEventListener('click', () => {
          syncAllServersFromDom();
          serverRows.splice(Number(btn.dataset.idx), 1);
          renderServers();
        });
      });
      serversListEl.querySelectorAll('.act-dup-server').forEach((btn) => {
        btn.addEventListener('click', () => {
          syncAllServersFromDom();
          const idx = Number(btn.dataset.idx);
          const clone = Object.assign({}, serverRows[idx], {
            serverId: 'node-' + (serverRows.length + 1)
          });
          serverRows.push(clone);
          renderServers();
        });
      });
    }

    document.getElementById('btn-add-server').addEventListener('click', () => {
      syncAllServersFromDom();
      serverRows.push(createEmptyServer(serverRows.length + 1));
      renderServers();
    });

    function populateForm(data) {
      if (!isEditMode && data.projectId !== undefined) {
        projectIdEl.value = data.projectId || '';
      } else if (isEditMode) {
        projectIdEl.value = data.projectId || editId;
      }
      document.getElementById('f-name').value = data.name || '';
      buildToolEl.value = data.buildTool || 'MAVEN';
      deploymentModeEl.value = data.deploymentMode || 'RESTART';
      document.getElementById('f-buildArgs').value = data.buildArgs !== undefined ? (data.buildArgs || '') : 'clean package -DskipTests';
      document.getElementById('f-offlineBuild').checked = Boolean(data.offlineBuild);
      document.getElementById('f-mavenSettingsPath').value = data.mavenSettingsPath || '';
      document.getElementById('f-jdkHome').value = data.jdkHome || '';
      document.getElementById('f-subModulePath').value = data.subModulePath || '';
      document.getElementById('f-artifactRelPath').value = data.artifactRelPath || '';
      document.getElementById('f-jvmOpts').value = data.jvmOpts !== undefined ? (data.jvmOpts || '') : '-Xms256m -Xmx512m';
      document.getElementById('f-appArgs').value = data.appArgs || '';
      document.getElementById('f-healthCheckUrl').value = data.healthCheckUrl || '';
      document.getElementById('f-consoleSelfUpdate').checked = Boolean(data.consoleSelfUpdate);
      document.getElementById('f-readinessPath').value = data.readinessPath || '';

      serverRows = Array.isArray(data.remoteServers) && data.remoteServers.length > 0
        ? data.remoteServers.map((s, idx) => Object.assign(createEmptyServer(idx + 1), s))
        : [createEmptyServer(1)];

      updateToolVisibility();
    }

    function collectPayload() {
      syncAllServersFromDom();
      const tool = buildToolEl.value;
      return {
        projectId: projectIdEl.value.trim(),
        name: document.getElementById('f-name').value.trim(),
        buildTool: tool,
        consoleSelfUpdate: document.getElementById('f-consoleSelfUpdate').checked,
        deploymentMode: deploymentModeEl.value,
        readinessPath: document.getElementById('f-consoleSelfUpdate').checked ? '/internal/self-update/ready' : document.getElementById('f-readinessPath').value.trim(),
        buildArgs: tool === 'STATIC' ? '' : document.getElementById('f-buildArgs').value.trim(),
        offlineBuild: document.getElementById('f-offlineBuild').checked,
        mavenSettingsPath: document.getElementById('f-mavenSettingsPath').value.trim(),
        jdkHome: document.getElementById('f-jdkHome').value.trim(),
        subModulePath: document.getElementById('f-subModulePath').value.trim(),
        artifactRelPath: document.getElementById('f-artifactRelPath').value.trim(),
        jvmOpts: tool === 'STATIC' ? '' : document.getElementById('f-jvmOpts').value.trim(),
        appArgs: tool === 'STATIC' ? '' : document.getElementById('f-appArgs').value.trim(),
        healthCheckUrl: document.getElementById('f-healthCheckUrl').value.trim(),
        remoteServers: serverRows.map((s, idx) => ({
          serverId: s.serverId || ('node-' + (idx + 1)),
          nodeType: s.nodeType === 'LOCAL' ? 'LOCAL' : 'SSH',
          host: s.host,
          port: s.port || 22,
          username: s.username || 'root',
          authType: s.authType || 'PASSWORD',
          password: s.password || '',
          privateKeyPath: s.privateKeyPath || '',
          privateKeyPassphrase: s.privateKeyPassphrase || '',
          remoteDeployDir: s.remoteDeployDir,
          remoteJavaBin: s.remoteJavaBin || 'java',
          entryPort: s.entryPort || 0,
          pluginJavaBin: s.pluginJavaBin || 'java',
          trustedProxyAddresses: s.trustedProxyAddresses || [],
          customRestartCommand: deploymentModeEl.value === 'REMOTE_PLUGIN' ? '' : (s.customRestartCommand || ''),
          customStopCommand: deploymentModeEl.value === 'REMOTE_PLUGIN' ? '' : (s.customStopCommand || '')
        }))
      };
    }

    function validatePayload(payload) {
      if (!/^[a-zA-Z0-9_-]{2,64}$/.test(payload.projectId)) {
        return 'projectId 须为 2-64 位字母、数字、下划线(_)或短横线(-)';
      }
      if (!payload.name) {
        return '请填写项目名称 (name)';
      }
      if (!payload.remoteServers || payload.remoteServers.length === 0) {
        return '至少配置一个部署目标节点';
      }
      if (payload.consoleSelfUpdate) {
        if (payload.deploymentMode !== 'REMOTE_PLUGIN') {
          return '控制台自身不停机更新必须使用远程插件模式 (REMOTE_PLUGIN)';
        }
        if (payload.buildTool === 'STATIC') {
          return '控制台自身不停机更新仅支持 Java 构建 (MAVEN / GRADLE)';
        }
        if (payload.remoteServers.length !== 1 || payload.remoteServers[0].nodeType !== 'LOCAL') {
          return '控制台自身不停机更新只能配置一个 LOCAL 本机节点';
        }
      }
      if (payload.deploymentMode === 'REMOTE_PLUGIN' && payload.buildTool !== 'STATIC'
          && (!payload.readinessPath.startsWith('/') || payload.readinessPath.startsWith('//'))) {
        return '插件发布需要填写以 / 开头的就绪检查路径，例如 /actuator/health/readiness';
      }
      for (let i = 0; i < payload.remoteServers.length; i++) {
        const s = payload.remoteServers[i];
        const tag = s.serverId || ('节点 #' + (i + 1));
        if (!s.remoteDeployDir) return '节点 [' + tag + '] 的 remoteDeployDir 不能为空';
        if (payload.deploymentMode === 'REMOTE_PLUGIN' && (!Number.isInteger(s.entryPort) || s.entryPort < 1024 || s.entryPort > 65535)) {
          return '节点 [' + tag + '] 的固定访问端口必须为 1024–65535';
        }
        if (s.nodeType === 'LOCAL') {
          if (!s.remoteDeployDir.startsWith('/')) {
            return '本地节点 [' + tag + '] 的部署目录必须是本机绝对路径（以 / 开头）';
          }
          continue;
        }
        if (!s.host) return '节点 [' + tag + '] 的 host 不能为空';
        if (!s.username) return '节点 [' + tag + '] 的 SSH username 不能为空';
        if (s.authType === 'PRIVATE_KEY' && !s.privateKeyPath) {
          return '节点 [' + tag + '] 选择 PRIVATE_KEY 时必须填写 privateKeyPath';
        }
        if (s.authType === 'PASSWORD' && !s.password) {
          return '节点 [' + tag + '] 选择 PASSWORD 时必须填写 password';
        }
      }
      return null;
    }

    // Presets
    const PRESETS = {
      'maven-single': {
        deploymentMode: 'REMOTE_PLUGIN',
        readinessPath: '/actuator/health/readiness',
        projectId: 'order-service',
        name: '订单核心服务',
        buildTool: 'MAVEN',
        buildArgs: 'clean package -DskipTests',
        offlineBuild: false,
        subModulePath: '',
        jvmOpts: '-Xms512m -Xmx1024m -XX:+UseG1GC',
        appArgs: '--spring.profiles.active=prod --server.port=8081',
        remoteServers: [{
          serverId: 'node-1', host: '192.168.10.21', port: 22, username: 'appuser',
          authType: 'PASSWORD', password: '', remoteDeployDir: '/opt/apps/order-service', remoteJavaBin: 'java'
        }]
      },
      'maven-multi': {
        deploymentMode: 'REMOTE_PLUGIN',
        readinessPath: '/actuator/health/readiness',
        projectId: 'policy-admin',
        name: '保单中心-运营管理后台服务',
        buildTool: 'MAVEN',
        buildArgs: 'clean package -DskipTests',
        offlineBuild: false,
        mavenSettingsPath: '/opt/maven/conf/settings-intranet.xml',
        jdkHome: '/usr/local/jdk17',
        subModulePath: 'policy-admin',
        jvmOpts: '-Xms512m -Xmx1024m -XX:+UseG1GC',
        appArgs: '--spring.profiles.active=sit',
        remoteServers: [{
          serverId: 'node-1', host: '192.168.10.21', port: 22, username: 'appuser',
          authType: 'PASSWORD', password: '', remoteDeployDir: '/opt/apps/policy-admin', remoteJavaBin: '/usr/local/jdk17/bin/java'
        }]
      },
      'gradle': {
        deploymentMode: 'REMOTE_PLUGIN',
        readinessPath: '/actuator/health/readiness',
        projectId: 'billing-worker',
        name: '计费批处理服务',
        buildTool: 'GRADLE',
        buildArgs: 'clean build -x test',
        offlineBuild: false,
        subModulePath: '',
        jvmOpts: '-Xms512m -Xmx1024m',
        appArgs: '--spring.profiles.active=prod',
        remoteServers: [{
          serverId: 'node-1', host: '192.168.10.22', port: 22, username: 'appuser',
          authType: 'PASSWORD', password: '', remoteDeployDir: '/opt/apps/billing-worker', remoteJavaBin: 'java'
        }]
      },
      'static': {
        deploymentMode: 'REMOTE_PLUGIN',
        projectId: 'demo-web',
        name: '前端管理后台静态站点',
        buildTool: 'STATIC',
        buildArgs: '',
        subModulePath: '',
        jvmOpts: '',
        appArgs: '',
        remoteServers: [{
          serverId: 'web-node-1', host: '192.168.10.21', port: 22, username: 'root',
          authType: 'PASSWORD', password: '', remoteDeployDir: '/usr/share/nginx/html/demo-web', customRestartCommand: ''
        }]
      }
    };

    document.querySelectorAll('.preset-btn').forEach((btn) => {
      btn.addEventListener('click', () => {
        const preset = PRESETS[btn.dataset.preset];
        if (preset) {
          populateForm(preset);
          ui.toast('info', '已应用模板: ' + btn.textContent, '请根据实际环境修改主机 IP 与认证信息');
        }
      });
    });

    // JSON Import/Export
    document.getElementById('btn-json-io').addEventListener('click', () => {
      const current = collectPayload();
      ui.openModal({
        title: '导入 / 导出项目 JSON 配置',
        large: true,
        bodyHtml:
          '<div class="stack-md">' +
          '  <p class="secondary" style="margin:0;">您可以复制下方 JSON 备份，或粘贴已有的 <code class="tag-code">ProjectRequest</code> JSON 一键回填表单。</p>' +
          '  <textarea class="textarea mono" id="pe-json-box" style="min-height:320px;">' + ui.escapeHtml(JSON.stringify(current, null, 2)) + '</textarea>' +
          '</div>',
        buttons: [
          {
            label: '复制 JSON',
            className: 'btn',
            onClick: () => ui.copyText(document.getElementById('pe-json-box').value)
          },
          { label: '取消', className: 'btn', onClick: ui.closeModal },
          {
            label: '应用 JSON 到表单',
            className: 'btn btn-primary',
            onClick: () => {
              try {
                const parsed = JSON.parse(document.getElementById('pe-json-box').value);
                if (!parsed || typeof parsed !== 'object') throw new Error('JSON 必须是对象');
                populateForm(parsed);
                ui.closeModal();
                ui.toast('success', 'JSON 已应用到表单', '检查后点击保存即可生效');
              } catch (err) {
                ui.toast('error', 'JSON 解析失败', err.message);
              }
            }
          }
        ]
      });
    });

    // Submit form
    form.addEventListener('submit', async (e) => {
      e.preventDefault();
      const payload = collectPayload();
      const errMsg = validatePayload(payload);
      if (errMsg) {
        ui.toast('warning', '参数校验未通过', errMsg);
        return;
      }

      const btn = document.getElementById('btn-save-project');
      btn.disabled = true;
      btn.textContent = '保存中...';

      try {
        const saved = await api.saveProject(payload);
        ui.toast('success', '项目配置已保存', '项目 ID: ' + saved.projectId);
        setTimeout(() => {
          global.location.href = 'project.html?id=' + encodeURIComponent(saved.projectId);
        }, 450);
      } catch (err) {
        ui.toast('error', '保存失败', err.message);
      } finally {
        btn.disabled = false;
        btn.textContent = '保存项目配置';
      }
    });

    // Load project list + current editing project
    async function init() {
      try {
        const projects = await api.listProjects();
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        (projects || []).forEach((p) => {
          const opt = document.createElement('option');
          opt.value = p.projectId;
          opt.textContent = p.name + ' (' + p.projectId + ')';
          if (p.projectId === editId) opt.selected = true;
          existingSelect.appendChild(opt);
        });
      } catch (err) {
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
      }

      existingSelect.addEventListener('change', () => {
        const val = existingSelect.value;
        global.location.href = val ? ('project-edit.html?id=' + encodeURIComponent(val)) : 'project-edit.html';
      });

      if (isEditMode) {
        try {
          const proj = await api.getProject(editId);
          populateForm(proj);
        } catch (err) {
          bannerEl.innerHTML =
            '<div class="banner banner-danger">加载项目 [' + ui.escapeHtml(editId) + '] 失败: ' + ui.escapeHtml(err.message) + '</div>';
          serverRows = [createEmptyServer(1)];
          updateToolVisibility();
        }
      } else {
        serverRows = [createEmptyServer(1)];
        updateToolVisibility();
      }
    }

    init();
  });
})(window);
