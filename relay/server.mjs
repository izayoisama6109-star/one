// One Bridge 中繼伺服器
//
//   手機 (One Bridge) ──WebSocket /phone──▶ relay ◀──POST /mcp── Claude
//
// 手機在 NAT / 行動網路後面無法被連入，所以由手機主動連線到這裡；
// relay 對外提供標準的 MCP Streamable HTTP 端點，把 JSON-RPC 訊息轉送給手機。
//
// 環境變數：
//   DEVICE_TOKEN  手機 App 上顯示的「連線金鑰」，手機用它連 /phone
//   CLIENT_TOKEN  另一組隨機字串，給 Claude 使用（Authorization: Bearer 或 /mcp/<CLIENT_TOKEN>）
//   PORT          預設 8787
//
// 請放在 HTTPS 後面（例如 Cloudflare Tunnel、Caddy、Fly.io），手機只接受 wss://。

import http from 'node:http';
import crypto from 'node:crypto';
import { pathToFileURL } from 'node:url';
import { WebSocketServer } from 'ws';

const MAX_BODY = 1_000_000;

function safeEqual(a, b) {
  const ha = crypto.createHash('sha256').update(String(a)).digest();
  const hb = crypto.createHash('sha256').update(String(b)).digest();
  return crypto.timingSafeEqual(ha, hb);
}

function bearer(req) {
  const h = req.headers['authorization'] || '';
  return h.startsWith('Bearer ') ? h.slice(7).trim() : null;
}

function json(res, status, body) {
  const data = JSON.stringify(body);
  res.writeHead(status, { 'content-type': 'application/json; charset=utf-8', 'content-length': Buffer.byteLength(data) });
  res.end(data);
}

function rpcError(id, code, message) {
  return { jsonrpc: '2.0', id: id ?? null, error: { code, message } };
}

export function createRelay({ deviceToken, clientToken, requestTimeoutMs = 120_000, log = console.log } = {}) {
  if (!deviceToken || deviceToken.length < 16) throw new Error('DEVICE_TOKEN must be at least 16 characters');
  if (!clientToken || clientToken.length < 16) throw new Error('CLIENT_TOKEN must be at least 16 characters');

  let phone = null;
  const pending = new Map();

  const wss = new WebSocketServer({ noServer: true, maxPayload: 64 * 1024 * 1024 });

  wss.on('connection', (ws) => {
    if (phone) phone.close(4000, 'replaced by a newer connection');
    phone = ws;
    log('[relay] phone connected');

    ws.on('message', (raw) => {
      let env;
      try {
        env = JSON.parse(raw.toString());
      } catch {
        return;
      }
      const p = pending.get(env.id);
      if (!p) return;
      pending.delete(env.id);
      clearTimeout(p.timer);
      p.resolve(env.message ?? null);
    });

    ws.on('close', () => {
      if (phone === ws) phone = null;
      log('[relay] phone disconnected');
    });
  });

  function forward(message) {
    return new Promise((resolve, reject) => {
      if (!phone || phone.readyState !== phone.OPEN) return reject(new Error('phone offline'));
      const id = crypto.randomUUID();
      const timer = setTimeout(() => {
        pending.delete(id);
        reject(new Error('phone timeout'));
      }, requestTimeoutMs);
      pending.set(id, { resolve, timer });
      phone.send(JSON.stringify({ id, message }));
    });
  }

  const server = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://relay');

    if (url.pathname === '/healthz') {
      return json(res, 200, { ok: true, phone: Boolean(phone) });
    }

    const m = url.pathname.match(/^\/mcp(?:\/([^/]+))?\/?$/);
    if (!m) return json(res, 404, { error: 'not found' });

    // Claude 的金鑰可放在 Authorization 標頭，或放在網址路徑（給只能填網址的用戶端用）
    const token = bearer(req) ?? (m[1] ? decodeURIComponent(m[1]) : null);
    if (!token || !safeEqual(token, clientToken)) {
      res.setHeader('www-authenticate', 'Bearer');
      return json(res, 401, { error: 'unauthorized' });
    }

    if (req.method !== 'POST') {
      res.setHeader('allow', 'POST');
      return json(res, 405, { error: 'method not allowed' });
    }

    let size = 0;
    const chunks = [];
    for await (const c of req) {
      size += c.length;
      if (size > MAX_BODY) return json(res, 413, { error: 'body too large' });
      chunks.push(c);
    }

    let msg;
    try {
      msg = JSON.parse(Buffer.concat(chunks).toString('utf8'));
    } catch {
      return json(res, 400, rpcError(null, -32700, 'Parse error'));
    }
    if (Array.isArray(msg) || typeof msg !== 'object' || msg === null) {
      return json(res, 400, rpcError(null, -32600, 'Send one JSON-RPC message per request'));
    }

    const isNotification = !('id' in msg);
    try {
      const reply = await forward(msg);
      if (isNotification || reply === null) {
        res.writeHead(202);
        return res.end();
      }
      return json(res, 200, reply);
    } catch (e) {
      if (isNotification) {
        res.writeHead(202);
        return res.end();
      }
      const offline = e.message === 'phone offline';
      return json(
        res,
        offline ? 503 : 504,
        rpcError(msg.id, -32000, offline
          ? 'The phone is not connected. Open One Bridge on the phone and enable relay mode.'
          : 'The phone did not respond in time.'),
      );
    }
  });

  server.on('upgrade', (req, socket, head) => {
    const url = new URL(req.url, 'http://relay');
    const token = bearer(req);
    if (url.pathname !== '/phone' || !token || !safeEqual(token, deviceToken)) {
      socket.write('HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n');
      return socket.destroy();
    }
    wss.handleUpgrade(req, socket, head, (ws) => wss.emit('connection', ws, req));
  });

  server.on('close', () => {
    for (const p of pending.values()) clearTimeout(p.timer);
    pending.clear();
    phone?.terminate();
  });

  return server;
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  const port = Number(process.env.PORT || 8787);
  const server = createRelay({
    deviceToken: process.env.DEVICE_TOKEN,
    clientToken: process.env.CLIENT_TOKEN,
  });
  server.listen(port, () => console.log(`[relay] listening on :${port}  (POST /mcp for Claude, WS /phone for the phone)`));
}
