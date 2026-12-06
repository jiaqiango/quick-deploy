(function (global) {
  'use strict';

  const { requestJson } = global.QD.api;

  // The encrypted API retains the existing UTF-8 Base64 SQL field.
  function encodeBase64Utf8(text) {
    const bytes = new TextEncoder().encode(String(text === undefined || text === null ? '' : text));
    let binary = '';
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(binary);
  }

  Object.assign(global.QD.api, {
    // Database connections and read-only queries
    listDatabases: () => requestJson('GET', '/api/databases'),
    saveDatabase: (config) => requestJson('POST', '/api/databases', { body: config }),
    deleteDatabase: (id) => requestJson('DELETE', '/api/databases/' + encodeURIComponent(id)),
    testDatabase: (config) => requestJson('POST', '/api/databases/test', { body: config }),
    listDatabaseTables: (id) => requestJson('GET', '/api/databases/' + encodeURIComponent(id) + '/tables'),
    queryDatabase: (id, query) => requestJson('POST', '/api/databases/' + encodeURIComponent(id) + '/query', {
      body: { sqlBase64: encodeBase64Utf8(query && query.sql), maxRows: query ? query.maxRows : undefined }
    })
  });
})(window);
