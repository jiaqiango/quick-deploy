(function (global) {
  'use strict';

  const { requestJson, uploadMultipart, getPrefs } = global.QD.api;

  Object.assign(global.QD.api, {
    // Git Mirrors
    listMirrors: () => requestJson('GET', '/api/git-mirrors'),
    getMirror: (id) => requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id)),
    saveMirror: (mirrorReq) => requestJson('POST', '/api/git-mirrors', { body: mirrorReq }),
    importMirrorPacket: (id, file, onProgress) =>
      uploadMultipart('/api/git-mirrors/' + encodeURIComponent(id) + '/import', file, null, onProgress),
    scanMirrorInbox: (id) =>
      requestJson('POST', '/api/git-mirrors/' + encodeURIComponent(id) + '/scan-inbox'),
    rebuildMirror: (id) =>
      requestJson('POST', '/api/git-mirrors/' + encodeURIComponent(id) + '/rebuild'),
    listMirrorRecords: (id) =>
      requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id) + '/records'),
    tailMirrorLogs: (id, lines) =>
      requestJson('GET', '/api/git-mirrors/' + encodeURIComponent(id) + '/logs', {
        query: { lines: lines || getPrefs().logLines }
      })
  });
})(window);
