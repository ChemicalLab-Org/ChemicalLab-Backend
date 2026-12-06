// Proveedor LOCAL simulado de Mercado Pago (solo loopback). NO es Mercado Pago: no mueve dinero ni pide datos de tarjeta.
// Emula /users/me, /preapproval, /authorized_payments, /v1/payments, un checkout hospedado y webhooks firmados (HMAC).
//
// Uso: node tools/mercadopago-local-fake.mjs <puerto> <url-webhook-backend> <archivo-estado.json>
// Variables: MP_FAKE_WEBHOOK_SECRET (obligatoria, la misma que APP_SUBSCRIPTIONS_WEBHOOK_SECRET del backend local),
//            MP_FAKE_SELLER_ID, MP_FAKE_APPLICATION_ID, MP_FAKE_BUYER_ID (ids ficticios, por defecto 1101/1102/1103).
// Panel de control: http://127.0.0.1:<puerto>/  (simular cobros aprobados, rechazados, reembolsos y reintentos).
import { createHmac, randomUUID } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync, renameSync } from 'node:fs';
import { createServer } from 'node:http';

const [portArg, webhookArg, stateFile] = process.argv.slice(2);
const port = Number(portArg);
const secret = process.env.MP_FAKE_WEBHOOK_SECRET ?? '';
if (!(port > 1023 && port < 65536) || !webhookArg || !stateFile || secret.length < 16) {
  console.error('Uso: node mercadopago-local-fake.mjs <puerto> <url-webhook> <estado.json> (con MP_FAKE_WEBHOOK_SECRET de 16+ caracteres)');
  process.exit(2);
}
const webhook = new URL(webhookArg);
if (webhook.hostname !== '127.0.0.1') throw new Error('El webhook simulado solo se envía a 127.0.0.1');
const seller = Number(process.env.MP_FAKE_SELLER_ID ?? 1101);
const application = Number(process.env.MP_FAKE_APPLICATION_ID ?? 1102);
const buyer = Number(process.env.MP_FAKE_BUYER_ID ?? 1103);
const origin = `http://127.0.0.1:${port}`;

// Tarjetas FICTICIAS del simulador: solo marca y últimos 4, como los devuelve Mercado Pago.
const CARDS = {
  visa: { payment_method_id: 'visa', last: '1361', label: 'Visa •••• 1361' },
  master: { payment_method_id: 'master', last: '4444', label: 'Mastercard •••• 4444' },
  amex: { payment_method_id: 'amex', last: '0005', label: 'American Express •••• 0005' },
};
const REJECTIONS = {
  funds: 'cc_rejected_insufficient_amount', data: 'cc_rejected_bad_filled_security_code',
  issuer: 'cc_rejected_call_for_authorize', risk: 'cc_rejected_high_risk',
};

const state = existsSync(stateFile) ? JSON.parse(readFileSync(stateFile, 'utf8'))
  : { seq: 1000, clock: 0, preapprovals: {}, invoices: {}, payments: {} };
function save() {
  writeFileSync(stateFile + '.tmp', JSON.stringify(state, null, 1));
  renameSync(stateFile + '.tmp', stateFile);
}
const nextId = (prefix) => `${prefix}${++state.seq}`;
// Versiones estrictamente crecientes (last_modified / date_last_updated), aunque dos cambios caigan en el mismo milisegundo.
function stamp() {
  state.clock = Math.max(Date.now(), state.clock + 1);
  return new Date(state.clock).toISOString();
}
const addMonth = (iso) => { const d = new Date(iso); d.setUTCMonth(d.getUTCMonth() + 1); return d.toISOString(); };

async function notify(type, id) {
  const request = randomUUID();
  const ts = String(Date.now());
  const v1 = createHmac('sha256', secret).update(`id:${String(id).toLowerCase()};request-id:${request};ts:${ts};`).digest('hex');
  const url = new URL(webhook);
  url.searchParams.set('data.id', id);
  try {
    const response = await fetch(url, { method: 'POST', signal: AbortSignal.timeout(8000),
      headers: { 'Content-Type': 'application/json', 'x-signature': `ts=${ts},v1=${v1}`, 'x-request-id': request },
      body: JSON.stringify({ type, action: 'updated', data: { id }, user_id: seller, live_mode: false }) });
    console.log(`webhook ${type} ${id} -> ${response.status}`);
  } catch (error) {
    console.log(`webhook ${type} ${id} sin respuesta (${error.message})`);
  }
}

function setStatus(pre, status) {
  pre.status = status;
  pre.last_modified = stamp();
}

function charge(pre, outcome, card) {
  const debit = pre.next_payment_date ?? new Date().toISOString();
  const invoiceId = nextId('');
  const payment = makePayment(pre, outcome, card);
  state.invoices[invoiceId] = { id: invoiceId, type: 'scheduled', preapproval_id: pre.id, external_reference: pre.external_reference,
    currency_id: pre.auto_recurring.currency_id, transaction_amount: pre.auto_recurring.transaction_amount,
    debit_date: debit, last_modified: stamp(), status: 'processed', retry_attempt: 0, reason: pre.reason,
    payment: { id: payment.id, status: payment.status, status_detail: payment.status_detail } };
  if (outcome === 'approved') approvedCharge(pre, debit);
  return invoiceId;
}

function approvedCharge(pre, debit) {
  pre.next_payment_date = addMonth(debit);
  pre.summarized = { ...(pre.summarized ?? {}), charged_quantity: (pre.summarized?.charged_quantity ?? 0) + 1,
    last_charged_date: new Date().toISOString(), last_charged_amount: pre.auto_recurring.transaction_amount };
  pre.last_modified = stamp();
}

function makePayment(pre, outcome, cardKey) {
  const card = CARDS[cardKey ?? pre.card ?? 'visa'] ?? CARDS.visa;
  const id = nextId('');
  const now = stamp();
  state.payments[id] = { id, collector_id: seller, payer: { id: pre.payer_id || buyer }, live_mode: false,
    status: outcome === 'approved' ? 'approved' : 'rejected',
    status_detail: outcome === 'approved' ? 'accredited' : REJECTIONS[outcome] ?? REJECTIONS.funds,
    currency_id: pre.auto_recurring.currency_id, transaction_amount: pre.auto_recurring.transaction_amount,
    transaction_amount_refunded: 0, external_reference: pre.external_reference,
    payment_method_id: card.payment_method_id, payment_type_id: 'credit_card', card: { last_four_digits: card.last },
    date_approved: outcome === 'approved' ? now : null, date_last_updated: now };
  return state.payments[id];
}

async function body(req) {
  const chunks = [];
  let size = 0;
  for await (const chunk of req) { size += chunk.length; if (size > 65536) throw new Error('too large'); chunks.push(chunk); }
  return Buffer.concat(chunks).toString('utf8');
}

const escape = (value) => String(value ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]);
const day = (iso) => iso ? new Date(iso).toLocaleDateString('es-PE', { timeZone: 'America/Lima' }) : '—';
const page = (title, content) => `<!doctype html><html lang="es"><head><meta charset="utf-8"><title>${escape(title)}</title>
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{font-family:system-ui,sans-serif;max-width:52rem;margin:2rem auto;padding:0 1rem;color:#222}
.banner{background:#fff3cd;border:1px solid #e0b100;padding:.75rem 1rem;border-radius:8px}
.card{border:1px solid #ccc;border-radius:10px;padding:1rem;margin:1rem 0}button{font:inherit;padding:.5rem .8rem;margin:.2rem;cursor:pointer}
table{border-collapse:collapse;width:100%}td,th{border-bottom:1px solid #ddd;padding:.35rem;text-align:left;font-size:.9rem}</style></head>
<body><p class="banner"><strong>Proveedor simulado local.</strong> No es Mercado Pago, no se cobra dinero y no se ingresan datos de tarjeta.</p>${content}</body></html>`;

function checkoutPage(pre) {
  const start = pre.auto_recurring.start_date;
  const cards = Object.entries(CARDS).map(([key, card], i) =>
    `<label><input type="radio" name="card" value="${key}" ${i === 0 ? 'checked' : ''}> ${escape(card.label)} (ficticia)</label><br>`).join('');
  return page('Checkout simulado', `<h1>Autorizar suscripción (simulado)</h1>
  <div class="card"><p><strong>${escape(pre.reason)}</strong></p>
  <p>S/ ${escape(pre.auto_recurring.transaction_amount)} al mes · ${start ? `primer cobro el ${escape(day(start))}` : 'primer cobro inmediato'}</p>
  <p>Estado: ${escape(pre.status)}</p></div>
  ${pre.status === 'pending' ? `<form method="post" action="/checkout/${escape(pre.id)}"><fieldset><legend>Medio de pago de prueba</legend>${cards}</fieldset>
  <p><label><input type="checkbox" name="reject" value="funds"> Simular que el primer cobro inmediato sea rechazado (fondos insuficientes)</label></p>
  <button name="action" value="authorize">Autorizar suscripción</button>
  <button name="action" value="back">Volver sin autorizar</button></form>`
    : `<p><a href="${escape(pre.back_url)}">Volver a ChemicalLab</a></p>`}`);
}

function panel() {
  const rows = Object.values(state.preapprovals).reverse().map(pre => {
    const invoices = Object.values(state.invoices).filter(i => i.preapproval_id === pre.id);
    const actions = pre.status === 'authorized' ? `<form method="post" action="/panel/${escape(pre.id)}">
      <button name="op" value="approved">Simular cobro aprobado</button>
      <button name="op" value="funds">Rechazo: fondos</button><button name="op" value="data">Rechazo: datos</button>
      <button name="op" value="issuer">Rechazo: emisor</button><button name="op" value="retry">Reintentar último rechazado</button>
      <button name="op" value="refund">Reembolsar último aprobado</button></form>` : '';
    return `<div class="card"><p><strong>${escape(pre.id)}</strong> · ${escape(pre.status)} · ref ${escape(pre.external_reference)}<br>
      Próximo cobro: ${escape(day(pre.next_payment_date))} · inicio solicitado: ${escape(day(pre.auto_recurring.start_date))}</p>${actions}
      <table><tr><th>Factura</th><th>Débito</th><th>Pago</th><th>Estado</th></tr>${invoices.map(i => {
        const p = state.payments[i.payment?.id];
        return `<tr><td>${escape(i.id)}</td><td>${escape(day(i.debit_date))}</td><td>${escape(p?.id)}</td><td>${escape(p?.status)} ${escape(p?.status_detail)}</td></tr>`;
      }).join('')}</table></div>`;
  }).join('') || '<p>Aún no hay suscripciones.</p>';
  return page('Proveedor simulado', `<h1>Proveedor simulado · suscripciones</h1>
    <p>Los cobros simulados usan la fecha del próximo cobro de cada suscripción como fecha de débito.</p>${rows}`);
}

function json(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
  res.end(JSON.stringify(value));
}
function html(res, status, value) {
  res.writeHead(status, { 'Content-Type': 'text/html; charset=utf-8', 'Cache-Control': 'no-store' });
  res.end(value);
}
function redirect(res, location) { res.writeHead(303, { Location: location }); res.end(); }

const server = createServer(async (req, res) => {
  try {
    const url = new URL(req.url, origin);
    const parts = url.pathname.split('/').filter(Boolean);
    const method = req.method;
    if (method === 'GET' && url.pathname === '/users/me') {
      return json(res, 200, { id: seller, site_id: 'MPE', tags: ['normal', 'test_user'], nickname: 'VENDEDOR_SIMULADO' });
    }
    if (method === 'POST' && url.pathname === '/preapproval') {
      const command = JSON.parse(await body(req));
      const recurring = command.auto_recurring ?? {};
      if (command.status !== 'pending' || !command.external_reference || !command.payer_email || !command.back_url
          || recurring.frequency !== 1 || recurring.frequency_type !== 'months' || !(Number(recurring.transaction_amount) > 0)) {
        return json(res, 400, { message: 'invalid preapproval' });
      }
      // Límite real de Mercado Pago: reason de más de 60 caracteres devuelve 400.
      if (String(command.reason ?? '').length > 60) {
        return json(res, 400, { message: 'reason has more than 60 characters', error: 'bad_request', status: 400, cause: [] });
      }
      const id = nextId('fakepre');
      const pre = { id, status: 'pending', reason: command.reason, external_reference: command.external_reference,
        payer_email: command.payer_email, payer_id: 0, back_url: command.back_url, collector_id: seller, application_id: application,
        auto_recurring: { ...recurring }, init_point: `${origin}/checkout/${id}`, date_created: stamp(),
        next_payment_date: recurring.start_date ?? null, live_mode: false };
      pre.last_modified = stamp();
      state.preapprovals[id] = pre;
      save();
      return json(res, 201, pre);
    }
    if (method === 'GET' && url.pathname === '/preapproval/search') {
      const q = url.searchParams.get('q');
      return json(res, 200, { results: Object.values(state.preapprovals).filter(p => p.reason === q) });
    }
    if (parts[0] === 'preapproval' && parts.length === 2) {
      const pre = state.preapprovals[parts[1]];
      if (!pre) return json(res, 404, { message: 'not found' });
      if (method === 'PUT') {
        const command = JSON.parse(await body(req));
        if (command.status === 'canceled' && pre.status !== 'cancelled') {
          setStatus(pre, 'cancelled');
          pre.next_payment_date = null;
          save();
          notify('subscription_preapproval', pre.id);
        }
      }
      return json(res, 200, pre);
    }
    if (method === 'GET' && url.pathname === '/authorized_payments/search') {
      const pre = url.searchParams.get('preapproval_id');
      const payment = url.searchParams.get('payment_id');
      const offset = Number(url.searchParams.get('offset') ?? 0);
      const results = Object.values(state.invoices)
        .filter(i => (pre && i.preapproval_id === pre) || (payment && String(i.payment?.id) === payment)).slice(offset, offset + 20);
      return json(res, 200, { results, paging: { offset, limit: 20 } });
    }
    if (method === 'GET' && parts[0] === 'authorized_payments' && parts.length === 2) {
      const invoice = state.invoices[parts[1]];
      return invoice ? json(res, 200, invoice) : json(res, 404, { message: 'not found' });
    }
    if (method === 'GET' && parts[0] === 'v1' && parts[1] === 'payments' && parts.length === 3) {
      const payment = state.payments[parts[2]];
      return payment ? json(res, 200, payment) : json(res, 404, { message: 'not found' });
    }
    if (parts[0] === 'checkout' && parts.length === 2) {
      const pre = state.preapprovals[parts[1]];
      if (!pre) return html(res, 404, page('No encontrado', '<p>Suscripción inexistente.</p>'));
      if (method === 'GET') return html(res, 200, checkoutPage(pre));
      const form = new URLSearchParams(await body(req));
      if (form.get('action') === 'authorize' && pre.status === 'pending') {
        pre.card = CARDS[form.get('card')] ? form.get('card') : 'visa';
        pre.payer_id = buyer;
        pre.payment_method_id = CARDS[pre.card].payment_method_id;
        if (!pre.next_payment_date) pre.next_payment_date = new Date().toISOString();
        setStatus(pre, 'authorized');
        // Sin fecha de inicio (prueba vencida), el primer cobro es inmediato.
        const immediate = !pre.auto_recurring.start_date;
        const invoice = immediate ? charge(pre, form.get('reject') ? 'funds' : 'approved', pre.card) : null;
        save();
        await notify('subscription_preapproval', pre.id);
        if (invoice) await notify('subscription_authorized_payment', invoice);
      }
      const back = new URL(pre.back_url);
      back.searchParams.set('preapproval_id', pre.id);
      return redirect(res, back.toString());
    }
    if (method === 'GET' && url.pathname === '/') return html(res, 200, panel());
    if (method === 'POST' && parts[0] === 'panel' && parts.length === 2) {
      const pre = state.preapprovals[parts[1]];
      const op = new URLSearchParams(await body(req)).get('op');
      if (pre && pre.status === 'authorized') {
        const own = Object.values(state.invoices).filter(i => i.preapproval_id === pre.id);
        if (op === 'retry') {
          const failed = own.reverse().find(i => state.payments[i.payment.id]?.status === 'rejected');
          if (failed) {
            const payment = makePayment(pre, 'approved', pre.card);
            failed.payment = { id: payment.id, status: payment.status, status_detail: payment.status_detail };
            failed.retry_attempt += 1;
            failed.last_modified = stamp();
            approvedCharge(pre, failed.debit_date);
            save();
            await notify('payment', payment.id);
          }
        } else if (op === 'refund') {
          const paid = own.reverse().map(i => state.payments[i.payment.id]).find(p => p?.status === 'approved');
          if (paid) {
            paid.status = 'refunded';
            paid.transaction_amount_refunded = paid.transaction_amount;
            paid.date_last_updated = stamp();
            save();
            await notify('payment', paid.id);
          }
        } else if (['approved', ...Object.keys(REJECTIONS)].includes(op)) {
          const invoice = charge(pre, op, pre.card);
          save();
          await notify('subscription_authorized_payment', invoice);
        }
      }
      return redirect(res, '/');
    }
    return json(res, 404, { message: 'not found' });
  } catch (error) {
    console.error(error);
    return json(res, 500, { message: 'error' });
  }
});

server.listen(port, '127.0.0.1', () => console.log(`Proveedor simulado en ${origin} (webhook -> ${webhook.origin}${webhook.pathname})`));
