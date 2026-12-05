// Verificación HTTP del panel docente multicolegio sobre una base desechable sembrada con
// tools/panel-docente-demo.sql y closures-v1.sql instalado.
// Uso: node tools/verify-panel-docente-runtime.mjs <origen-api> <psql> <puerto-db> <base> <rol> <salida.json>
import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import { writeFileSync } from 'node:fs';

const [origin, psql, port, database, role, output] = process.argv.slice(2);
assert(origin && psql && /^\d+$/.test(port) && database === 'chemicallab_panel_docente_test' && output);
assert.equal(new URL(origin).hostname, '127.0.0.1');
const password = 'Ficticia-Docente-2026!';
const sqlArgs = ['-XAtq', '-v', 'ON_ERROR_STOP=1', '-h', '127.0.0.1', '-p', port, '-U', role, '-d', database];
const checks = [];
const env = { ...process.env, PGCLIENTENCODING: 'UTF8' };
const sql = statement => execFileSync(psql, [...sqlArgs, '-c', statement], { encoding: 'utf8', env }).trim();
function rejected(statement, reason) {
  const result = spawnSync(psql, [...sqlArgs, '-c', statement], { encoding: 'utf8', env });
  assert.notEqual(result.status, 0, statement);
  assert.match(result.stderr, reason);
}
function checked(label) {
  checks.push(label);
  console.log('✓ ' + label);
  writeFileSync(output, JSON.stringify({ origin, checks }, null, 2));
}
async function http(method, path, token, body, status = 200) {
  const response = await fetch(origin + '/api' + path, {
    method, headers: { ...(token ? { Authorization: 'Bearer ' + token } : {}), ...(body ? { 'Content-Type': 'application/json' } : {}) },
    body: body && JSON.stringify(body), signal: AbortSignal.timeout(30000),
  });
  const text = await response.text();
  if (response.status !== status) assert.fail(`${method} ${path}: esperado ${status}, recibido ${response.status} ${text}`);
  return text ? JSON.parse(text) : null;
}
const get = (path, token, status) => http('GET', path, token, undefined, status);
const post = (path, token, body, status) => http('POST', path, token, body, status);
const put = (path, token, body, status) => http('PUT', path, token, body, status);
const login = async username => (await post('/auth/login', null, { usernameOrEmail: username, password })).token;
const id = statement => Number(sql(statement));

const multi = await login('docente.multi');
const foreign = await login('docente.ajeno');
const pupil = await login('alumna.andino.a1');
const andino = id("select id from evaluation_runtime.institutions where name like 'Colegio Andino%'");
const pacifico = id("select id from evaluation_runtime.institutions where name like 'Colegio Pac%'");
const classId = (school, code) => id(`select id from evaluation_runtime.classes where institution_id=${school} and code='${code}'`);
const andinoA = classId(andino, 'A'), andinoB = classId(andino, 'B'), pacificoA = classId(pacifico, 'A'), pacificoB = classId(pacifico, 'B');
const base = (school, clazz) => `/institutions/${school}/classes/${clazz}`;

// 1. Multicolegio: las mismas herramientas funcionan en ambos colegios; el estado del tercero se informa.
const roles = await get('/institution-administration/v1/roles', multi);
assert.equal(roles.teacher, true);
assert.deepEqual(roles.schools.map(s => s.status), ['ACTIVE', 'ACTIVE', 'SUSPENDED']);
for (const [school, clazz] of [[andino, andinoA], [andino, andinoB], [pacifico, pacificoA], [pacifico, pacificoB]]) {
  assert.equal((await get(base(school, clazz) + '/roster/v1', multi)).students, 2);
  assert.equal((await get(base(school, clazz) + '/roster/v1/students', multi)).items.length, 2);
}
checked('Un docente con dos colegios consulta la matrícula de sus cuatro secciones y ve el colegio suspendido como SUSPENDED');
const student = (await get(base(pacifico, pacificoB) + '/roster/v1/students', multi)).items[0];
await post(base(pacifico, pacificoB) + `/roster/v1/students/${student.enrollmentId}/temporary-password`, multi,
  { operationId: randomUUID(), temporaryPassword: 'Temporal-Ficticia-2026!' });
await post(base(pacifico, pacificoA) + `/roster/v1/students/${student.enrollmentId}/temporary-password`, multi,
  { operationId: randomUUID(), temporaryPassword: 'Temporal-Ficticia-2026!' }, 403);
await post(base(pacifico, pacificoA) + '/roster/v1/username-availability', foreign, { username: 'libre.ficticio' }, 403);
checked('El restablecimiento funciona en el segundo colegio y rechaza una matrícula de otra sección o un docente ajeno');

// 2. Evaluación: crear, publicar, asignar, retirar y archivar con permisos por colegio y sección.
const payload = title => ({
  resource: { title, max_attempts: 2, question_display_mode: 'ALL_AT_ONCE', track_tab_exit: true, allow_periodic_table: true },
  questions: [{ id: 1, question_text: '¿Símbolo del sodio?', question_type: 'MULTIPLE_CHOICE', points: 2, order_index: 0, required: true, active: true }],
  options: [{ id: 1, question_id: 1, option_text: 'Na', order_index: 0, correct: true, active: true },
    { id: 2, question_id: 1, option_text: 'So', order_index: 1, correct: false, active: true }],
});
const authoring = (school, clazz) => base(school, clazz) + '/evaluation-authoring/NEW/v1/evaluations';
async function published(school, clazz, title) {
  const draft = await post(authoring(school, clazz), multi, { operationId: randomUUID(), payload: payload(title) });
  const read = await get(`${authoring(school, clazz)}/${draft.evaluationId}/revisions/${draft.revisionId}`, multi);
  assert.equal(read.payload.resource.track_tab_exit, true);
  const done = await post(`${authoring(school, clazz)}/${draft.evaluationId}/revisions/${draft.revisionId}/publish`, multi,
    { operationId: randomUUID(), expectedVersion: draft.version });
  return { ...draft, version: done.version };
}
async function assigned(school, clazz, evaluation, minutes = 60) {
  const enrollments = (await get(base(school, clazz) + '/evaluation-catalog/NEW/v1/enrollments', multi)).items.map(e => e.enrollmentId);
  return post(`${base(school, clazz)}/evaluation-assignments/NEW/v1/evaluations/${evaluation.evaluationId}/revisions/${evaluation.revisionId}/deliveries`,
    multi, { operationId: randomUUID(), expectedRevisionVersion: evaluation.version, startsAt: new Date(Date.now() - 60000).toISOString(),
      dueAt: new Date(Date.now() + minutes * 60000).toISOString(), enrollmentIds: enrollments });
}
const quiz = await published(andino, andinoA, 'Tabla periódica ficticia');
const delivery = await assigned(andino, andinoA, quiz);
const catalog = base(andino, andinoA) + '/evaluation-catalog/NEW/v1';
const execution = `${base(andino, andinoA)}/evaluation-execution/NEW/v1/evaluations/${quiz.evaluationId}/deliveries/${delivery.deliveryId}/revisions/${quiz.revisionId}`;
assert.deepEqual((await get(catalog + '/own-deliveries', pupil)).items.map(d => d.deliveryId), [delivery.deliveryId]);
const attempt = await post(execution + '/own-attempts', pupil, { operationId: randomUUID() });
checked('La evaluación conserva seguimiento de pestañas y herramientas, se publica, se asigna y el estudiante inicia un intento');

const rows = (await get(base(andino, andinoA) + '/evaluation-catalog/NEW/v1/deliveries', multi)).items;
assert.equal(rows.length, 1);
assert.equal(rows[0].canWithdraw, true);
assert.equal(rows[0].recipients, 2);
assert.equal(rows[0].attempts, 1);
await get(base(andino, andinoA) + '/evaluation-catalog/NEW/v1/deliveries', foreign, 403);
await get(base(pacifico, pacificoB) + '/evaluation-catalog/NEW/v1/deliveries', foreign);
const withdrawPath = (school, clazz) => `${base(school, clazz)}/evaluation-assignments/NEW/v1/evaluations/${quiz.evaluationId}/revisions/${quiz.revisionId}/deliveries/${delivery.deliveryId}/withdraw`;
await post(withdrawPath(pacifico, pacificoB), foreign, { operationId: randomUUID() }, 403);
await post(withdrawPath(andino, andinoA), foreign, { operationId: randomUUID() }, 403);
await post(withdrawPath(andino, andinoB), multi, { operationId: randomUUID() }, 403);
await post(withdrawPath(pacifico, pacificoA), multi, { operationId: randomUUID() }, 403);
await post(withdrawPath(andino, andinoA), multi, { operationId: randomUUID(), extra: true }, 400);
checked('Retirar rechaza otro colegio, otra sección y un docente sin asignación (403) y cuerpos inválidos (400)');

const key = randomUUID();
const withdrawn = await post(withdrawPath(andino, andinoA), multi, { operationId: key });
assert.equal(withdrawn.kind, 'WITHDRAW');
assert.deepEqual(await post(withdrawPath(andino, andinoA), multi, { operationId: key }), withdrawn);
await post(withdrawPath(andino, andinoA), multi, { operationId: randomUUID() }, 409);
assert.equal(sql(`select count(*) from system_logs where correlation_id='${key}' and action='WITHDRAW_NEW_DELIVERY'
  and outcome='SUCCESS' and target_type='ContextResolution' and target_id=${quiz.evaluationId}`), '1');
assert.equal(sql(`select count(*) from evaluation_runtime.operations o join evaluation_runtime.closures c on c.operation_id=o.operation_id
  where o.operation_id='${key}' and o.audit_id is not null and c.kind='WITHDRAW' and c.delivery_id=${delivery.deliveryId}`), '1');
checked('Retirar es idempotente, deja recibo y auditoría en la misma transacción y una segunda orden distinta responde 409');

// T05: el intento en curso conserva su ventana; no se admite un inicio nuevo.
const deliveries = (await get(catalog + '/own-deliveries', pupil)).items;
assert.deepEqual(deliveries.map(d => d.deliveryId), [delivery.deliveryId]);
await post(execution + '/own-attempts/' + attempt.attemptId + '/answers', pupil, { operationId: randomUUID(),
  answer: { revisionId: quiz.revisionId, questionId: 1, selectedOptionId: 1 } });
await post(execution + '/own-attempts/' + attempt.attemptId + '/submit', pupil, { operationId: randomUUID(), answers: [] });
await post(execution + '/own-attempts', pupil, { operationId: randomUUID() }, 403);
const other = await login('alumno.andino.a2');
assert.deepEqual((await get(catalog + '/own-deliveries', other)).items, []);
await get(execution, other, 403);
checked('Tras el retiro el intento en curso guarda y se envía en su plazo; no hay inicios nuevos y quien no empezó deja de verla');

// Archivar evaluaciones.
const archivable = await published(andino, andinoB, 'Enlaces ficticios');
const second = await assigned(andino, andinoB, archivable);
let revisions = (await get(base(andino, andinoB) + '/evaluation-catalog/NEW/v1/revisions', multi)).items;
assert.equal(revisions.find(r => r.evaluationId === archivable.evaluationId).canArchive, true);
const archive = `${authoring(andino, andinoB)}/${archivable.evaluationId}/archive`;
await post(`${authoring(pacifico, pacificoB)}/${archivable.evaluationId}/archive`, foreign, { operationId: randomUUID() }, 403);
await post(`${authoring(pacifico, pacificoA)}/${archivable.evaluationId}/archive`, multi, { operationId: randomUUID() }, 403);
const archiveKey = randomUUID();
await post(archive, multi, { operationId: archiveKey });
await post(archive, multi, { operationId: randomUUID() }, 409);
revisions = (await get(base(andino, andinoB) + '/evaluation-catalog/NEW/v1/revisions', multi)).items;
const archivedRow = revisions.find(r => r.evaluationId === archivable.evaluationId);
assert.deepEqual([archivedRow.archived, archivedRow.canEdit, archivedRow.canAssign, archivedRow.canArchive, archivedRow.canCreateSuccessor],
  [true, false, false, false, false]);
// El servidor rechaza los comandos sobre lo archivado, no solo oculta las acciones.
const archivedRevision = `${authoring(andino, andinoB)}/${archivable.evaluationId}/revisions/${archivable.revisionId}`;
await post(archivedRevision + '/successor', multi, { operationId: randomUUID(), expectedVersion: archivable.version }, 409);
const enrollmentsA = (await get(base(andino, andinoA) + '/evaluation-catalog/NEW/v1/enrollments', multi)).items.map(e => e.enrollmentId);
await post(`${base(andino, andinoA)}/evaluation-assignments/NEW/v1/evaluations/${archivable.evaluationId}/revisions/${archivable.revisionId}/deliveries`,
  multi, { operationId: randomUUID(), expectedRevisionVersion: archivable.version, startsAt: new Date(Date.now() - 60000).toISOString(),
    dueAt: new Date(Date.now() + 3600000).toISOString(), enrollmentIds: enrollmentsA }, 409);
const pupilB = await login('alumna.andino.b1');
assert.deepEqual((await get(base(andino, andinoB) + '/evaluation-catalog/NEW/v1/own-deliveries', pupilB)).items, []);
const secondExecution = `${base(andino, andinoB)}/evaluation-execution/NEW/v1/evaluations/${archivable.evaluationId}/deliveries/${second.deliveryId}/revisions/${archivable.revisionId}`;
await post(secondExecution + '/own-attempts', pupilB, { operationId: randomUUID() }, 403);
assert.equal(sql(`select count(*) from system_logs where correlation_id='${archiveKey}' and action='ARCHIVE_NEW_AUTHORING'
  and event_type='EVALUATION_ARCHIVED' and outcome='SUCCESS'`), '1');
checked('Archivar exige autoría en la sección de origen, audita, rechaza sucesora, asignación e inicios y oculta la entrega');

// Resumen de resultados por evaluación.
const overview = (await get(base(andino, andinoA) + '/evaluation-catalog/NEW/v1/results-overview', multi)).items;
assert.equal(overview.length, 1);
assert.deepEqual([overview[0].evaluationId, overview[0].attempts, overview[0].recipients], [quiz.evaluationId, 1, 2]);
await get(base(andino, andinoA) + '/evaluation-catalog/NEW/v1/results-overview', foreign, 403);
assert.deepEqual((await get(base(andino, andinoB) + '/evaluation-catalog/NEW/v1/results-overview', multi)).items.map(r => r.archived), [true]);
checked('El resumen por evaluación solo cuenta la sección consultada y rechaza a un docente ajeno');

// 3. Contenidos: archivar y retirar.
const library = (school, clazz) => base(school, clazz) + '/contents/NEW/v1/library';
const text = title => ({ title, category: 'Química', summary: null, explanation: 'Explicación ficticia', formationSteps: [],
  keyPoints: [], examples: [], suggestedActivity: 'Actividad sugerida ficticia', links: [] });
async function contentAssigned(school, clazz, title) {
  const draft = await post(library(school, clazz), multi, { operationId: randomUUID(), text: text(title) });
  const path = `${library(school, clazz)}/${draft.contentId}/revisions/${draft.revisionId}`;
  const done = await post(path + '/publish', multi, { operationId: randomUUID(), version: draft.version });
  const receipt = await post(path + '/assign', multi, { operationId: randomUUID(), version: done.version });
  return { ...receipt };
}
const lesson = await contentAssigned(pacifico, pacificoA, 'Enlace iónico ficticio');
const pupilP = await login('alumna.pacifico.a1');
const assignedPath = base(pacifico, pacificoA) + '/contents/NEW/v1/assigned';
assert.equal((await get(assignedPath + '?after=0', pupilP)).items.length, 1);
const contentRows = (await get(base(pacifico, pacificoA) + '/contents/NEW/v1/deliveries', multi)).items;
assert.equal(contentRows[0].canWithdraw, true);
await get(base(pacifico, pacificoA) + '/contents/NEW/v1/deliveries', foreign, 403);
const withdrawContent = (school, clazz) => `${base(school, clazz)}/contents/NEW/v1/deliveries/${lesson.deliveryId}/withdraw`;
await post(withdrawContent(pacifico, pacificoB), foreign, { operationId: randomUUID() }, 403);
await post(withdrawContent(pacifico, pacificoB), multi, { operationId: randomUUID() }, 403);
const contentKey = randomUUID();
await post(withdrawContent(pacifico, pacificoA), multi, { operationId: contentKey });
await post(withdrawContent(pacifico, pacificoA), multi, { operationId: contentKey });
await post(withdrawContent(pacifico, pacificoA), multi, { operationId: randomUUID() }, 409);
assert.equal((await get(assignedPath + '?after=0', pupilP)).items.length, 0);
await get(`${assignedPath}/${lesson.deliveryId}/contents/${lesson.contentId}/revisions/${lesson.revisionId}`, pupilP, 403);
assert.equal(sql(`select count(*) from system_logs where correlation_id='${contentKey}' and action='CONTENT_WITHDRAW'
  and category='CONCEPT_CONTENT' and target_id=${lesson.contentId}`), '1');
checked('Retirar un contenido oculta la entrega al estudiante, es idempotente, audita y rechaza otra sección o docente');

const lessonB = await contentAssigned(pacifico, pacificoB, 'Electronegatividad ficticia');
await post(`${library(pacifico, pacificoB)}/${lessonB.contentId}/archive`, foreign, { operationId: randomUUID() }, 403);
await post(`${library(pacifico, pacificoA)}/${lessonB.contentId}/archive`, multi, { operationId: randomUUID() }, 403);
await post(`${library(pacifico, pacificoB)}/${lessonB.contentId}/archive`, multi, { operationId: randomUUID() });
const archivedContent = (await get(library(pacifico, pacificoB) + '?after=0', multi)).items.find(r => r.contentId === lessonB.contentId);
assert.deepEqual([archivedContent.archived, archivedContent.canAssign, archivedContent.canArchive], [true, false, false]);
await get(`${library(pacifico, pacificoB)}/${lessonB.contentId}/revisions/${lessonB.revisionId}`, multi);
const archivedLesson = `${library(pacifico, pacificoB)}/${lessonB.contentId}/revisions/${lessonB.revisionId}`;
await post(archivedLesson + '/successor', multi, { operationId: randomUUID(), version: archivedContent.version }, 403);
assert.equal((await get(base(pacifico, pacificoB) + '/contents/NEW/v1/assigned?after=0', await login('alumna.pacifico.b1'))).items.length, 0);
checked('Archivar un contenido lo retira del catálogo del estudiante, rechaza la revisión sucesora y el autor sigue leyendo su detalle');

// 4. Guardas de base: el historial de cierres es de solo inserción y exige su comando.
rejected('update evaluation_runtime.closures set closed_at=now()', /Retain closure history/);
rejected('delete from content_runtime.closures', /Retain closure history/);
rejected(`insert into evaluation_runtime.closures(kind,resource_id,institution_id,class_id,operation_id)
  select 'ARCHIVE',resource_id,institution_id,class_id,operation_id from evaluation_runtime.closures limit 1`, /pending command|duplicate/);
rejected('truncate evaluation_runtime.closures', /Retain institutional evaluation history/);
checked('La base rechaza modificar, borrar, truncar o insertar cierres sin su comando');
console.log(`Verificación completa: ${checks.length} comprobaciones`);
