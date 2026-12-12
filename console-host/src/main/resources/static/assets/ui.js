(function (global) {
  'use strict';

  const QD = (global.QD = global.QD || {});

  function escapeHtml(val) {
    if (val === null || val === undefined) return '';
    return String(val)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  function getParam(name) {
    const params = new URLSearchParams(global.location.search);
    return params.get(name) || '';
  }

  function applyTheme(theme) {
    const target = theme === 'dark' ? 'dark' : 'light';
    document.documentElement.setAttribute('data-theme', target);
    if (QD.api) {
      QD.api.setPrefs({ theme: target });
    }
    const btn = document.getElementById('qd-theme-btn');
    if (btn) {
      btn.title = target === 'dark' ? '切换为浅色模式' : '切换为深色模式';
      btn.innerHTML = target === 'dark' ? iconSun() : iconMoon();
    }
  }

  function initThemeEarly() {
    const saved = localStorage.getItem('qd_theme') || 'light';
    document.documentElement.setAttribute('data-theme', saved === 'dark' ? 'dark' : 'light');
  }
  initThemeEarly();

  function toggleTheme() {
    const curr = document.documentElement.getAttribute('data-theme') || 'light';
    applyTheme(curr === 'dark' ? 'light' : 'dark');
  }

  // Inline SVG Icons (Zero external dependency)
  function iconRocket() {
    return '<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M4.5 16.5c-1.5 1.26-2 5-2 5s3.74-.5 5-2c.71-.84.7-2.13-.09-2.91a2.18 2.18 0 0 0-2.91-.09z"/><path d="m12 15-3-3a22 22 0 0 1 2-3.95A12.88 12.88 0 0 1 22 2c0 2.72-.78 7.5-6 11a22.35 22.35 0 0 1-4 2z"/><path d="M9 12H4s.55-3.03 2-4c1.62-1.08 5 0 5 0"/><path d="M12 15v5s3.03-.55 4-2c1.08-1.62 0-5 0-5"/></svg>';
  }
  function iconSun() {
    return '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><circle cx="12" cy="12" r="4"/><path d="M12 2v2"/><path d="M12 20v2"/><path d="m4.93 4.93 1.41 1.41"/><path d="m17.66 17.66 1.41 1.41"/><path d="M2 12h2"/><path d="M20 12h2"/><path d="m6.34 17.66-1.41 1.41"/><path d="m19.07 4.93-1.41 1.41"/></svg>';
  }
  function iconMoon() {
    return '<svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z"/></svg>';
  }
  function iconUpload() {
    return '<svg width="26" height="26" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"/><polyline points="17 8 12 3 7 8"/><line x1="12" y1="3" x2="12" y2="15"/></svg>';
  }

  function ensureShellContainers() {
    if (!document.getElementById('qd-toast-stack')) {
      const stack = document.createElement('div');
      stack.id = 'qd-toast-stack';
      stack.className = 'toast-stack';
      document.body.appendChild(stack);
    }
    if (!document.getElementById('qd-modal-backdrop')) {
      const backdrop = document.createElement('div');
      backdrop.id = 'qd-modal-backdrop';
      backdrop.className = 'modal-backdrop';
      backdrop.innerHTML =
        '<div class="modal" role="dialog" aria-modal="true">' +
        '  <div class="modal-header">' +
        '    <h3 class="modal-title" id="qd-modal-title"></h3>' +
        '    <button type="button" class="btn btn-icon" id="qd-modal-close" aria-label="关闭">&times;</button>' +
        '  </div>' +
        '  <div class="modal-body" id="qd-modal-body"></div>' +
        '  <div class="modal-footer" id="qd-modal-footer"></div>' +
        '</div>';
      document.body.appendChild(backdrop);
      backdrop.addEventListener('click', (e) => {
        if (e.target === backdrop) closeModal();
      });
      document.getElementById('qd-modal-close').addEventListener('click', closeModal);
      document.addEventListener('keydown', (e) => {
        if (e.key === 'Escape' && backdrop.classList.contains('open')) {
          closeModal();
        }
      });
    }
  }

  function initShell(activeKey) {
    ensureShellContainers();
    const header = document.getElementById('qd-topbar');
    if (header) {
      const navItems = [
        { key: 'dashboard', href: 'index.html', label: '控制台' },
        { key: 'plugins', href: 'plugins.html', label: '插件管理' },
        { key: 'projects', href: 'projects.html', label: '远程部署' },
        { key: 'git-mirrors', href: 'git-mirrors.html', label: 'Git 摆渡镜像' },
        { key: 'databases', href: 'databases.html', label: '数据库执行' },
        { key: 'files', href: 'files.html', label: '文件传输' },
        { key: 'settings', href: 'settings.html', label: '连接设置' }
      ];
      header.className = 'topbar';
      header.innerHTML =
        '<div class="topbar-inner">' +
        '  <a href="index.html" class="brand">' +
        '    <span class="brand-mark">' + iconRocket() + '</span>' +
        '    <span>Quick-Deploy<span class="brand-sub">内网构建与运维台</span></span>' +
        '  </a>' +
        '  <nav class="nav-links" aria-label="主导航">' +
        navItems.map((item) =>
          '<a class="nav-link' + (item.key === activeKey ? ' active' : '') + '" href="' + item.href + '">' +
          escapeHtml(item.label) + '</a>'
        ).join('') +
        '  </nav>' +
        '  <div class="topbar-actions">' +
        '    <button type="button" class="conn-pill" id="qd-conn-pill" title="点击配置服务地址与访问令牌">' +
        '      <span class="conn-dot"></span>' +
        '      <span id="qd-conn-label">检测连接...</span>' +
        '    </button>' +
        '    <button type="button" class="btn btn-icon" id="qd-theme-btn" title="切换主题"></button>' +
        '  </div>' +
        '</div>';

      document.getElementById('qd-theme-btn').addEventListener('click', toggleTheme);
      document.getElementById('qd-conn-pill').addEventListener('click', openConnectionModal);
      applyTheme(QD.api.getPrefs().theme);
      updateConnectionPill('unknown', QD.api.getBaseUrl().replace(/^https?:\/\//, ''));
    }

    let authModalQueued = false;
    global.addEventListener('qd:unauthorized', () => {
      updateConnectionPill('warn', '需要 Token (401)');
      if (!authModalQueued) {
        authModalQueued = true;
        setTimeout(() => {
          authModalQueued = false;
          const backdrop = document.getElementById('qd-modal-backdrop');
          if (!backdrop || !backdrop.classList.contains('open')) {
            openConnectionModal(true);
          }
        }, 50);
      }
    });
  }

  function updateConnectionPill(state, text) {
    const pill = document.getElementById('qd-conn-pill');
    const label = document.getElementById('qd-conn-label');
    if (!pill || !label) return;
    pill.classList.remove('ok', 'err', 'warn');
    if (state === 'ok') pill.classList.add('ok');
    else if (state === 'err') pill.classList.add('err');
    else if (state === 'warn') pill.classList.add('warn');
    if (text) label.textContent = text;
  }

  function toast(type, title, message, durationMs) {
    ensureShellContainers();
    const stack = document.getElementById('qd-toast-stack');
    const item = document.createElement('div');
    item.className = 'toast ' + (type || 'info');
    item.innerHTML =
      '<div style="min-width:0;flex:1;">' +
      '  <div style="font-weight:600;margin-bottom:2px;">' + escapeHtml(title || '') + '</div>' +
      (message ? '<div class="secondary" style="font-size:12.5px;word-break:break-word;white-space:pre-wrap;">' + escapeHtml(message) + '</div>' : '') +
      '</div>' +
      '<button type="button" class="btn btn-xs" style="border:none;background:transparent;padding:0 4px;font-size:16px;" aria-label="关闭">&times;</button>';
    item.querySelector('button').addEventListener('click', () => item.remove());
    stack.appendChild(item);

    const ttl = durationMs || (type === 'error' ? 7000 : 4200);
    setTimeout(() => {
      if (item.parentNode) item.remove();
    }, ttl);
  }

  let activeModalCloseCb = null;

  function openModal(opts) {
    ensureShellContainers();
    const backdrop = document.getElementById('qd-modal-backdrop');
    const dialog = backdrop.querySelector('.modal');
    dialog.classList.toggle('modal-lg', Boolean(opts.large));
    document.getElementById('qd-modal-title').textContent = opts.title || '';
    const body = document.getElementById('qd-modal-body');
    const footer = document.getElementById('qd-modal-footer');

    if (typeof opts.bodyHtml === 'string') {
      body.innerHTML = opts.bodyHtml;
    } else if (opts.bodyNode) {
      body.innerHTML = '';
      body.appendChild(opts.bodyNode);
    }

    footer.innerHTML = '';
    const buttons = opts.buttons || [{ label: '关闭', className: 'btn', onClick: closeModal }];
    buttons.forEach((b) => {
      const btn = document.createElement('button');
      btn.type = 'button';
      btn.className = b.className || 'btn';
      btn.textContent = b.label;
      btn.addEventListener('click', () => {
        if (b.onClick) b.onClick(closeModal, btn);
        else closeModal();
      });
      footer.appendChild(btn);
    });

    activeModalCloseCb = typeof opts.onClose === 'function' ? opts.onClose : null;
    backdrop.classList.add('open');
  }

  function closeModal() {
    const backdrop = document.getElementById('qd-modal-backdrop');
    if (backdrop) backdrop.classList.remove('open');
    if (activeModalCloseCb) {
      const cb = activeModalCloseCb;
      activeModalCloseCb = null;
      cb();
    }
  }

  function confirmAction(opts) {
    return new Promise((resolve) => {
      let settled = false;
      openModal({
        title: opts.title || '确认操作',
        bodyHtml: '<p style="margin:0;white-space:pre-wrap;">' + escapeHtml(opts.message || '确定要执行此操作吗？') + '</p>',
        onClose: () => {
          if (!settled) {
            settled = true;
            resolve(false);
          }
        },
        buttons: [
          {
            label: opts.cancelText || '取消',
            className: 'btn',
            onClick: () => {
              settled = true;
              closeModal();
              resolve(false);
            }
          },
          {
            label: opts.confirmText || '确认执行',
            className: opts.danger ? 'btn btn-danger' : 'btn btn-primary',
            onClick: () => {
              settled = true;
              closeModal();
              resolve(true);
            }
          }
        ]
      });
    });
  }

  function openConnectionModal(fromUnauthorized) {
    const customBase = QD.api.getCustomBaseUrl();
    const autoBase = QD.api.resolveDefaultBaseUrl();
    const currentToken = QD.api.getToken();
    let currentTest = 0;

    openModal({
      title: fromUnauthorized ? '身份认证：需要 X-Deploy-Token' : '服务连接与认证配置',
      bodyHtml:
        (fromUnauthorized
          ? '<div class="banner banner-warning" style="margin-bottom:14px;">服务端已启用 <code class="tag-code">quick-deploy.api-token</code> 校验，请填写正确的访问令牌后重试。</div>'
          : '') +
        '<div class="stack-md">' +
        '  <div class="form-group">' +
        '    <label class="form-label">服务根地址 (Base URL)</label>' +
        '    <div class="input-group">' +
        '      <input class="input mono" id="qd-conn-base-input" value="' + escapeHtml(customBase) + '" placeholder="留空自动识别: ' + escapeHtml(autoBase) + '">' +
        '      <button type="button" class="btn btn-sm" id="qd-conn-auto-btn">恢复自动</button>' +
        '    </div>' +
        '    <span class="form-hint">当前生效地址: <code class="mono">' + escapeHtml(QD.api.getBaseUrl()) + '</code></span>' +
        '  </div>' +
        '  <div class="form-group">' +
        '    <label class="form-label">访问令牌 (X-Deploy-Token)</label>' +
        '    <input class="input mono" type="password" id="qd-conn-token-input" value="' + escapeHtml(currentToken) + '" placeholder="若服务端未配置 api-token 可留空">' +
        '  </div>' +
        '  <div id="qd-conn-test-result" class="form-hint"></div>' +
        '</div>',
      buttons: [
        {
          label: '测试连接',
          className: 'btn',
          onClick: async () => {
            const test = ++currentTest;
            const tmpBase = document.getElementById('qd-conn-base-input').value;
            const tmpToken = document.getElementById('qd-conn-token-input').value;
            const resultEl = document.getElementById('qd-conn-test-result');
            resultEl.textContent = '正在探测控制台 ...';
            try {
              const t0 = performance.now();
              await QD.api.testConnection(tmpBase, tmpToken);
              if (test !== currentTest) return;
              const ms = Math.round(performance.now() - t0);
              resultEl.innerHTML = '<span class="text-success">连接成功（耗时 ' + ms + ' ms）</span>';
            } catch (err) {
              if (test !== currentTest) return;
              resultEl.innerHTML = '<span class="text-danger">连接失败: ' + escapeHtml(err.message) + '</span>';
            }
          }
        },
        { label: '取消', className: 'btn', onClick: closeModal },
        {
          label: '保存并刷新',
          className: 'btn btn-primary',
          onClick: () => {
            QD.api.setCustomBaseUrl(document.getElementById('qd-conn-base-input').value);
            QD.api.setToken(document.getElementById('qd-conn-token-input').value);
            closeModal();
            toast('success', '连接配置已保存', '正在刷新当前页面数据...');
            global.location.reload();
          }
        }
      ]
    });

    const autoBtn = document.getElementById('qd-conn-auto-btn');
    if (autoBtn) {
      autoBtn.addEventListener('click', () => {
        document.getElementById('qd-conn-base-input').value = '';
      });
    }
  }

  // Formatting utilities
  function fmtDate(isoStr) {
    if (!isoStr) return '-';
    const s = String(isoStr).replace('T', ' ');
    return s.length > 19 ? s.slice(0, 19) : s;
  }

  function fmtBytes(bytes) {
    if (bytes === null || bytes === undefined || Number.isNaN(Number(bytes))) return '-';
    const n = Number(bytes);
    if (n < 1024) return n + ' B';
    if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
    if (n < 1024 * 1024 * 1024) return (n / (1024 * 1024)).toFixed(2) + ' MB';
    return (n / (1024 * 1024 * 1024)).toFixed(2) + ' GB';
  }

  function fmtDuration(ms) {
    if (ms === null || ms === undefined) return '-';
    const n = Number(ms);
    if (Number.isNaN(n)) return '-';
    if (n < 1000) return n + ' ms';
    const sec = n / 1000;
    if (sec < 60) return sec.toFixed(1) + ' s';
    const min = Math.floor(sec / 60);
    const rem = Math.round(sec % 60);
    return min + 'm ' + rem + 's';
  }

  function statusBadge(status) {
    const s = String(status || 'UNKNOWN').toUpperCase();
    let cls = 'badge-neutral';
    if (s === 'RUNNING' || s === 'SUCCESS' || s === 'SUCCEEDED') cls = 'badge-success';
    else if (['PENDING', 'UPLOADING', 'STARTING', 'STOPPING', 'PREPARING', 'READY', 'SWITCHING', 'OBSERVING', 'DRAINING', 'DEGRADED', 'ROLLED_BACK', 'UNKNOWN', 'INTERRUPTED', 'PENDING_CLEANUP'].includes(s)) cls = 'badge-warning';
    else if (s === 'FAILED') cls = 'badge-danger';
    else if (s === 'STOPPED' || s === 'IDLE') cls = 'badge-neutral';
    const label = s === 'DEGRADED' ? '部分可用 / 版本不一致' : s;
    return '<span class="badge ' + cls + '"><span class="badge-dot"></span>' + escapeHtml(label) + '</span>';
  }

  function buildToolBadge(tool) {
    const t = String(tool || 'MAVEN').toUpperCase();
    let cls = 'badge-primary';
    if (t === 'GRADLE') cls = 'badge-info';
    else if (t === 'STATIC') cls = 'badge-warning';
    return '<span class="badge ' + cls + '">' + escapeHtml(t) + '</span>';
  }

  // Reusable Zip Dropzone
  function initDropzone(opts) {
    const zone = typeof opts.zone === 'string' ? document.getElementById(opts.zone) : opts.zone;
    const input = typeof opts.input === 'string' ? document.getElementById(opts.input) : opts.input;
    const labelEl = typeof opts.label === 'string' ? document.getElementById(opts.label) : opts.label;
    if (!zone || !input) return null;

    let selectedFile = null;

    function selectFile(file) {
      if (!file) {
        selectedFile = null;
        if (labelEl) labelEl.innerHTML = '';
        if (opts.onChange) opts.onChange(null);
        return;
      }
      if (!file.name.toLowerCase().endsWith('.zip')) {
        toast('error', '文件格式不支持', '仅支持上传 .zip 压缩包（当前选择: ' + file.name + '）');
        return;
      }
      if (file.size > 500 * 1024 * 1024) {
        toast('warning', '文件体积较大', '当前文件 ' + fmtBytes(file.size) + '，可能超过服务端 500MB 上传限制');
      }
      selectedFile = file;
      if (labelEl) {
        labelEl.innerHTML =
          '<span class="file-selected">' +
          '  <span>' + escapeHtml(file.name) + '</span>' +
          '  <span class="muted">(' + fmtBytes(file.size) + ')</span>' +
          '</span>';
      }
      if (opts.onChange) opts.onChange(file);
    }

    zone.addEventListener('click', () => input.click());
    input.addEventListener('change', () => {
      if (input.files && input.files[0]) selectFile(input.files[0]);
    });
    zone.addEventListener('dragover', (e) => {
      e.preventDefault();
      zone.classList.add('dragover');
    });
    zone.addEventListener('dragleave', () => zone.classList.remove('dragover'));
    zone.addEventListener('drop', (e) => {
      e.preventDefault();
      zone.classList.remove('dragover');
      if (e.dataTransfer && e.dataTransfer.files && e.dataTransfer.files[0]) {
        selectFile(e.dataTransfer.files[0]);
      }
    });

    return {
      getFile: () => selectedFile,
      clear: () => {
        input.value = '';
        selectFile(null);
      }
    };
  }

  // Progress Helper
  function updateProgress(wrapEl, info) {
    if (!wrapEl) return;
    const fill = wrapEl.querySelector('.progress-bar-fill');
    const left = wrapEl.querySelector('.progress-left');
    const right = wrapEl.querySelector('.progress-right');
    if (!info) {
      wrapEl.classList.remove('active');
      if (fill) {
        fill.classList.remove('indeterminate');
        fill.style.width = '0%';
      }
      return;
    }
    wrapEl.classList.add('active');
    if (info.phase === 'processing') {
      if (fill) {
        fill.classList.add('indeterminate');
        fill.style.width = '45%';
      }
      if (left) left.textContent = info.processingText || '文件已上传，服务端正在执行构建/部署处理...';
      if (right) right.textContent = info.elapsedText || '处理中';
    } else {
      if (fill) {
        fill.classList.remove('indeterminate');
        fill.style.width = (info.percent !== null ? info.percent : 20) + '%';
      }
      const action = info.phase === 'encrypting' ? '正在加密压缩包' : '正在上传压缩包';
      if (left) left.textContent = action + '... (' + fmtBytes(info.loaded) + (info.total ? ' / ' + fmtBytes(info.total) : '') + ')';
      if (right) right.textContent = info.percent !== null ? info.percent + '%' : '';
    }
  }

  // Terminal Log Renderer
  function renderLogLines(bodyEl, lines, options) {
    if (!bodyEl) return;
    const opts = options || {};
    const filter = (opts.filter || '').trim().toLowerCase();
    const list = Array.isArray(lines) ? lines : [];

    const filtered = filter
      ? list.map((line, i) => ({ ln: i + 1, text: line })).filter((row) => row.text.toLowerCase().includes(filter))
      : list.map((line, i) => ({ ln: i + 1, text: line }));

    if (filtered.length === 0) {
      bodyEl.innerHTML = '<div class="muted" style="padding:10px 0;">' +
        (list.length === 0 ? '暂无日志输出。' : '没有匹配过滤条件 "' + escapeHtml(opts.filter) + '" 的日志行。') +
        '</div>';
      return;
    }

    const html = filtered.map((row) => {
      const upper = row.text.toUpperCase();
      let cls = 'log-line';
      if (upper.includes('ERROR') || upper.includes('EXCEPTION') || upper.includes('FATAL') || upper.includes('FAILED')) {
        cls += ' is-error';
      } else if (upper.includes('WARN')) {
        cls += ' is-warn';
      } else if (upper.includes('SUCCESS') || upper.includes('STARTED_PID') || upper.includes('BUILD SUCCESS')) {
        cls += ' is-ok';
      }
      return '<div class="' + cls + '"><span class="log-ln">' + row.ln + '</span><span class="log-text">' + escapeHtml(row.text) + '</span></div>';
    }).join('');

    bodyEl.innerHTML = html;
    if (opts.scrollToBottom !== false) {
      bodyEl.scrollTop = bodyEl.scrollHeight;
    }
  }

  function downloadTextFile(filename, content) {
    const blob = new Blob([content], { type: 'text/plain;charset=utf-8' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  async function copyText(text) {
    try {
      await navigator.clipboard.writeText(text);
    } catch (_) {
      const ta = document.createElement('textarea');
      ta.value = text;
      ta.readOnly = true;
      document.body.appendChild(ta);
      let copied;
      try {
        ta.select();
        copied = document.execCommand('copy');
      } catch (_) {
        copied = false;
      } finally {
        ta.remove();
      }
      if (!copied) {
        toast('error', '复制失败', '请检查浏览器的剪贴板权限。');
        return;
      }
    }
    toast('success', '已复制到剪贴板');
  }

  QD.ui = {
    escapeHtml,
    getParam,
    applyTheme,
    toggleTheme,
    initShell,
    updateConnectionPill,
    toast,
    openModal,
    closeModal,
    confirmAction,
    openConnectionModal,
    fmtDate,
    fmtBytes,
    fmtDuration,
    statusBadge,
    buildToolBadge,
    initDropzone,
    updateProgress,
    renderLogLines,
    downloadTextFile,
    copyText,
    iconUpload
  };
})(window);
