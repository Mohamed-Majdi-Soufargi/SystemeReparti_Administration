// Thin wrapper over the coordinator REST API (contracts section 6).
async function req(path, opts) {
  const r = await fetch(path, opts)
  if (!r.ok) {
    let message = r.statusText
    try {
      const body = await r.json()
      message = body.message || message
    } catch {
      /* not JSON */
    }
    throw new Error(message)
  }
  return r.json()
}

export const getWorkers = () => req('/api/workers')
export const getTasks = () => req('/api/tasks')
export const getOverview = () => req('/api/overview')
export const getPolicy = () => req('/api/policy')
export const getEvents = (id) => req(`/api/tasks/${id}/events`)
export const cancelTask = (id) => req(`/api/tasks/${id}/cancel`, { method: 'POST' })

export const setPolicy = (policy) =>
  req('/api/policy', {
    method: 'PUT',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ policy }),
  })

// multipart: "task" JSON part + optional "file" part. X-Dev-User is temporary until JWT.
export function submitTask(task, file, user) {
  const fd = new FormData()
  fd.append('task', new Blob([JSON.stringify(task)], { type: 'application/json' }))
  if (file) fd.append('file', file)
  return req('/api/tasks', { method: 'POST', headers: { 'X-Dev-User': user }, body: fd })
}
