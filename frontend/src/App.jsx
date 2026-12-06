import { useEffect, useState } from 'react'
import * as api from './api'

const TYPES = ['STRESS', 'PRIME_COMPUTE', 'CSV_STATS', 'FILE_COMPRESS']
const NEEDS_FILE = ['CSV_STATS', 'FILE_COMPRESS']
const DEFAULT_PARAMS = {
  STRESS: '{"seconds":20,"memMb":200}',
  PRIME_COMPUTE: '{"limit":3000000}',
  CSV_STATS: '{}',
  FILE_COMPRESS: '{}',
}

// Calls fn every `ms` and keeps the latest result (the plan: polling every 2 s, no WebSocket yet).
function usePolling(fn, ms, initial) {
  const [data, setData] = useState(initial)
  const [error, setError] = useState(null)
  useEffect(() => {
    let alive = true
    const tick = async () => {
      try {
        const d = await fn()
        if (alive) {
          setData(d)
          setError(null)
        }
      } catch (e) {
        if (alive) setError(e.message)
      }
    }
    tick()
    const id = setInterval(tick, ms)
    return () => {
      alive = false
      clearInterval(id)
    }
  }, [])
  return [data, error]
}

const secondsSince = (iso) => (iso ? Math.max(0, Math.round((Date.now() - new Date(iso).getTime()) / 1000)) : null)

function taskDuration(t) {
  if (!t.startedAt) return '-'
  const end = t.finishedAt ? new Date(t.finishedAt) : new Date()
  return Math.max(0, Math.round((end - new Date(t.startedAt)) / 1000)) + ' s'
}

const Badge = ({ value }) => <span className={'badge ' + value}>{value}</span>

function Bar({ value, max }) {
  const pct = max > 0 ? Math.min(100, Math.round((value / max) * 100)) : 0
  return (
    <div className="bar" title={`${value} / ${max}`}>
      <div style={{ width: pct + '%' }} />
    </div>
  )
}

function Overview({ overview }) {
  if (!overview) return null
  return (
    <section>
      <h2>Overview</h2>
      <div className="cards">
        <div className="card"><b>{overview.workersOnline}</b><span>workers online</span></div>
        <div className="card"><b>{overview.workersOffline}</b><span>not online</span></div>
        <div className="card"><b>{overview.tasksRunning}</b><span>running</span></div>
        <div className="card"><b>{overview.tasksPending}</b><span>pending</span></div>
      </div>
      <table>
        <thead>
          <tr><th>Dept</th><th>Online</th><th>Credits</th><th>CPU reserved / offered</th><th>Memory reserved / offered</th></tr>
        </thead>
        <tbody>
          {overview.departments.map((d) => (
            <tr key={d.departmentId}>
              <td>{d.name}</td>
              <td>{d.workersOnline}</td>
              <td>{d.creditBalance}</td>
              <td><Bar value={d.reservedCpuMillis} max={d.offerCpuMillis} /> {d.reservedCpuMillis} / {d.offerCpuMillis} m</td>
              <td><Bar value={d.reservedMemMb} max={d.offerMemMb} /> {d.reservedMemMb} / {d.offerMemMb} MB</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}

function Workers({ workers }) {
  return (
    <section>
      <h2>Workers</h2>
      <table>
        <thead>
          <tr>
            <th>Name</th><th>Dept</th><th>Status</th><th>Slots</th>
            <th>CPU reserved / offer</th><th>Mem reserved / offer</th>
            <th>Measured CPU</th><th>Measured mem</th><th>Last heartbeat</th>
          </tr>
        </thead>
        <tbody>
          {workers.map((w) => (
            <tr key={w.name}>
              <td>{w.name}<div className="sub">{w.hostname}</div></td>
              <td>{w.department}</td>
              <td><Badge value={w.status} /></td>
              <td>{w.runningTasks} / {w.maxTasks}</td>
              <td><Bar value={w.reservedCpuMillis} max={w.offerCpuMillis} /> {w.reservedCpuMillis} / {w.offerCpuMillis} m</td>
              <td><Bar value={w.reservedMemMb} max={w.offerMemMb} /> {w.reservedMemMb} / {w.offerMemMb} MB</td>
              <td>{w.status === 'OFFLINE' ? '-' : w.cpuUsedMillis + ' m'}</td>
              <td>{w.status === 'OFFLINE' ? '-' : w.memUsedMb + ' MB'}</td>
              <td>{w.lastHeartbeat ? secondsSince(w.lastHeartbeat) + ' s ago' : '-'}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}

function SubmitForm({ onSubmitted }) {
  const [type, setType] = useState('STRESS')
  const [form, setForm] = useState({ name: 'demo', cpu: 400, mem: 400, priority: 2, timeout: 120, retries: 1 })
  const [params, setParams] = useState(DEFAULT_PARAMS.STRESS)
  const [count, setCount] = useState(1)
  const [file, setFile] = useState(null)
  const [msg, setMsg] = useState('')

  const set = (k) => (e) => setForm({ ...form, [k]: e.target.value })

  async function submit(e) {
    e.preventDefault()
    setMsg('')
    let parameters
    try {
      parameters = JSON.parse(params || '{}')
    } catch {
      setMsg('Parameters must be valid JSON')
      return
    }
    const task = {
      name: form.name,
      type,
      requiredCpuMillis: Number(form.cpu),
      requiredMemMb: Number(form.mem),
      priority: Number(form.priority),
      timeoutSec: Number(form.timeout),
      maxRetries: Number(form.retries),
      parameters,
    }
    try {
      const ids = []
      for (let i = 0; i < count; i++) {
        const r = await api.submitTask(task, NEEDS_FILE.includes(type) ? file : null)
        ids.push(`#${r.id} ${r.status}`)
      }
      setMsg('Submitted ' + ids.join(', '))
      onSubmitted()
    } catch (err) {
      setMsg('Error: ' + err.message)
    }
  }

  return (
    <section>
      <h2>Submit a task</h2>
      <form onSubmit={submit} className="form">
        <label>Type
          <select value={type} onChange={(e) => { setType(e.target.value); setParams(DEFAULT_PARAMS[e.target.value]) }}>
            {TYPES.map((t) => <option key={t}>{t}</option>)}
          </select>
        </label>
        <label>Name<input value={form.name} onChange={set('name')} /></label>
        <label>CPU (m)<input type="number" value={form.cpu} onChange={set('cpu')} /></label>
        <label>Memory (MB)<input type="number" value={form.mem} onChange={set('mem')} /></label>
        <label>Priority (3 = urgent)
          <select value={form.priority} onChange={set('priority')}><option>1</option><option>2</option><option>3</option></select>
        </label>
        <label>Timeout (s)<input type="number" value={form.timeout} onChange={set('timeout')} /></label>
        <label>Retries<input type="number" value={form.retries} onChange={set('retries')} /></label>
        <label className="wide">Parameters (JSON)<input value={params} onChange={(e) => setParams(e.target.value)} /></label>
        {NEEDS_FILE.includes(type) && (
          <label className="wide">Input file<input type="file" onChange={(e) => setFile(e.target.files[0])} /></label>
        )}
        <label>How many<input type="number" min="1" max="20" value={count} onChange={(e) => setCount(Number(e.target.value))} /></label>
        <button type="submit">Submit</button>
      </form>
      {msg && <p className="msg">{msg}</p>}
    </section>
  )
}

function Tasks({ tasks, deptNames, selected, onSelect }) {
  return (
    <section>
      <h2>Tasks</h2>
      <table className="clickable">
        <thead>
          <tr>
            <th>#</th><th>Name</th><th>Type</th><th>Dept</th><th>Status</th><th>Worker</th>
            <th>Attempt</th><th>Resources</th><th>Prio</th><th>Duration</th>
          </tr>
        </thead>
        <tbody>
          {tasks.map((t) => (
            <tr key={t.id} className={selected === t.id ? 'selected' : ''} onClick={() => onSelect(t.id)}>
              <td>{t.id}</td>
              <td>{t.name}</td>
              <td>{t.type}</td>
              <td>{deptNames[t.departmentId] || t.departmentId}</td>
              <td><Badge value={t.status} /></td>
              <td>{t.workerId || '-'}</td>
              <td>{t.attempt}</td>
              <td>{t.requiredCpuMillis} m / {t.requiredMemMb} MB</td>
              <td>{t.priority}</td>
              <td>{taskDuration(t)}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </section>
  )
}

function Details({ task }) {
  const [events, setEvents] = useState([])
  useEffect(() => {
    if (!task) return
    let alive = true
    const load = () => api.getEvents(task.id).then((e) => alive && setEvents(e)).catch(() => {})
    load()
    const id = setInterval(load, 2000)
    return () => {
      alive = false
      clearInterval(id)
    }
  }, [task && task.id])

  if (!task) return null
  return (
    <section>
      <h2>Task #{task.id}: events and scheduler decisions</h2>
      {['SUBMITTED', 'PENDING', 'SCHEDULED', 'RUNNING', 'LOST'].includes(task.status) && (
        <p><button onClick={() => api.cancelTask(task.id)}>Cancel task</button></p>
      )}
      {task.resultFileId && <p><button onClick={() => api.downloadResult(task.id)}>Download result</button></p>}
      <ul className="events">
        {events.map((e) => (
          <li key={e.id} className={e.eventType === 'DECISION' ? 'decision' : ''}>
            <span className="time">{new Date(e.createdAt).toLocaleTimeString()}</span>
            <b>{e.eventType}</b> <span className="sub">attempt {e.attempt}</span> {e.message}
          </li>
        ))}
      </ul>
    </section>
  )
}

function Login({ onLogin }) {
  const [username, setUsername] = useState('alice')
  const [password, setPassword] = useState('alice')
  const [err, setErr] = useState('')

  async function submit(e) {
    e.preventDefault()
    setErr('')
    try {
      onLogin(await api.login(username, password))
    } catch (e) {
      setErr(e.message)
    }
  }

  return (
    <main>
      <header><h1>Distributed Resource Marketplace</h1></header>
      <section>
        <h2>Sign in</h2>
        <form onSubmit={submit} className="form two">
          <label>Username<input value={username} onChange={(e) => setUsername(e.target.value)} autoFocus /></label>
          <label>Password<input type="password" value={password} onChange={(e) => setPassword(e.target.value)} /></label>
          <button type="submit">Sign in</button>
        </form>
        <p className="sub">Dev accounts: admin, alice, bob, carol — password = username.</p>
        {err && <p className="error">{err}</p>}
      </section>
    </main>
  )
}

function Dashboard({ profile, onLogout }) {
  const [workers, wErr] = usePolling(api.getWorkers, 2000, [])
  const [tasks] = usePolling(api.getTasks, 2000, [])
  const [overview] = usePolling(api.getOverview, 2000, null)
  const [policy] = usePolling(api.getPolicy, 2000, null)
  const [selected, setSelected] = useState(null)

  const deptNames = {}
  if (overview) overview.departments.forEach((d) => (deptNames[d.departmentId] = d.name))
  const selectedTask = tasks.find((t) => t.id === selected) || null
  const isAdmin = profile.role === 'ADMIN'

  return (
    <main>
      <header>
        <h1>Distributed Resource Marketplace</h1>
        <div className="header-side">
          {policy && (
            <label className="policy">Scheduling policy
              <select value={policy.active} disabled={!isAdmin} title={isAdmin ? '' : 'ADMIN only'}
                      onChange={(e) => api.setPolicy(e.target.value)}>
                {policy.available.map((p) => <option key={p}>{p}</option>)}
              </select>
            </label>
          )}
          <span className="sub">{profile.role} · dept {profile.departmentId}</span>
          <button onClick={onLogout}>Sign out</button>
        </div>
      </header>
      {wErr && <p className="error">Cannot reach the coordinator: {wErr}</p>}
      <Overview overview={overview} />
      <Workers workers={workers} />
      <SubmitForm onSubmitted={() => {}} />
      <Tasks tasks={tasks} deptNames={deptNames} selected={selected} onSelect={setSelected} />
      <Details task={selectedTask} />
    </main>
  )
}

export default function App() {
  const [profile, setProfile] = useState(api.getProfile)

  useEffect(() => {
    const onLogout = () => setProfile(null)
    window.addEventListener(api.LOGOUT_EVENT, onLogout)
    return () => window.removeEventListener(api.LOGOUT_EVENT, onLogout)
  }, [])

  if (!api.getToken() || !profile) {
    return <Login onLogin={(session) => setProfile({ role: session.role, departmentId: session.departmentId })} />
  }
  return <Dashboard profile={profile} onLogout={() => { api.logout(); setProfile(null) }} />
}

// The policy is read once and re-read after a change (it only changes when somebody changes it).
function usePolicy() {
  const [policy, setPolicy] = useState(null)
  const [error, setError] = useState(null)
  const load = () => api.getPolicy().then(setPolicy).catch((e) => setError(e.message))
  useEffect(() => {
    load()
  }, [])
  return [policy, error, load]
}
