(function (global) {
  'use strict';

  document.addEventListener('DOMContentLoaded', () => {
    const { api, ui } = global.QD;
    ui.initShell('databases');
    const el = (id) => document.getElementById('db-' + id);
    const state = {
      connections: [], selectedId: '', tables: [], editingId: null, version: 0, result: null,
      executing: false, formBusy: false, loadingConnections: false, tableRequest: 0
    };
    const selected = () => state.connections.find((c) => c.connectionId === state.selectedId);
    const isBusy = () => state.executing || state.formBusy || state.loadingConnections;

    function message(target, kind, text) {
      target.replaceChildren();
      if (!text) return;
      const banner = document.createElement('div');
      banner.className = 'banner banner-' + kind;
      banner.textContent = text;
      target.appendChild(banner);
    }

    function updateActions() {
      const hasConnection = Boolean(selected());
      const busy = isBusy();
      ['edit', 'delete', 'tables-refresh', 'run'].forEach((id) => { el(id).disabled = !hasConnection || busy; });
      ['select', 'new', 'refresh', 'test', 'save', 'cancel'].forEach((id) => { el(id).disabled = busy; });
      el('run').textContent = state.executing ? '执行中…' : '执行 SQL';
      el('copy-json').disabled = busy || state.result === null;
      el('tables').querySelectorAll('button').forEach((button) => { button.disabled = busy; });
    }

    function resetResult() {
      state.result = null;
      el('result-summary').textContent = '';
      el('result').innerHTML = '<div class="empty-state"><h3>准备执行</h3><p>点击表名预览数据或输入 SQL。</p></div>';
    }

    function chooseConnection(id) {
      state.selectedId = id;
      state.version++;
      state.tables = [];
      el('select').value = id;
      el('table-filter').value = '';
      const config = selected();
      el('sql').value = config && config.type === 'ORACLE' ? 'SELECT 1 FROM DUAL' : 'SELECT 1';
      el('summary').textContent = config ? config.type + ' · ' + config.host + ':' + config.port + ' / ' + config.database : '尚未配置连接';
      resetResult();
      renderTables();
      updateActions();
      if (config) loadTables();
    }

    async function loadConnections(preferredId) {
      if (state.loadingConnections || state.executing) return;
      state.loadingConnections = true;
      updateActions();
      try {
        const configs = await api.listDatabases();
        state.connections = configs || [];
        el('select').replaceChildren();
        if (!state.connections.length) el('select').appendChild(new Option('暂无连接，请新增', ''));
        state.connections.forEach((config) => el('select').appendChild(new Option(config.name + ' (' + config.connectionId + ')', config.connectionId)));
        ui.updateConnectionPill('ok', api.getBaseUrl().replace(/^https?:\/\//, ''));
        message(el('banner'), '', '');
        const id = state.connections.some((config) => config.connectionId === preferredId) ? preferredId : (state.connections[0] || {}).connectionId || '';
        chooseConnection(id);
        if (!state.connections.length) openForm();
      } catch (error) {
        ui.updateConnectionPill(error.status === 401 ? 'warn' : 'err', '连接异常');
        message(el('banner'), 'danger', '加载连接失败：' + error.message + '。可点击“刷新连接”重试。');
      } finally {
        state.loadingConnections = false;
        updateActions();
      }
    }

    function openForm(config) {
      el('form').reset();
      state.editingId = config ? config.connectionId : null;
      el('form-title').textContent = config ? '编辑连接' : '新增连接';
      ['id', 'name', 'type', 'host', 'port', 'database', 'username'].forEach((field) => {
        const key = field === 'id' ? 'connectionId' : field;
        el(field).value = config ? config[key] : ({ type: 'MYSQL', port: 3306 }[field] || '');
      });
      el('id').disabled = Boolean(config);
      updateDatabaseFields();
      el('password').value = '';
      el('password').disabled = false;
      el('password').placeholder = config && config.passwordConfigured ? '已保存，留空保持原密码' : '输入数据库密码';
      el('password-hint').textContent = config ? '留空保持原密码；需要删除密码时请勾选下方选项。' : '密码保存在服务端，不会返回至浏览器。';
      el('clear-wrap').classList.toggle('hidden', !config);
      el('clear-password').checked = false;
      message(el('form-status'), '', '');
      el('form-card').classList.remove('hidden');
      el(config ? 'name' : 'id').focus();
    }

    function closeForm() {
      el('form-card').classList.add('hidden');
      el('form').reset();
      el('password').value = '';
      el('password').disabled = false;
      state.editingId = null;
    }

    function updateDatabaseFields() {
      const oracle = el('type').value === 'ORACLE';
      el('database-label').textContent = oracle ? '服务名 / SID' : '数据库名';
      el('database').placeholder = oracle ? 'orclpdb1 或 SID:ORCL' : '';
      el('database-hint').textContent = oracle ? '通常填写服务名；使用 SID 连接时填写 SID:ORCL。表列表包含账号有权访问的业务 Schema。' : '';
    }

    function formPayload() {
      const config = {
        connectionId: el('id').value.trim(), name: el('name').value.trim(), type: el('type').value,
        host: el('host').value.trim(), port: Number(el('port').value), database: el('database').value.trim(), username: el('username').value.trim()
      };
      if (!state.editingId || el('password').value || el('clear-password').checked) config.password = el('clear-password').checked ? '' : el('password').value;
      return config;
    }

    async function submitConfig(testOnly) {
      if (isBusy() || !el('form').reportValidity()) return;
      const config = formPayload();
      if (!state.editingId && state.connections.some((item) => item.connectionId === config.connectionId)) {
        message(el('form-status'), 'danger', '连接 ID 已存在，请使用其他 ID 或编辑已有连接。');
        return;
      }
      state.formBusy = true;
      updateActions();
      message(el('form-status'), 'info', testOnly ? '正在测试数据库连接…' : '正在保存…');
      try {
        if (testOnly) {
          const result = await api.testDatabase(config);
          message(el('form-status'), 'success', '连接成功：' + result.product + ' ' + result.version + '（' + result.elapsedMs + ' ms）');
        } else {
          const saved = await api.saveDatabase(config);
          closeForm();
          await loadConnections(saved.connectionId);
          ui.toast('success', '数据库连接已保存');
        }
      } catch (error) {
        message(el('form-status'), 'danger', error.message);
      } finally {
        state.formBusy = false;
        updateActions();
      }
    }

    async function loadTables() {
      if (!selected()) return;
      const version = state.version;
      const request = ++state.tableRequest;
      el('table-count').textContent = '';
      el('tables').textContent = '正在加载表和视图…';
      try {
        const tables = await api.listDatabaseTables(state.selectedId);
        if (version !== state.version || request !== state.tableRequest) return;
        state.tables = tables || [];
        renderTables();
      } catch (error) {
        if (version !== state.version || request !== state.tableRequest) return;
        state.tables = [];
        message(el('tables'), 'danger', '加载失败：' + error.message + '。可点击“刷新”重试。');
      }
    }

    function renderTables() {
      const keyword = el('table-filter').value.trim().toLowerCase();
      const tables = state.tables.filter((table) => ((table.schema || '') + '.' + table.name).toLowerCase().includes(keyword));
      el('table-count').textContent = state.tables.length ? '(' + tables.length + '/' + state.tables.length + ')' : '';
      el('tables').replaceChildren();
      if (!tables.length) {
        el('tables').textContent = selected() ? (keyword ? '没有匹配的表或视图。' : '暂无可访问的用户表或视图。') : '请选择数据库连接。';
        return;
      }
      tables.forEach((table) => {
        const button = document.createElement('button');
        button.type = 'button';
        button.className = 'btn database-table-button';
        button.textContent = (table.schema ? table.schema + '.' : '') + table.name + (table.type === 'VIEW' ? ' · 视图' : '');
        button.title = '预览 ' + button.textContent;
        button.disabled = isBusy();
        button.addEventListener('click', () => {
          if (isBusy()) return;
          el('sql').value = table.previewSql;
          runSql();
        });
        el('tables').appendChild(button);
      });
    }

    async function runSql() {
      if (!selected() || isBusy()) return;
      const sql = el('sql').value.trim();
      if (!sql) { ui.toast('warning', '请输入 SQL 语句'); return; }
      state.executing = true;
      state.result = null;
      const version = state.version;
      updateActions();
      el('result-summary').textContent = '执行中…';
      el('result').innerHTML = '<div class="empty-state"><h3>正在执行 SQL…</h3><p>语句执行超时为 30 秒。</p></div>';
      try {
        const result = await api.queryDatabase(state.selectedId, { sql, maxRows: Number(el('max-rows').value) });
        if (version !== state.version) return;
        const duration = result.elapsedMs + ' ms';
        if (result.affectedRows != null) {
          const count = result.affectedRows >= 0 ? '影响 ' + result.affectedRows + ' 行 · ' : '';
          el('result-summary').textContent = count + duration;
          message(el('result'), 'success', '修改已提交。');
        } else {
          el('result-summary').textContent = '返回 ' + result.rowCount + ' 行 · ' + duration;
          renderResult(result);
        }
        state.result = result;
      } catch (error) {
        if (version !== state.version) return;
        el('result-summary').textContent = '执行失败';
        message(el('result'), 'danger', error.message);
      } finally {
        state.executing = false;
        updateActions();
      }
    }

    function renderResult(result) {
      const target = el('result');
      target.replaceChildren();
      if (result.truncated) message(target, 'warning', '已达到返回行数、字段长度或结果大小上限，结果已截断。');
      const wrap = document.createElement('div');
      wrap.className = 'table-wrap database-results';
      const table = document.createElement('table');
      table.className = 'table';
      const header = table.createTHead().insertRow();
      result.columns.forEach((column) => {
        const cell = document.createElement('th');
        cell.textContent = column.name;
        cell.title = column.type;
        header.appendChild(cell);
      });
      const body = table.createTBody();
      result.rows.forEach((row) => {
        const tr = body.insertRow();
        row.forEach((value) => {
          const cell = tr.insertCell();
          cell.textContent = value === null ? 'NULL' : String(value);
          if (value === null) cell.className = 'muted';
        });
      });
      if (!result.rows.length) {
        const cell = body.insertRow().insertCell();
        cell.colSpan = Math.max(1, result.columns.length);
        cell.textContent = '执行成功，未返回数据。';
        cell.className = 'muted';
      }
      wrap.appendChild(table);
      target.appendChild(wrap);
    }

    el('select').addEventListener('change', () => { closeForm(); chooseConnection(el('select').value); });
    el('refresh').addEventListener('click', () => loadConnections(state.selectedId));
    el('new').addEventListener('click', () => openForm());
    el('edit').addEventListener('click', () => openForm(selected()));
    el('cancel').addEventListener('click', closeForm);
    el('form').addEventListener('submit', (event) => { event.preventDefault(); submitConfig(false); });
    el('test').addEventListener('click', () => submitConfig(true));
    el('type').addEventListener('change', () => {
      el('port').value = { MYSQL: 3306, POSTGRESQL: 5432, ORACLE: 1521 }[el('type').value];
      updateDatabaseFields();
    });
    el('clear-password').addEventListener('change', () => { el('password').disabled = el('clear-password').checked; if (el('password').disabled) el('password').value = ''; });
    el('tables-refresh').addEventListener('click', loadTables);
    el('table-filter').addEventListener('input', renderTables);
    el('run').addEventListener('click', runSql);
    el('copy-json').addEventListener('click', () => {
      if (state.result !== null && !isBusy()) {
        return ui.copyText(JSON.stringify(state.result, null, 2));
      }
    });
    el('sql').addEventListener('keydown', (event) => {
      if ((event.ctrlKey || event.metaKey) && event.key === 'Enter') {
        event.preventDefault();
        if (!event.repeat) runSql();
      }
    });
    el('delete').addEventListener('click', async () => {
      const config = selected();
      if (!config) return;
      const confirmed = await ui.confirmAction({ title: '删除数据库连接', message: '删除“' + config.name + '”的连接配置？数据库中的表和数据会保留。', danger: true });
      if (!confirmed || isBusy()) return;
      state.formBusy = true;
      updateActions();
      try {
        await api.deleteDatabase(config.connectionId);
        closeForm();
        await loadConnections();
        ui.toast('success', '连接配置已删除');
      } catch (error) {
        message(el('banner'), 'danger', error.message);
      } finally {
        state.formBusy = false;
        updateActions();
      }
    });
    loadConnections(ui.getParam('id'));
  });
})(window);
