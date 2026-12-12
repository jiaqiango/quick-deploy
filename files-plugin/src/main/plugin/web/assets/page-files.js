(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('files');

    const el = (id) => document.getElementById('files-' + id);
    const state = {
      currentPath: ui.getParam('path'),
      parentPath: null,
      rootPath: '',
      maxFileSizeBytes: 500 * 1024 * 1024,
      truncated: false,
      entries: [],
      selectedFile: null,
      uploading: false,
      loading: false,
      loadSeq: 0
    };

    const dropzone = el('dropzone');
    const fileInput = el('input');
    const selectedWrap = el('selected');
    const overwriteBox = el('overwrite');
    const uploadBtn = el('upload-btn');
    const clearBtn = el('clear-btn');
    const progressWrap = el('progress');
    const upBtn = el('up-btn');
    const breadcrumb = el('breadcrumb');
    const filterInput = el('filter');
    const summaryEl = el('summary');
    const truncatedBanner = el('truncated');
    const listWrap = el('list');
    const bannerEl = el('banner');
    const rootInfoEl = el('root-info');
    const sizeHintEl = el('size-hint');
    const uploadTargetEl = el('upload-target');
    const refreshBtn = el('refresh');

    const dropzoneIcon = el('dropzone-icon');
    if (dropzoneIcon && typeof ui.iconUpload === 'function') {
      dropzoneIcon.innerHTML = ui.iconUpload();
    }

    function iconFolder() {
      return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M22 19a2 2 0 0 1-2 2H4a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h5l2 3h9a2 2 0 0 1 2 2z"/></svg>';
    }

    function iconFile() {
      return '<svg width="15" height="15" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z"/><polyline points="14 2 14 8 20 8"/></svg>';
    }

    function syncUrlPath(path) {
      try {
        const url = new URL(global.location.href);
        if (path) url.searchParams.set('path', path);
        else url.searchParams.delete('path');
        global.history.replaceState(null, '', url.pathname + url.search);
      } catch (_) {
        // Ignore history errors in restricted contexts.
      }
    }

    function updateControls() {
      const hasFile = Boolean(state.selectedFile);
      uploadBtn.disabled = state.uploading || !hasFile;
      uploadBtn.textContent = state.uploading ? '上传中…' : '上传文件';
      clearBtn.disabled = state.uploading || !hasFile;
      fileInput.disabled = state.uploading;
      overwriteBox.disabled = state.uploading;
      refreshBtn.disabled = state.loading;
      upBtn.disabled = state.loading || state.parentPath === null;
    }

    function selectFile(file) {
      if (!file) {
        state.selectedFile = null;
        selectedWrap.innerHTML = '';
        updateControls();
        return;
      }
      if (file.size > state.maxFileSizeBytes) {
        ui.toast('warning', '文件体积超出限制',
          '当前文件 ' + ui.fmtBytes(file.size) + '，超过服务端限制 ' + ui.fmtBytes(state.maxFileSizeBytes));
      }
      state.selectedFile = file;
      selectedWrap.innerHTML =
        '<span class="file-selected">' +
        '  <span>' + ui.escapeHtml(file.name) + '</span>' +
        '  <span class="muted">(' + ui.fmtBytes(file.size) + ')</span>' +
        '</span>';
      updateControls();
    }

    function clearSelectedFile() {
      fileInput.value = '';
      selectFile(null);
    }

    function updateProgress(info) {
      if (!info) {
        ui.updateProgress(progressWrap, null);
        return;
      }
      if (info.phase === 'processing') {
        ui.updateProgress(progressWrap, {
          phase: 'processing',
          processingText: '文件已上传，服务端正在保存文件...',
          elapsedText: '保存中'
        });
        return;
      }
      const fill = progressWrap.querySelector('.progress-bar-fill');
      const left = progressWrap.querySelector('.progress-left');
      const right = progressWrap.querySelector('.progress-right');
      progressWrap.classList.add('active');
      if (fill) {
        fill.classList.remove('indeterminate');
        fill.style.width = (info.percent !== null ? info.percent : 20) + '%';
      }
      const action = info.phase === 'encrypting' ? '正在加密文件' : '正在上传文件';
      if (left) {
        left.textContent = action + '... (' + ui.fmtBytes(info.loaded) + (info.total ? ' / ' + ui.fmtBytes(info.total) : '') + ')';
      }
      if (right) {
        right.textContent = info.percent !== null ? info.percent + '%' : '';
      }
    }

    function renderBreadcrumb() {
      const parts = state.currentPath ? state.currentPath.split('/') : [];
      const crumbs = ['<button type="button" class="file-crumb' + (parts.length === 0 ? ' active' : '') + '" data-nav="">根目录</button>'];
      let acc = '';
      parts.forEach((part, index) => {
        acc = acc ? (acc + '/' + part) : part;
        const isLast = index === parts.length - 1;
        crumbs.push('<span class="muted">/</span>');
        crumbs.push('<button type="button" class="file-crumb' + (isLast ? ' active' : '') + '" data-nav="' + ui.escapeHtml(acc) + '">' + ui.escapeHtml(part) + '</button>');
      });
      breadcrumb.innerHTML = crumbs.join('');
      uploadTargetEl.textContent = state.currentPath ? '/' + state.currentPath : '/';
    }

    function filteredEntries() {
      const keyword = (filterInput.value || '').trim().toLowerCase();
      if (!keyword) return state.entries;
      return state.entries.filter((entry) => entry.name.toLowerCase().includes(keyword));
    }

    function renderEntries() {
      const items = filteredEntries();
      const dirCount = items.filter((e) => e.directory).length;
      const fileCount = items.length - dirCount;
      summaryEl.textContent = '目录 ' + dirCount + ' · 文件 ' + fileCount;
      truncatedBanner.classList.toggle('hidden', !state.truncated);

      if (!items.length) {
        listWrap.innerHTML = '<div class="empty-state"><h3>' +
          (state.entries.length ? '没有匹配的文件或目录' : '当前目录为空') +
          '</h3><p>' +
          (state.entries.length ? '请调整筛选关键词。' : '可通过上方上传区域上传文件到此目录。') +
          '</p></div>';
        return;
      }

      const rows = items.map((entry, index) => {
        const icon = entry.directory ? iconFolder() : iconFile();
        const nameCell = entry.directory
          ? '<button type="button" class="file-entry-btn mono" data-action="open" data-index="' + index + '">' + icon + '<span>' + ui.escapeHtml(entry.name) + '</span></button>'
          : '<span class="flex-center mono" style="word-break:break-all;">' + icon + '<span>' + ui.escapeHtml(entry.name) + '</span></span>';
        const typeBadge = entry.directory
          ? '<span class="badge badge-info">目录</span>'
          : '<span class="badge badge-neutral">文件</span>';
        const sizeText = entry.directory ? '-' : ui.fmtBytes(entry.sizeBytes);
        const modText = ui.fmtDate(entry.modifiedAt);
        const primaryBtn = entry.directory
          ? '<button type="button" class="btn btn-xs" data-action="open" data-index="' + index + '">打开</button>'
          : '<button type="button" class="btn btn-xs btn-outline-primary" data-action="download" data-index="' + index + '">下载</button>';
        const deleteBtn = '<button type="button" class="btn btn-xs btn-outline-danger" data-action="delete" data-index="' + index + '">删除</button>';
        return '<tr><td>' + nameCell + '</td><td>' + typeBadge + '</td><td class="mono">' + ui.escapeHtml(sizeText) + '</td><td class="mono">' + ui.escapeHtml(modText) + '</td><td><div class="toolbar-group">' + primaryBtn + deleteBtn + '</div></td></tr>';
      }).join('');

      listWrap.innerHTML =
        '<div class="table-wrap" style="border:0;border-radius:0;">' +
        '  <table class="table">' +
        '    <thead><tr><th>名称</th><th>类型</th><th>大小</th><th>修改时间</th><th style="width:150px;">操作</th></tr></thead>' +
        '    <tbody>' + rows + '</tbody>' +
        '  </table>' +
        '</div>';
    }

    async function loadDirectory(targetPath) {
      const nextPath = targetPath === undefined ? state.currentPath : targetPath;
      const seq = ++state.loadSeq;
      state.loading = true;
      updateControls();
      try {
        const data = await api.listFiles(nextPath || '');
        if (seq !== state.loadSeq) return;
        state.currentPath = data.currentPath || '';
        state.parentPath = data.parentPath === undefined ? null : data.parentPath;
        state.rootPath = data.rootPath || '';
        if (Number.isFinite(data.maxFileSizeBytes) && data.maxFileSizeBytes > 0) {
          state.maxFileSizeBytes = data.maxFileSizeBytes;
        }
        state.truncated = Boolean(data.truncated);
        state.entries = Array.isArray(data.entries) ? data.entries : [];

        syncUrlPath(state.currentPath);
        bannerEl.innerHTML = '';
        const maxLabel = ui.fmtBytes(state.maxFileSizeBytes);
        rootInfoEl.innerHTML = '受控根目录: <code class="tag-code">' + ui.escapeHtml(state.rootPath || '-') + '</code> · 单文件上限 ' + ui.escapeHtml(maxLabel);
        sizeHintEl.textContent = '支持任意文件格式，通过应用层加密通道上传，单文件上限 ' + maxLabel + '。';
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        renderBreadcrumb();
        renderEntries();
      } catch (err) {
        if (seq !== state.loadSeq) return;
        bannerEl.innerHTML = '<div class="banner banner-warning"><span>读取目录失败: ' + ui.escapeHtml(err.message) + '</span><a href="settings.html">连接设置</a></div>';
        ui.updateConnectionPill(err.status === 401 ? 'warn' : 'err', '连接异常');
      } finally {
        if (seq === state.loadSeq) {
          state.loading = false;
          updateControls();
        }
      }
    }

    async function handleUpload() {
      const file = state.selectedFile;
      if (!file || state.uploading) return;
      if (file.size > state.maxFileSizeBytes) {
        ui.toast('error', '无法上传', '文件大小超过服务端限制（' + ui.fmtBytes(state.maxFileSizeBytes) + '）');
        return;
      }

      let overwrite = overwriteBox.checked;
      const existing = state.entries.find((entry) => entry.name === file.name);
      if (existing && existing.directory) {
        ui.toast('error', '无法上传', '当前目录存在同名文件夹：' + file.name);
        return;
      }
      if (existing && !overwrite) {
        const confirmed = await ui.confirmAction({
          title: '确认覆盖同名文件',
          message: '当前目录已存在文件「' + file.name + '」，是否覆盖原有文件？',
          confirmText: '覆盖上传'
        });
        if (!confirmed) return;
        overwrite = true;
      }

      state.uploading = true;
      updateControls();
      updateProgress({ phase: 'encrypting', percent: 0, loaded: 0, total: file.size });
      try {
        const saved = await api.uploadFile(state.currentPath, file, overwrite, updateProgress);
        clearSelectedFile();
        ui.toast('success', '上传成功', saved.path + ' (' + ui.fmtBytes(saved.sizeBytes) + ')');
        await loadDirectory(state.currentPath);
      } catch (err) {
        ui.toast('error', '上传失败', err.message);
      } finally {
        state.uploading = false;
        updateProgress(null);
        updateControls();
      }
    }

    async function handleDownload(button, entry) {
      button.disabled = true;
      const prevText = button.textContent;
      button.textContent = '下载中…';
      try {
        const blob = await api.downloadFile(entry.path);
        const url = URL.createObjectURL(blob);
        const link = document.createElement('a');
        link.href = url;
        link.download = entry.name;
        document.body.appendChild(link);
        link.click();
        link.remove();
        global.setTimeout(() => URL.revokeObjectURL(url), 1000);
      } catch (err) {
        ui.toast('error', '下载失败', err.message);
      } finally {
        button.disabled = false;
        button.textContent = prevText;
      }
    }

    async function handleDelete(button, entry) {
      const confirmed = await ui.confirmAction({
        title: entry.directory ? '确认删除目录' : '确认删除文件',
        message: entry.directory
          ? '确定要删除空目录「' + entry.path + '」吗？（非空目录无法删除）'
          : '确定要永久删除文件「' + entry.path + '」吗？此操作不可撤销。',
        danger: true,
        confirmText: '确认删除'
      });
      if (!confirmed) return;

      button.disabled = true;
      try {
        await api.deleteFile(entry.path);
        ui.toast('success', '已删除', entry.path);
        await loadDirectory(state.currentPath);
      } catch (err) {
        ui.toast('error', '删除失败', err.message);
      } finally {
        button.disabled = false;
      }
    }

    dropzone.addEventListener('click', () => {
      if (!state.uploading) fileInput.click();
    });
    dropzone.addEventListener('keydown', (event) => {
      if ((event.key === 'Enter' || event.key === ' ') && !state.uploading) {
        event.preventDefault();
        fileInput.click();
      }
    });
    fileInput.addEventListener('change', () => {
      if (fileInput.files && fileInput.files[0]) selectFile(fileInput.files[0]);
    });
    dropzone.addEventListener('dragover', (event) => {
      event.preventDefault();
      if (!state.uploading) dropzone.classList.add('dragover');
    });
    dropzone.addEventListener('dragleave', () => dropzone.classList.remove('dragover'));
    dropzone.addEventListener('drop', (event) => {
      event.preventDefault();
      dropzone.classList.remove('dragover');
      if (!state.uploading && event.dataTransfer && event.dataTransfer.files && event.dataTransfer.files[0]) {
        selectFile(event.dataTransfer.files[0]);
      }
    });

    clearBtn.addEventListener('click', clearSelectedFile);
    uploadBtn.addEventListener('click', handleUpload);
    refreshBtn.addEventListener('click', () => loadDirectory(state.currentPath));
    upBtn.addEventListener('click', () => {
      if (state.parentPath !== null) loadDirectory(state.parentPath);
    });
    filterInput.addEventListener('input', renderEntries);

    breadcrumb.addEventListener('click', (event) => {
      const btn = event.target.closest('button[data-nav]');
      if (!btn || state.loading) return;
      loadDirectory(btn.dataset.nav || '');
    });

    listWrap.addEventListener('click', (event) => {
      const btn = event.target.closest('button[data-action]');
      if (!btn) return;
      const items = filteredEntries();
      const entry = items[Number(btn.dataset.index)];
      if (!entry) return;
      const action = btn.dataset.action;
      if (action === 'open' && entry.directory) {
        loadDirectory(entry.path);
      } else if (action === 'download' && !entry.directory) {
        handleDownload(btn, entry);
      } else if (action === 'delete') {
        handleDelete(btn, entry);
      }
    });

    updateControls();
    loadDirectory(state.currentPath);
  });
})(window);
