(function (global) {
  'use strict';

  const { requestJson, uploadMultipart, getPrefs } = global.QD.api;

  Object.assign(global.QD.api, {
    // Projects
    listProjects: () => requestJson('GET', '/api/projects'),
    getProject: (id) => requestJson('GET', '/api/projects/' + encodeURIComponent(id)),
    saveProject: (projectReq) => requestJson('POST', '/api/projects', { body: projectReq }),

    // Source Upload & Pipeline
    uploadSource: (id, file, version, onProgress) =>
      uploadMultipart('/api/projects/' + encodeURIComponent(id) + '/upload', file, version ? { version } : null, onProgress),
    runPipeline: (id, file, version, onProgress) =>
      uploadMultipart('/api/projects/' + encodeURIComponent(id) + '/pipeline', file, version ? { version } : null, onProgress),

    // Builds
    triggerBuild: (id, buildReq) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/build', { body: buildReq || {} }),
    listBuilds: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds'),
    getBuild: (id, buildId) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds/' + encodeURIComponent(buildId)),
    getBuildLog: (id, buildId, lines) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/builds/' + encodeURIComponent(buildId) + '/log', {
        query: { lines: lines || getPrefs().logLines }
      }),

    // Deploy & Runtime Ops
    deploy: (id, deployReq) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/deploy', { body: deployReq || {} }),
    stop: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/stop', { query: serverId ? { serverId } : null }),
    restart: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/restart', { query: serverId ? { serverId } : null }),
    getStatus: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/status'),
    installPlugin: (id, serverId) =>
      requestJson('POST', '/api/projects/' + encodeURIComponent(id) + '/plugin/install', {
        query: serverId ? { serverId } : null
      }),
    getPluginStatus: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/plugin/status'),
    listDeployments: (id) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/deployments'),
    getDeployment: (id, deploymentId) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/deployments/' + encodeURIComponent(deploymentId)),
    tailRuntimeLogs: (id, serverId, lines) =>
      requestJson('GET', '/api/projects/' + encodeURIComponent(id) + '/logs', {
        query: { serverId: serverId || undefined, lines: lines || getPrefs().logLines }
      })
  });
})(window);
