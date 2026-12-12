(function (global) {
  'use strict';

  const { requestJson, uploadMultipart, getBaseUrl, getToken, ApiError } = global.QD.api;
  const transportUrl = new URL('assets/secure-transport.js', document.baseURI).href;

  async function downloadFile(path) {
    const query = new URLSearchParams({ path });
    const { exchange } = await import(transportUrl);
    const { status, body } = await exchange({
      baseUrl: getBaseUrl(),
      method: 'GET',
      target: '/api/files/download?' + query,
      apiToken: getToken()
    });
    if (status === 200 && body.type === 'application/octet-stream') return body;
    if (status === 401) global.dispatchEvent(new CustomEvent('qd:unauthorized'));

    const error = await new Response(body).json().catch(() => null);
    const message = error?.message || (status === 200 ? '下载文件响应格式不正确' : 'HTTP ' + status);
    throw new ApiError(status, error?.code ?? status, message, error);
  }

  Object.assign(global.QD.api, {
    listFiles: (path) => requestJson('GET', '/api/files', {
      query: path ? { path } : null
    }),
    uploadFile: (path, file, overwrite, onProgress) => uploadMultipart(
      '/api/files/upload',
      file,
      {
        path: path || undefined,
        overwrite: overwrite ? 'true' : undefined
      },
      onProgress
    ),
    downloadFile,
    deleteFile: (path) => requestJson('DELETE', '/api/files', {
      query: { path }
    })
  });
})(window);
