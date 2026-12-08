import request from './index.js'

export const sourceWorkspaceApi = {
  status: signal => request.get('/source-workspace/status', { signal, silentError: true }),
}
