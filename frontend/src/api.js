// Thin wrapper over the coordinator REST API (contracts section 6).
const TOKEN_KEY = 'marketplace.token'
const PROFILE_KEY = 'marketplace.profile'
export const LOGOUT_EVENT = 'marketplace:logout'

export const getToken = () => localStorage.getItem(TOKEN_KEY)
export const getProfile = () => {
  try {
    return JSON.parse(localStorage.getItem(PROFILE_KEY))
  } catch {
    return null
  }
}

export function logout() {
  localStorage.removeItem(TOKEN_KEY)
  localStorage.removeItem(PROFILE_KEY)
}

async function req(path, opts = {}) {
  const headers = { ...(opts.headers || {}) }
  const token = getToken()
  if (token) headers.Authorization = `Bearer ${token}`
  const r = await fetch(path, { ...opts, headers })
  if (!r.ok) {
    if (r.status === 401 && path !== '/api/auth/login') {
      logout()
      window.dispatchEvent(new Event(LOGOUT_EVENT))
    }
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

export async function login(username, password) {
  const session = await req('/api/auth/login', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  })
  localStorage.setItem(TOKEN_KEY, session.token)
  localStorage.setItem(PROFILE_KEY, JSON.stringify({ role: session.role, departmentId: session.departmentId }))
  return session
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

// multipart: "task" JSON part + optional "file" part.
export function submitTask(task, file) {
  const fd = new FormData()
  fd.append('task', new Blob([JSON.stringify(task)], { type: 'application/json' }))
  if (file) fd.append('file', file)
  return req('/api/tasks', { method: 'POST', body: fd })
}

// The result is behind the JWT, so a plain <a href> cannot download it.
export async function downloadResult(id) {
  const r = await fetch(`/api/tasks/${id}/result`, {
    headers: getToken() ? { Authorization: `Bearer ${getToken()}` } : {},
  })
  if (!r.ok) throw new Error('Could not download the result')
  const url = URL.createObjectURL(await r.blob())
  const a = document.createElement('a')
  a.href = url
  a.download = `task-${id}-result`
  a.click()
  URL.revokeObjectURL(url)
}
