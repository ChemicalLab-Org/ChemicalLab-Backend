// Sustained load of one fictitious class (criterion 25 of the green-software checklist).
//
//   node tools/measure-class-sustained.mjs <psql.exe> <db-port> <http-port> <output-dir> [students=30] [idleSeconds=60] [loadSeconds=300]
//
// Uses a disposable copy of the prepared fictitious fixture (Fictitious A, class CHEM, green-roster-*).
// Setup (outside the measured phases): the teacher creates a whiteboard, every student joins and opens a
// STOMP channel, one evaluation is published and assigned to every student, each student opens their own
// attempt, and one content item is published and assigned.
// Idle phase: everybody stays connected (heartbeats only).
// Load phase, per student and staggered over the class:
//   - save an answer every 15 s (writes with receipts and audit),
//   - read the assigned content every 30 s and the board state every 30 s,
//   - every 60 s the whole class saves at the same time (teacher asks to save: burst of 30 writes);
// teacher: one stroke every 2 s fanned out to all channels, board detail every 10 s.
// Every operation is recorded with its latency against the 2 s client budget. No retries.
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { setTimeout as delay } from 'node:timers/promises';

const [psql, dbPort, httpPort, output, size = '30', idleArg = '60', loadArg = '300'] = process.argv.slice(2);
const students = Number(size), idleSeconds = Number(idleArg), loadSeconds = Number(loadArg);
assert(/^\d{4,5}$/.test(dbPort) && /^\d{4,5}$/.test(httpPort));
assert(Number.isInteger(students) && students >= 3 && students <= 30);
assert(idleSeconds >= 0 && idleSeconds <= 600 && loadSeconds >= 30 && loadSeconds <= 1800);
const origin = `http://127.0.0.1:${httpPort}`;
const timeoutMs = 2000;
const channels = new Set();
const records = [];
const strokes = [];
const saves = [];
let phase = 'setup';
const marks = {};

function sql(query) {
  return execFileSync(psql, ['-h', '127.0.0.1', '-p', dbPort, '-U', 't12_runtime_local',
    '-d', 'chemicallab_t12_runtime_test', '-XqtA', '-v', 'ON_ERROR_STOP=1', '-c', query],
  { encoding: 'utf8', windowsHide: true }).trim();
}
const command = (fields = {}) => ({ operationId: randomUUID(), ...fields });

async function request(path, token, body, expected = 200, timeout = timeoutMs) {
  const method = body === undefined ? 'GET' : 'POST';
  const response = await fetch(`${origin}/api${path}`, {
    method, signal: AbortSignal.timeout(timeout),
    headers: { ...(token ? { Authorization: `Bearer ${token}` } : {}),
      ...(method === 'POST' ? { 'Content-Type': 'application/json', 'Idempotency-Key': randomUUID() } : {}) },
    body: method === 'POST' ? JSON.stringify(body) : undefined,
  });
  const text = await response.text();
  assert.equal(response.status, expected, `${method} ${path} → ${response.status} ${text.slice(0, 160)}`);
  return text ? JSON.parse(text) : null;
}
const setup = (path, token, body, expected) => request(path, token, body, expected, 30000);

async function measured(kind, work) {
  const record = { kind, at: Date.now(), phase };
  const began = performance.now();
  records.push(record);
  try {
    await work(record);
    record.outcome = 'ok';
  } catch (error) {
    record.outcome = error.name === 'TimeoutError' ? 'timedOut' : 'failed';
    record.reason = String(error.message).slice(0, 200);
  } finally {
    record.ms = performance.now() - began;
  }
}

async function until(predicate, name, timeout = timeoutMs) {
  const deadline = performance.now() + timeout;
  while (!predicate()) {
    if (performance.now() >= deadline) throw new DOMException(name, 'TimeoutError');
    await delay(10);
  }
}

function connect(token, ids, board, role) {
  const target = `/institutions/${ids[0]}/classes/${ids[1]}/whiteboards/v1/${board}`;
  const socket = new WebSocket(`${origin.replace('http:', 'ws:')}/ws/000/${randomUUID()}/websocket`);
  const state = { ready: false, closed: null, frames: new Map(), close: () => socket.close() };
  channels.add(state);
  function send(kind, headers, body = '') {
    const fields = Object.entries(headers).map(([name, value]) => `${name}:${value}`).join('\n');
    socket.send(JSON.stringify([`${kind}\n${fields}\n\n${body}\0`]));
  }
  state.draw = id => send('SEND', { destination: `/app${target}/draw`, 'content-type': 'application/json',
    'client-event-id': id }, JSON.stringify({ eventType: 'SHAPE', tool: 'RECTANGLE', shapeId: `class-${id}`,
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
        if (body.ready) state.ready = true;
        if (body.clientEventId) state.frames.set(body.clientEventId, body);
      }
    }
  });
  return state;
}

const scope = ids => `/institutions/${ids[0]}/classes/${ids[1]}`;
let summary;
try {
  // A disposable container database reports its container address; CL_EXPECTED_DB_ADDR states it explicitly.
  assert.equal(sql("select current_database()||'/'||host(inet_server_addr())"),
    `chemicallab_t12_runtime_test/${process.env.CL_EXPECTED_DB_ADDR ?? '127.0.0.1'}`);
  const ids = JSON.parse(sql(`select json_build_array(i.id,c.id) from evaluation_runtime.classes c
    join evaluation_runtime.institutions i on i.id=c.institution_id where c.code='CHEM' and i.name='Fictitious A'`));
  const roster = JSON.parse(sql(`select json_object_agg(u.username,e.id) from user_accounts u
    join evaluation_runtime.enrollments e on e.account_id=u.id where e.class_id=${ids[1]} and u.username like 'green-roster-%'`));
  const names = Object.keys(roster).sort((l, r) => l.localeCompare(r, undefined, { numeric: true })).slice(0, students);
  assert.equal(names.length, students, 'Prepare the synthetic roster first (prepare-local-class.sql)');
  const login = async name => (await setup('/auth/login', null, { usernameOrEmail: name, password: 'FictitiousRuntime-2026!' })).token;
  const teacher = await login('runtime-teacher-a');
  const boards = `${scope(ids)}/whiteboards/v1`;
  const board = (await setup(`${boards}/teacher`, teacher, { name: 'Clase ficticia sostenida' })).id;
  const tutor = connect(teacher, ids, board, 'teacher');
  await until(() => tutor.ready, 'teacher ready', 30000);

  const root = `${scope(ids)}/evaluation-authoring/NEW/v1/evaluations`;
  const payload = { resource: { title: 'Evaluación ficticia de clase', max_attempts: 1, question_display_mode: 'ALL_AT_ONCE' },
    questions: [{ id: 1, question_text: 'Elige A', question_type: 'MULTIPLE_CHOICE', required: true, points: 1 }],
    options: [{ id: 1, question_id: 1, option_text: 'A', correct: true }, { id: 2, question_id: 1, option_text: 'B', correct: false }] };
  const { evaluationId, revisionId } = await setup(root, teacher, command({ payload }));
  const revision = `${root}/${evaluationId}/revisions/${revisionId}`;
  const { version } = await setup(`${revision}/publish`, teacher, command({ expectedVersion: 1 }));
  const { deliveryId } = await setup(`${revision.replace('evaluation-authoring', 'evaluation-assignments')}/deliveries`, teacher,
    command({ expectedRevisionVersion: version, enrollmentIds: names.map(name => roster[name]),
      startsAt: new Date(Date.now() - 10000).toISOString(), dueAt: new Date(Date.now() + 3600000).toISOString() }));
  const execution = `${scope(ids)}/evaluation-execution/NEW/v1/evaluations/${evaluationId}/deliveries/${deliveryId}/revisions/${revisionId}`;

  const library = `${scope(ids)}/contents/NEW/v1/library`;
  const draft = await setup(library, teacher, command({ text: { title: 'Material ficticio de clase', category: 'Química',
    explanation: 'Contenido sintético de carga sostenida', links: [{ title: 'Lectura', url: 'https://example.invalid/material' }] } }));
  const contentRevision = `${library}/${draft.contentId}/revisions/${draft.revisionId}`;
  const published = await setup(`${contentRevision}/publish`, teacher, command({ version: draft.version }));
  const assigned = await setup(`${contentRevision}/assign`, teacher, command({ version: published.version }));
  const material = `${scope(ids)}/contents/NEW/v1/assigned/${assigned.deliveryId}/contents/${assigned.contentId}/revisions/${assigned.revisionId}`;

  const pupils = [];
  for (const name of names) {
    const token = await login(name);
    await setup(`${boards}/student/${board}/join`, token, {});
    const channel = connect(token, ids, board, 'student');
    await until(() => channel.ready, 'student ready', 30000);
    const { attemptId } = await setup(`${execution}/own-attempts`, token, command());
    const answers = `${execution}/own-attempts/${attemptId}/answers`;
    await setup(material, token);
    await setup(`${boards}/student/${board}/state`, token);
    await setup(answers, token, command({ answer: { revisionId, questionId: 1, selectedOptionId: 1 } }));
    pupils.push({ name, token, channel, answers });
  }
  await setup(`${boards}/teacher/${board}`, teacher);

  const save = (pupil, step) => measured('answer-save', async record => {
    const body = command({ answer: { revisionId, questionId: 1, selectedOptionId: 1 + step % 2 } });
    const receipt = await request(pupil.answers, pupil.token, body);
    assert.equal(receipt.operationId, body.operationId);
    record.operationId = body.operationId;
    saves.push(body.operationId);
  });
  const read = (kind, path, token) => measured(kind, () => request(path, token));
  const stroke = () => measured('stomp-stroke-fanout', async record => {
    const id = randomUUID();
    const expected = [tutor, ...pupils.map(p => p.channel)];
    record.recipients = expected.length;
    tutor.draw(id);
    try {
      await until(() => {
        const reply = tutor.frames.get(id);
        if (reply?.code && !Number.isSafeInteger(reply.revision)) throw new Error(`stroke rejected: ${reply.code}`);
        return expected.every(channel => Number.isSafeInteger(channel.frames.get(id)?.revision));
      }, 'fan-out');
    } finally {
      record.delivered = expected.filter(channel => Number.isSafeInteger(channel.frames.get(id)?.revision)).length;
      for (const channel of expected) channel.frames.delete(id);
    }
    strokes.push(id);
  });

  phase = 'idle';
  marks.idleStart = Date.now();
  await delay(idleSeconds * 1000);
  marks.idleEnd = Date.now();

  phase = 'load';
  marks.loadStart = Date.now();
  const start = performance.now();
  const pending = new Set();
  const launch = promise => { pending.add(promise); promise.finally(() => pending.delete(promise)); };
  // Event schedule in 500 ms ticks.
  const ticks = loadSeconds * 2;
  for (let tick = 0; tick < ticks; tick++) {
    await delay(Math.max(0, start + tick * 500 - performance.now()));
    const second = tick / 2;
    if (tick % 4 === 0) launch(stroke());
    if (tick % 20 === 0) launch(read('teacher-board-detail', `${boards}/teacher/${board}`, teacher));
    if (tick > 0 && tick % 120 === 0) {
      marks.bursts = [...(marks.bursts ?? []), Date.now()];
      pupils.forEach(pupil => launch(save(pupil, tick)));
      continue;
    }
    pupils.forEach((pupil, index) => {
      const offset = index * 2 % 60; // staggered phase per student, in ticks
      if ((tick + offset) % 30 === 0) launch(save(pupil, tick));
      if ((tick + offset) % 60 === 10) launch(read('content-read', material, pupil.token));
      if ((tick + offset) % 60 === 40) launch(read('board-state', `${boards}/student/${board}/state`, pupil.token));
    });
    void second;
  }
  await Promise.allSettled([...pending]);
  marks.loadEnd = Date.now();

  phase = 'verify';
  const persisted = Number(sql(`select count(*) from evaluation_runtime.operations o join system_logs l on l.id=o.audit_id
    where o.operation_id in (${saves.map(id => `'${id}'`).join(',') || "'00000000-0000-0000-0000-000000000000'"})
      and l.correlation_id=o.operation_id and l.outcome='SUCCESS'`));
  const state = await setup(`${boards}/teacher/${board}/state`, teacher);
  summary = { ok: true, persistedSaves: persisted, acknowledgedSaves: saves.length, strokes: strokes.length,
    boardRevision: state.revision, channelsClosed: [...channels].filter(c => c.closed !== null).length };
} catch (error) {
  summary = { ok: false, phase, error: String(error.message).slice(0, 300) };
  process.exitCode = 1;
} finally {
  for (const channel of channels) channel.close();
  const load = records.filter(r => r.phase === 'load');
  const kinds = {};
  for (const r of load) (kinds[r.kind] ??= []).push(r);
  const pct = (sorted, p) => sorted.length ? sorted[Math.min(sorted.length - 1, Math.ceil(p * sorted.length) - 1)] : null;
  const stats = Object.fromEntries(Object.entries(kinds).map(([kind, rows]) => {
    const ms = rows.map(r => r.ms).sort((a, b) => a - b);
    return [kind, { count: rows.length, ok: rows.filter(r => r.outcome === 'ok').length,
      failed: rows.filter(r => r.outcome === 'failed').length, timedOut: rows.filter(r => r.outcome === 'timedOut').length,
      medianMs: pct(ms, .5), p95Ms: pct(ms, .95), p99Ms: pct(ms, .99), maxMs: ms.at(-1), over2s: ms.filter(v => v > 2000).length }];
  }));
  const result = { students, teachers: 1, idleSeconds, loadSeconds, clientTimeoutMs: timeoutMs, marks, summary, stats,
    operations: load.length, failures: load.filter(r => r.outcome !== 'ok').slice(0, 50), records };
  writeFileSync(join(output, 'class.json'), JSON.stringify(result, null, 2) + '\n');
  console.log(JSON.stringify({ marks, summary, stats }));
}
