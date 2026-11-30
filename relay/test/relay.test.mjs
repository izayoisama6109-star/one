import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import WebSocket from 'ws';
import { createRelay } from '../server.mjs';

const DEVICE = 'device-token-0123456789';
const CLIENT = 'client-token-0123456789';
let server;
let base;

before(async () => {
  server = createRelay({ deviceToken: DEVICE, clientToken: CLIENT, requestTimeoutMs: 1000, log: () => {} });
  await new Promise((r) => server.listen(0, '127.0.0.1', r));
  base = `127.0.0.1:${server.address().port}`;
});

after(() => new Promise((r) => server.close(r)));

function post(body, { token = CLIENT, path = '/mcp' } = {}) {
  return fetch(`http://${base}${path}`, {
    method: 'POST',
    headers: { 'content-type': 'application/json', ...(token ? { authorization: `Bearer ${token}` } : {}) },
    body: JSON.stringify(body),
  });
}

function fakePhone(handler) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(`ws://${base}/phone`, { headers: { authorization: `Bearer ${DEVICE}` } });
    ws.on('message', (raw) => {
      const { id, message } = JSON.parse(raw.toString());
      ws.send(JSON.stringify({ id, message: handler(message) }));
    });
    ws.on('open', () => resolve(ws));
    ws.on('error', reject);
  });
}

test('rejects Claude requests without the client token', async () => {
  const res = await post({ jsonrpc: '2.0', id: 1, method: 'ping' }, { token: 'wrong-token-xxxxxxxx' });
  assert.equal(res.status, 401);
  const res2 = await post({ jsonrpc: '2.0', id: 1, method: 'ping' }, { token: null });
  assert.equal(res2.status, 401);
});

test('rejects a phone with the wrong device token', async () => {
  const ws = new WebSocket(`ws://${base}/phone`, { headers: { authorization: 'Bearer nope-nope-nope-nope' } });
  const err = await new Promise((r) => ws.on('error', r));
  assert.match(String(err.message), /401/);
});

test('returns 503 with a JSON-RPC error while the phone is offline', async () => {
  const res = await post({ jsonrpc: '2.0', id: 7, method: 'tools/list' });
  assert.equal(res.status, 503);
  const body = await res.json();
  assert.equal(body.id, 7);
  assert.equal(body.error.code, -32000);
});

test('forwards requests to the phone and returns its reply (header and path token)', async () => {
  const phone = await fakePhone((m) => ({ jsonrpc: '2.0', id: m.id, result: { echo: m.method, args: m.params } }));
  try {
    const res = await post({ jsonrpc: '2.0', id: 'a', method: 'tools/call', params: { name: 'screenshot' } });
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), {
      jsonrpc: '2.0', id: 'a', result: { echo: 'tools/call', args: { name: 'screenshot' } },
    });

    const res2 = await post({ jsonrpc: '2.0', id: 2, method: 'ping' }, { token: null, path: `/mcp/${CLIENT}` });
    assert.equal(res2.status, 200);
    assert.equal((await res2.json()).result.echo, 'ping');
  } finally {
    phone.close();
  }
});

test('notifications get 202 Accepted', async () => {
  const phone = await fakePhone(() => null);
  try {
    const res = await post({ jsonrpc: '2.0', method: 'notifications/initialized' });
    assert.equal(res.status, 202);
  } finally {
    phone.close();
  }
});

test('times out with 504 when the phone does not answer', async () => {
  const ws = new WebSocket(`ws://${base}/phone`, { headers: { authorization: `Bearer ${DEVICE}` } });
  await new Promise((r) => ws.on('open', r));
  try {
    const res = await post({ jsonrpc: '2.0', id: 9, method: 'tools/list' });
    assert.equal(res.status, 504);
  } finally {
    ws.close();
  }
});

test('GET /mcp is not allowed (no SSE stream)', async () => {
  const res = await fetch(`http://${base}/mcp`, { headers: { authorization: `Bearer ${CLIENT}` } });
  assert.equal(res.status, 405);
});
