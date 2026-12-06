// Verificación de punta a punta de la facturación v3 contra el entorno desechable de run-runtime-journey.ps1
// (-Administration -Subscriptions) y el proveedor simulado tools/mercadopago-local-fake.mjs (sin Mercado Pago real).
// Uso: node tools/verify-subscription-billing.mjs <directorio-run> <psql.exe> <puerto-db> <puerto-simulador>
import assert from 'node:assert/strict';
import { spawn, execFileSync } from 'node:child_process';
import { createHmac, randomUUID } from 'node:crypto';
import { readFileSync, writeFileSync } from 'node:fs';
import { join, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as pause } from 'node:timers/promises';

const [run, psql, port, fakePort = '18094'] = process.argv.slice(2);
assert(run && psql && /^\d{4,5}$/.test(port) && /^\d{4,5}$/.test(fakePort));
const ready = JSON.parse(readFileSync(join(run, 'browser/ready.json'), 'utf8'));
const origin = new URL(ready.origin);
assert.equal(origin.hostname, '127.0.0.1');
// Valor ficticio del entorno desechable (el mismo que fija run-runtime-journey.ps1); no es una credencial.
const SIGNATURE = 'fictitious-local-signature-2026';
const fakeOrigin = `http://127.0.0.1:${fakePort}`;
const stateFile = join(run, 'mercadopago-fake-state.json');
const recorded = [];
const mark = (label) => { recorded.push(label); console.log('OK · ' + label); };

const sql = (query) => execFileSync(psql, ['-h', '127.0.0.1', '-p', port, '-U', 't12_runtime_local', '-d', 'chemicallab_t12_runtime_test',
  '-XqtA', '-v', 'ON_ERROR_STOP=1', '-c', query], { encoding: 'utf8', windowsHide: true }).trim();
const fakeState = () => JSON.parse(readFileSync(stateFile, 'utf8'));
const lima = (iso) => new Date(iso).toLocaleDateString('en-CA', { timeZone: 'America/Lima' });

async function call(method, path, token, expected, body, extra = {}) {
  const headers = { ...extra };
  if (token) headers.Authorization = 'Bearer ' + token;
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(new URL(path, origin), { method, headers, signal: AbortSignal.timeout(20000),
    body: body === undefined ? undefined : JSON.stringify(body) });
  const text = await response.text();
  assert.equal(response.status, expected, `${method} ${path} ${text.slice(0, 300)}`);
  return { body: text ? JSON.parse(text) : null, headers: response.headers };
}
const get = async (path, token, code = 200) => (await call('GET', path, token, code)).body;
const post = async (path, token, body, code = 200) => (await call('POST', path, token, code, body)).body;
const login = async (user, password = ready.password) => (await post('/api/auth/login', null, { usernameOrEmail: user, password })).token;

async function waitFor(probe, label) {
  for (let i = 0; i < 160; i++) {
    if (await probe()) return;
    await pause(400);
  }
  throw new Error('Tiempo agotado: ' + label);
}

async function fakeForm(path, fields) {
  const response = await fetch(fakeOrigin + path, { method: 'POST', redirect: 'manual', body: new URLSearchParams(fields),
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' } });
  assert.equal(response.status, 303, path);
  return response.headers.get('location');
}

async function webhook(id, { request = randomUUID(), invalid = false, live = false } = {}) {
  const ts = String(Date.now());
  const v1 = createHmac('sha256', SIGNATURE).update(`id:${id};request-id:${request};ts:${ts};`).digest('hex');
  return call('POST', `/api/subscriptions/v1/mercado-pago/webhook?data.id=${id}`, null, invalid || live ? 401 : 200,
    { type: 'subscription_preapproval', data: { id }, user_id: 1101, live_mode: live },
    { 'x-signature': `ts=${ts},v1=${invalid ? '0'.repeat(64) : v1}`, 'x-request-id': request });
}

const here = dirname(fileURLToPath(import.meta.url));
const fake = spawn(process.execPath, [join(here, 'mercadopago-local-fake.mjs'), fakePort,
  `${ready.origin}/api/subscriptions/v1/mercado-pago/webhook`, stateFile],
  { env: { ...process.env, MP_FAKE_WEBHOOK_SECRET: SIGNATURE }, stdio: ['ignore', 'pipe', 'inherit'], windowsHide: true });
fake.stdout.on('data', chunk => process.stdout.write('  [simulador] ' + chunk));

const setup = (school) => `/api/platform/institutions/${school}/subscription/v1`;
const school = (id) => `/api/institutions/${id}/subscription/v1`;

try {
  await waitFor(async () => { try { return (await fetch(fakeOrigin + '/users/me')).ok; } catch { return false; } }, 'simulador');
  const temp = await login(ready.platform, ready.platformTemporary);
  const changed = 'Billing-Fixture-Changed-2026!';
  const platform = (await call('PATCH', '/api/auth/change-temporary-password', temp, 200,
    { currentPassword: ready.platformTemporary, newPassword: changed, confirmPassword: changed })).body.token;
  const teacherA = await login(ready.teacherA);
  const teacherB = await login(ready.teacherB);
  const student = await login(ready.student);
  const actorA = Number(sql("SELECT id FROM user_accounts WHERE username='runtime-teacher-a'"));
  const actorB = Number(sql("SELECT id FROM user_accounts WHERE username='runtime-teacher-b'"));
  await post(setup(1) + '/verify', platform, { evidenceReference: 'FICT-BILL-A' }, 204);
  await post(setup(2) + '/verify', platform, { evidenceReference: 'FICT-BILL-B' }, 204);
  await post(setup(1) + '/authority', platform, { accountId: actorA, evidenceReference: 'FICT-BAUTH-A', validUntil: '2090-01-01T00:00:00Z' }, 204);
  await post(setup(2) + '/authority', platform, { accountId: actorB, evidenceReference: 'FICT-BAUTH-B', validUntil: '2090-01-01T00:00:00Z' }, 204);

  // Acceso: solo el administrador con autoridad (o administrador institucional vigente) del colegio.
  await get(school(1) + '/billing', student, 404);
  await get(school(1) + '/billing', teacherB, 404);
  await get(school(1) + '/invoices', teacherB, 404);
  await post(school(1) + '/checkout', student, { confirmed: true }, 403);
  await post(school(1) + '/payment-method', teacherB, { confirmed: true }, 403);
  const first = await call('GET', school(1) + '/billing', teacherA, 200);
  assert.match(first.headers.get('cache-control') ?? '', /no-store/);
  assert.match((await call('GET', school(1) + '/invoices', teacherA, 200)).headers.get('cache-control') ?? '', /no-store/);
  assert.equal(first.body.state, 'TRIAL');
  assert.equal(first.body.canPrepare, true);
  assert.equal(first.body.paymentMethod, null);
  mark('Acceso a facturación solo del administrador autorizado del colegio, sin caché.');

  // 1. Preparar el pago durante la prueba: start_date = fin de la prueba y ningún cobro antes.
  const trialEnd = first.body.trialEnd;
  let billing = await post(school(1) + '/checkout', teacherA, { confirmed: true });
  let pre = Object.values(fakeState().preapprovals).at(-1);
  assert.equal(new Date(pre.auto_recurring.start_date).getTime(), new Date(trialEnd).getTime());
  assert.equal(pre.payer_email, 'subscription-buyer@example.invalid');
  const overview = await get(school(1), teacherA);
  assert.equal(overview.checkoutUrl, `${fakeOrigin}/checkout/${pre.id}`);
  const back = await fakeForm(`/checkout/${pre.id}`, { action: 'authorize', card: 'visa' });
  assert.equal(new URL(back).searchParams.get('institucion'), '1');
  await waitFor(async () => (billing = await get(school(1) + '/billing', teacherA)).state === 'PAYMENT_PREPARED', 'pago preparado');
  assert.equal(billing.paymentPrepared, true);
  assert.equal(new Date(billing.firstChargeAt).getTime(), new Date(trialEnd).getTime());
  assert.equal(lima(billing.nextCharge), lima(trialEnd));
  assert.equal(billing.authorization, 'authorized');
  assert.equal(billing.paymentMethod, null);
  assert.equal(Object.keys(fakeState().invoices).length, 0);
  assert.equal(sql('SELECT count(*) FROM subscription_runtime.invoice'), '0');
  assert.equal(sql("SELECT count(*) FROM subscription_runtime.audit WHERE event='FIRST_CHARGE_MISMATCH'"), '0');
  mark('Pago preparado en la prueba: primer cobro el día del fin de la prueba y ningún cobro antes.');

  // 2. Webhook firmado: inválido y con live_mode=true (mezcla con pruebas) rechazados; repetido se registra una vez.
  await webhook(pre.id, { invalid: true });
  await webhook(pre.id, { live: true });
  const request = randomUUID();
  await webhook(pre.id, { request });
  await webhook(pre.id, { request });
  assert.equal(sql(`SELECT count(*) FROM subscription_runtime.inbox WHERE request_id='${request}'`), '1');
  mark('Webhook firmado válido, inválido, repetido y mezcla de live_mode comprobados.');

  // 3. Facturas con monto, moneda, marca y últimos 4; rechazo categorizado y reintento.
  await fakeForm(`/panel/${pre.id}`, { op: 'approved' });
  let invoices;
  await waitFor(async () => (invoices = await get(school(1) + '/invoices', teacherA)).items.length === 1
    && invoices.items[0].status === 'APPROVED', 'factura aprobada');
  assert.equal(Number(invoices.items[0].amount), 99);
  assert.equal(invoices.items[0].currency, 'PEN');
  assert.equal(invoices.items[0].brand, 'visa');
  assert.equal(invoices.items[0].lastFour, '1361');
  billing = await get(school(1) + '/billing', teacherA);
  assert.deepEqual(billing.paymentMethod, { brand: 'visa', lastFour: '1361' });
  assert.equal(billing.authorization, 'authorized');
  await fakeForm(`/panel/${pre.id}`, { op: 'funds' });
  await waitFor(async () => (billing = await get(school(1) + '/billing', teacherA)).state === 'PAYMENT_FAILED', 'pago fallido');
  assert.equal(billing.lastRejection, 'INSUFFICIENT_FUNDS');
  invoices = await get(school(1) + '/invoices', teacherA);
  assert.equal(invoices.items[0].status, 'REJECTED');
  assert.equal(invoices.items[0].rejectionCategory, 'INSUFFICIENT_FUNDS');
  await fakeForm(`/panel/${pre.id}`, { op: 'retry' });
  await waitFor(async () => (await get(school(1) + '/invoices', teacherA)).items[0].status === 'APPROVED', 'reintento aprobado');
  assert.throws(() => sql('DELETE FROM subscription_runtime.invoice'), /permanent/);
  assert.throws(() => sql('UPDATE subscription_runtime.invoice SET amount=1'), /immutable/);
  mark('Facturas con S/ 99, PEN, Visa •••• 1361; rechazo por fondos categorizado y reintento aprobado; registros inmutables.');

  // 4. Cambio de método de pago: nueva autorización, la anterior se cancela solo al autorizarse la nueva; sin doble cobro.
  billing = await get(school(1) + '/billing', teacherA);
  assert.equal(billing.canChangeMethod, true);
  const oldNext = billing.nextCharge;
  const chargesBefore = Object.keys(fakeState().payments).length;
  billing = await post(school(1) + '/payment-method', teacherA, { confirmed: true });
  const replacement = Object.values(fakeState().preapprovals).at(-1);
  assert.notEqual(replacement.id, pre.id);
  assert.equal(new Date(replacement.auto_recurring.start_date).getTime(), new Date(oldNext).getTime());
  assert.equal(billing.methodChange.status, 'pending');
  assert.equal(billing.methodChange.checkoutUrl, `${fakeOrigin}/checkout/${replacement.id}`);
  assert.equal(fakeState().preapprovals[pre.id].status, 'authorized');
  await post(school(1) + '/payment-method', teacherA, { confirmed: true });
  assert.equal(Object.keys(fakeState().preapprovals).length, 2);
  await fakeForm(`/checkout/${replacement.id}`, { action: 'authorize', card: 'master' });
  await waitFor(() => fakeState().preapprovals[pre.id].status === 'cancelled', 'autorización anterior cancelada');
  billing = await get(school(1) + '/billing', teacherA);
  assert.equal(billing.methodChange, null);
  assert.equal(billing.paymentMethod, null);
  assert.equal(billing.authorization, 'authorized');
  assert.equal(billing.nextCharge, oldNext);
  assert.equal(sql('SELECT count(*) FROM subscription_runtime.contract WHERE institution_id=1 AND closed_at IS NULL'), '1');
  assert.equal(sql(`SELECT count(*) FROM subscription_runtime.contract WHERE replaces IS NOT NULL AND provider_id='${replacement.id}'`), '1');
  assert.equal(Object.keys(fakeState().payments).length, chargesBefore);
  assert.equal(lima(fakeState().preapprovals[replacement.id].next_payment_date), lima(oldNext));
  mark('Cambio de método: la anterior se canceló tras autorizarse la nueva, mismo próximo cobro y ningún cobro adicional.');

  // 5. Prueba vencida: el cobro empieza de inmediato; cancelar la renovación conserva el período pagado.
  sql(`BEGIN; ALTER TABLE subscription_runtime.school DISABLE TRIGGER subscription_trial_guard;
       UPDATE subscription_runtime.school SET trial_start=clock_timestamp()-interval '2 months',
       trial_end=clock_timestamp()-interval '1 month' WHERE institution_id=2;
       ALTER TABLE subscription_runtime.school ENABLE TRIGGER subscription_trial_guard; COMMIT;`);
  assert.equal((await get(school(2) + '/billing', teacherB)).state, 'EXPIRED');
  await post(school(2) + '/checkout', teacherB, { confirmed: true });
  const immediate = Object.values(fakeState().preapprovals).at(-1);
  assert.equal(immediate.auto_recurring.start_date, undefined);
  await fakeForm(`/checkout/${immediate.id}`, { action: 'authorize', card: 'amex' });
  let second;
  await waitFor(async () => (second = await get(school(2) + '/billing', teacherB)).state === 'ACTIVE' && second.paidUntil, 'pago inmediato');
  const paidUntil = second.paidUntil;
  await post(school(2) + '/cancel-renewal', teacherB, {});
  await waitFor(() => fakeState().preapprovals[immediate.id].status === 'cancelled', 'cancelación remota');
  await waitFor(async () => (second = await get(school(2) + '/billing', teacherB)).state === 'CANCELLATION_REQUESTED', 'cancelación');
  assert.equal(second.paidUntil, paidUntil);
  assert.equal(second.nextCharge, null);
  mark('Prueba vencida con cobro inmediato; cancelar la renovación conserva el período pagado.');

  writeFileSync(join(run, 'subscription-billing-results.json'), JSON.stringify({ recorded }, null, 1));
  console.log('Verificación de facturación completa: ' + recorded.length + ' etapas.');
} finally {
  fake.kill();
}
