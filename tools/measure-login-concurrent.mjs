// Inicios de sesión simultáneos y primera pantalla de uso (pizarra compartida) en un contenedor lento.
//
//   node tools/measure-login-concurrent.mjs <psql.exe> <db-port> <http-port> <output-dir> [rounds=5] [groups=2,3] [pauseSeconds=5]
//
// Lo invoca tools/measure-login-slow.py contra un backend ya arrancado y una copia desechable del fixture ficticio
// (Fictitious A, clase CHEM, alumnos green-roster-*, docente runtime-teacher-a).
// Preparación (fuera de lo medido): el docente inicia sesión, crea una pizarra y abre su canal STOMP.
// Medido, por ronda y por tamaño de grupo N (alumnos distintos en cada ronda, para no consumir el límite por cuenta):
//   1. N inicios de sesión lanzados en el mismo instante (tiempo de cada uno, estado HTTP y código de error);
//   2. cada alumno que entró usa la pantalla de pizarra: se une, abre su canal STOMP y lee el estado;
//   3. el docente dibuja un trazo y se mide cuánto tarda en llegar a cada alumno.
// Ninguna operación se reintenta: un fallo se registra tal cual, con su estado HTTP o su causa.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const [psql, dbPort, httpPort, output, roundsArg = '5', groupsArg = '2,3', pauseArg = '5'] = process.argv.slice(2);
const rounds = Number(roundsArg), pause = Number(pauseArg) * 1000;
const groups = groupsArg.split(',').map(Number);
assert(/^\d{4,5}$/.test(dbPort) && /^\d{4,5}$/.test(httpPort));
assert(Number.isInteger(rounds) && rounds >= 1 && rounds <= 10);
assert(groups.every(n => Number.isInteger(n) && n >= 1 && n <= 5));
const origin = `http://127.0.0.1:${httpPort}`;
const PASSWORD = 'FictitiousRuntime-2026!';
const channels = new Set();

function sql(query) {
  return execFileSync(psql, ['-h', '127.0.0.1', '-p', dbPort, '-U', 't12_runtime_local',
    '-d', 'chemicallab_t12_runtime_test', '-XqtA', '-v', 'ON_ERROR_STOP=1', '-c', query],
  { encoding: 'utf8', windowsHide: true }).trim();
}

/** Devuelve siempre un registro, también cuando falla: nunca lanza. */
async function call(path, token, body, timeout = 60000) {
  const method = body === undefined ? 'GET' : 'POST';
  const began = performance.now();
  const record = { path: path.replace(/\/\d+/g, '/:id'), method };
  try {
    const response = await fetch(`${origin}/api${path}`, {
      method, signal: AbortSignal.timeout(timeout),
      headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}),
        ...(method === 'POST' ? { 'Content-Type': 'application/json', 'Idempotency-Key': randomUUID() } : {}) },
      body: method === 'POST' ? JSON.stringify(body) : undefined,
    });
    const text = await response.text();
    record.status = response.status;
    try { record.body = text ? JSON.parse(text) : null; } catch { record.body = null; }
    record.code = record.body?.code ?? null;
  } catch (error) {
    record.status = 0;
    record.code = error.name;
  }
  record.ms = Math.round(performance.now() - began);
  return record;
}

function connect(token, ids, board, role) {
  const target = `/institutions/${ids[0]}/classes/${ids[1]}/whiteboards/v1/${board}`;
  const socket = new WebSocket(`${origin.replace('http:', 'ws:')}/ws/000/${randomUUID()}/websocket`);
  const state = { ready: false, closed: null, frames: new Map(), began: performance.now(), readyMs: null,
    close: () => socket.close() };
  channels.add(state);
  function send(kind, headers, body = '') {
    const fields = Object.entries(headers).map(([name, value]) => `${name}:${value}`).join('\n');
    socket.send(JSON.stringify([`${kind}\n${fields}\n\n${body}\0`]));
  }
  state.draw = id => send('SEND', { destination: `/app${target}/draw`, 'content-type': 'application/json',
    'client-event-id': id }, JSON.stringify({ eventType: 'SHAPE', tool: 'RECTANGLE', shapeId: `login-${id}`,
    clientEventId: id, points: [{ x: 6, y: 8 }, { x: 31, y: 41 }], color: '#224466', strokeWidth: 4 }));
  socket.addEventListener('close', ({ code }) => { state.closed ??= code; });
  socket.addEventListener('error', () => { state.closed ??= 1006; });
  socket.addEventListener('message', ({ data }) => {
    if (data === 'o') send('CONNECT', { 'accept-version': '1.2', 'heart-beat': '10000,10000',
      Authorization: `Bearer ${token}`, 'board-scope': [...ids, board, role].join('/') });
    if (data.startsWith('c')) state.closed = JSON.parse(data.slice(1))[0];
    if (!data.startsWith('a')) return;
    for (const frame of JSON.parse(data.slice(1))) {
      if (frame.startsWith('CONNECTED')) {
        send('SUBSCRIBE', { destination: '/user/queue/whiteboard-errors', id: 'errors', ack: 'auto' });
        send('SUBSCRIBE', { destination: `/topic${target}`, id: 'board', ack: 'auto' });
        send('SEND', { destination: `/app${target}/ready` });
        const heartbeat = setInterval(() => {
          if (socket.readyState === WebSocket.OPEN) socket.send(JSON.stringify(['\n']));
        }, 10000);
        socket.addEventListener('close', () => clearInterval(heartbeat), { once: true });
      }
      if (frame.startsWith('MESSAGE')) {
        const body = JSON.parse(frame.slice(frame.indexOf('\n\n') + 2).split('\0')[0]);
        if (body.ready && !state.ready) { state.ready = true; state.readyMs = Math.round(performance.now() - state.began); }
        if (body.clientEventId) state.frames.set(body.clientEventId, { body, at: performance.now() });
      }
    }
  });
  return state;
}

async function until(predicate, timeout) {
  const deadline = performance.now() + timeout;
  while (!predicate()) {
    if (performance.now() >= deadline) return false;
    await delay(10);
  }
  return true;
}

const scope = ids => `/institutions/${ids[0]}/classes/${ids[1]}`;
const stats = values => {
  const sorted = [...values].sort((a, b) => a - b);
  return sorted.length ? { n: sorted.length, min: sorted[0], median: sorted[Math.floor((sorted.length - 1) / 2)],
    p90: sorted[Math.min(sorted.length - 1, Math.ceil(.9 * sorted.length) - 1)], max: sorted.at(-1) } : null;
};
const result = { origin, rounds, groups, setup: {}, groupsResult: [], summary: {} };
try {
  const ids = JSON.parse(sql(`select json_build_array(i.id,c.id) from evaluation_runtime.classes c
    join evaluation_runtime.institutions i on i.id=c.institution_id where c.code='CHEM' and i.name='Fictitious A'`));
  const roster = Object.keys(JSON.parse(sql(`select json_object_agg(u.username,e.id) from user_accounts u
    join evaluation_runtime.enrollments e on e.account_id=u.id where e.class_id=${ids[1]} and u.username like 'green-roster-%'`)))
    .sort((l, r) => l.localeCompare(r, undefined, { numeric: true }));
  const needed = groups.reduce((sum, n) => sum + n * rounds, 0);
  assert(roster.length >= needed, `Se necesitan ${needed} alumnos distintos y el fixture tiene ${roster.length}`);
  const login = name => call('/auth/login', null, { usernameOrEmail: name, password: PASSWORD });
  const teacherLogin = await login('runtime-teacher-a');
  result.setup.teacherLogin = { status: teacherLogin.status, code: teacherLogin.code, ms: teacherLogin.ms };
  assert.equal(teacherLogin.status, 200, `El docente no pudo iniciar sesión (${teacherLogin.status} ${teacherLogin.code})`);
  const teacher = teacherLogin.body.token;
  const boards = `${scope(ids)}/whiteboards/v1`;
  const created = await call(`${boards}/teacher`, teacher, { name: 'Inicio de sesión simultáneo' }, 120000);
  assert.equal(created.status, 200, `No se pudo crear la pizarra (${created.status} ${created.code})`);
  const board = created.body.id;
  const tutor = connect(teacher, ids, board, 'teacher');
  assert(await until(() => tutor.ready, 120000), 'El canal del docente no quedó listo');

  let next = 0;
  for (const size of groups) {
    const group = { size, rounds: [] };
    for (let round = 1; round <= rounds; round++) {
      await delay(pause);
      const names = roster.slice(next, next + size); next += size;
      const began = performance.now();
      // Mismo instante: las N peticiones salen antes de esperar ninguna respuesta.
      const logins = await Promise.all(names.map(name => login(name)));
      const row = { round, wallMs: Math.round(performance.now() - began), logins: logins.map(({ status, code, ms }) => ({ status, code, ms })) };
      const open = [];
      await Promise.all(logins.map(async (entry, index) => {
        if (entry.status !== 200) return;
        const token = entry.body.token;
        const began = performance.now();
        const joined = await call(`${boards}/student/${board}/join`, token, {}, 60000);
        const channel = connect(token, ids, board, 'student');
        const ready = await until(() => channel.ready, 60000);
        const state = await call(`${boards}/student/${board}/state`, token, undefined, 60000);
        open.push({ name: names[index], joinStatus: joined.status, joinCode: joined.code, ready, stateStatus: state.status,
          stateCode: state.code, ms: Math.round(performance.now() - began), channel });
      }));
      const receivers = open.filter(o => o.ready && o.joinStatus === 200 && o.stateStatus === 200);
      const id = randomUUID();
      const sent = performance.now();
      tutor.draw(id);
      const delivered = await until(() => receivers.every(o => o.channel.frames.has(id)), 30000);
      row.board = {
        opened: receivers.length, failedToOpen: logins.filter(l => l.status === 200).length - receivers.length,
        openMs: open.map(o => o.ms),
        strokeDelivered: delivered && receivers.length > 0,
        strokeMs: receivers.map(o => o.channel.frames.has(id) ? Math.round(o.channel.frames.get(id).at - sent) : null),
        failures: open.filter(o => !(o.ready && o.joinStatus === 200 && o.stateStatus === 200))
          .map(o => ({ joinStatus: o.joinStatus, joinCode: o.joinCode, ready: o.ready, stateStatus: o.stateStatus, stateCode: o.stateCode })),
      };
      for (const o of open) o.channel.close();
      group.rounds.push(row);
      console.error(`n=${size} ronda ${round}: ${row.logins.map(l => `${l.status}/${l.ms}ms`).join(' ')} · pizarra ${row.board.opened}/${logins.filter(l => l.status === 200).length}`);
    }
    const all = group.rounds.flatMap(r => r.logins);
    group.loginMs = stats(all.map(l => l.ms));
    group.loginOkMs = stats(all.filter(l => l.status === 200).map(l => l.ms));
    group.loginsOk = all.filter(l => l.status === 200).length;
    group.loginsTotal = all.length;
    group.loginFailures = all.filter(l => l.status !== 200).map(({ status, code, ms }) => ({ status, code, ms }));
    group.roundsAllOk = group.rounds.filter(r => r.logins.every(l => l.status === 200) && r.board.failedToOpen === 0 && r.board.strokeDelivered).length;
    group.boardOpenMs = stats(group.rounds.flatMap(r => r.board.openMs));
    group.strokeMs = stats(group.rounds.flatMap(r => r.board.strokeMs).filter(v => v !== null));
    result.groupsResult.push(group);
  }
  result.summary = { ok: true };
} catch (error) {
  result.summary = { ok: false, error: String(error.message).slice(0, 400) };
  process.exitCode = 1;
} finally {
  for (const channel of channels) channel.close();
  writeFileSync(join(output, 'login-concurrente.json'), JSON.stringify(result, null, 2) + '\n');
  console.log(JSON.stringify({ summary: result.summary, setup: result.setup, groups: result.groupsResult.map(g => ({
    size: g.size, loginsOk: `${g.loginsOk}/${g.loginsTotal}`, roundsAllOk: `${g.roundsAllOk}/${g.rounds.length}`, loginMs: g.loginMs,
    boardOpenMs: g.boardOpenMs, strokeMs: g.strokeMs, failures: g.loginFailures })) }));
}
