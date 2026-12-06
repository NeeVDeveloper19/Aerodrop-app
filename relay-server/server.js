const http = require("http");
const { WebSocketServer } = require("ws");

const PORT = process.env.PORT || 8080;

/**
 * In-memory zero-storage session registry:
 * code -> { senderWs, receiverWs, offer, createdAt }
 * Active zero-copy HTTP streams:
 * pipeKey (`code:fileIdx:streamId`) -> { key, code, putReq, putRes, getReq, getRes, timer, closed }
 * Zero file bytes are written to disk or persisted in cloud storage.
 */
const sessions = new Map();
const pipes = new Map();
const cachedPipes = new Map();

const MAX_SESSION_CACHE_BYTES = 32 * 1024 * 1024;
const MAX_GLOBAL_CACHE_BYTES = 128 * 1024 * 1024;
let globalCachedBytes = 0;

function safeSendJson(ws, payload) {
  if (ws && ws.readyState === 1) {
    ws.send(JSON.stringify(payload));
  }
}

function clearSessionCache(code) {
  const s = sessions.get(code);
  if (s && s.cachedBytes) {
    globalCachedBytes = Math.max(0, globalCachedBytes - s.cachedBytes);
    s.cachedBytes = 0;
    s.cachedRanges?.clear();
  }
  const prefix = `${code}:`;
  for (const [key, entry] of cachedPipes.entries()) {
    if (key.startsWith(prefix)) {
      clearTimeout(entry.timer);
      cachedPipes.delete(key);
    }
  }
}

function evictGlobalCacheIfNeeded(incomingBytes, excludeCode) {
  if (globalCachedBytes + incomingBytes <= MAX_GLOBAL_CACHE_BYTES) return;
  const entries = Array.from(sessions.entries())
    .filter(([code, s]) => code !== excludeCode && (s.cachedBytes || 0) > 0)
    .sort((a, b) => (a[1].createdAt || 0) - (b[1].createdAt || 0));
  for (const [oldCode] of entries) {
    clearSessionCache(oldCode);
    if (globalCachedBytes + incomingBytes <= MAX_GLOBAL_CACHE_BYTES) break;
  }
}

function readCachedRange(session, fileIdx, start, end) {
  if (!session || !session.cachedRanges) return null;
  const chunks = session.cachedRanges.get(Number(fileIdx));
  if (!chunks || chunks.length === 0) return null;
  const exact = chunks.find((c) => c.start === start && c.end === end);
  if (exact) return exact.buffer;
  const sorted = chunks.slice().sort((a, b) => a.start - b.start);
  let cursor = start;
  const parts = [];
  for (const c of sorted) {
    if (c.end < cursor) continue;
    if (c.start > cursor) return null;
    const sliceStart = cursor - c.start;
    const sliceEnd = Math.min(c.end, end) - c.start + 1;
    parts.push(c.buffer.subarray(sliceStart, sliceEnd));
    cursor = Math.min(c.end, end) + 1;
    if (cursor > end) break;
  }
  if (cursor <= end) return null;
  return parts.length === 1 ? parts[0] : Buffer.concat(parts);
}

function cleanupSessionPipes(code) {
  clearSessionCache(code);
  const prefix = `${code}:`;
  for (const [key, entry] of pipes.entries()) {
    if (key.startsWith(prefix)) {
      entry.closed = true;
      clearTimeout(entry.timer);
      if (entry.putReq && !entry.putReq.destroyed) entry.putReq.destroy();
      if (entry.getRes && !entry.getRes.destroyed) entry.getRes.destroy();
      pipes.delete(key);
    }
  }
}

function pipePutToGet(entry) {
  const { putReq, putRes, getRes } = entry;
  const headers = {
    "Content-Type": "application/octet-stream",
    "Cache-Control": "no-store, no-transform",
    "X-Accel-Buffering": "no"
  };
  if (putReq.headers["content-length"]) {
    headers["Content-Length"] = putReq.headers["content-length"];
  }
  getRes.writeHead(200, headers);
  if (typeof getRes.flushHeaders === "function") {
    getRes.flushHeaders();
  }
  let finished = false;
  const cleanup = () => {
    if (entry.closed) return;
    entry.closed = true;
    clearTimeout(entry.timer);
    pipes.delete(entry.key);
  };
  putReq.on("end", () => {
    finished = true;
    if (!putRes.writableEnded) {
      putRes.writeHead(200, { "Content-Type": "application/json" });
      putRes.end('{"ok":true}');
    }
    cleanup();
  });
  const onPutAbort = () => {
    if (!finished && !getRes.destroyed) getRes.destroy();
    cleanup();
  };
  putReq.on("aborted", onPutAbort);
  putReq.on("close", () => {
    if (!finished && !putReq.complete) onPutAbort();
  });
  putReq.on("error", () => {
    if (!getRes.destroyed) getRes.destroy();
    cleanup();
  });
  getRes.on("close", () => {
    if (!finished && !putReq.destroyed) putReq.destroy();
    if (!putRes.writableEnded) {
      try {
        putRes.writeHead(499);
        putRes.end();
      } catch {}
    }
    cleanup();
  });
  getRes.on("error", () => {
    if (!putReq.destroyed) putReq.destroy();
    cleanup();
  });
  putReq.pipe(getRes);
  putReq.resume();
}

function buildWebPortalHtml() {
  return `<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0" />
<title>AeroDrop • Anywhere Zero-Wait Stream</title>
<style>
  :root {
    --bg: #04060D;
    --border: rgba(255,255,255,0.22);
    --text: #F8FAFC;
    --muted: #A8B5CC;
    --blue: #0A84FF;
    --cyan: #5AC8FA;
    --emerald: #30D158;
  }
  * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", system-ui, sans-serif; }
  body {
    margin: 0; min-height: 100vh; color: var(--text);
    background:
      radial-gradient(circle at 18% 12%, rgba(10,132,255,0.34), transparent 48%),
      radial-gradient(circle at 82% 28%, rgba(90,200,250,0.24), transparent 46%),
      radial-gradient(circle at 28% 82%, rgba(94,92,230,0.28), transparent 50%),
      var(--bg);
    padding: 22px 16px 44px; display: flex; justify-content: center;
  }
  .wrap { width: 100%; max-width: 520px; }
  .header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 18px; }
  .brand { font-weight: 800; font-size: 22px; letter-spacing: -0.4px; }
  .pill { font-size: 12px; padding: 7px 14px; border-radius: 999px; background: rgba(255,255,255,0.10); border: 1px solid var(--border); color: var(--cyan); font-weight: 600; }
  .card {
    background: linear-gradient(160deg, rgba(255,255,255,0.11), rgba(16,24,48,0.55));
    backdrop-filter: blur(28px); -webkit-backdrop-filter: blur(28px);
    border: 1px solid var(--border); border-radius: 28px; padding: 22px; margin-bottom: 16px;
  }
  input {
    width: 100%; padding: 14px 16px; border-radius: 16px; border: 1px solid var(--border);
    background: rgba(255,255,255,0.08); color: var(--text); font-size: 20px; letter-spacing: 6px;
    text-align: center; font-weight: 700; outline: none; margin-bottom: 12px;
  }
  .btn {
    width: 100%; border: none; border-radius: 999px; padding: 14px 18px; font-weight: 700; font-size: 15px; cursor: pointer;
  }
  .btn-blue { background: linear-gradient(135deg, var(--blue), #0066CC); color: #fff; }
  .btn-green { background: linear-gradient(135deg, var(--emerald), #25B84B); color: #022C16; margin-top: 12px; }
  .file-row { padding: 10px 12px; border-radius: 14px; background: rgba(255,255,255,0.07); margin-top: 8px; display: flex; justify-content: space-between; gap: 10px; }
  .bar-bg { height: 9px; border-radius: 99px; background: rgba(255,255,255,0.12); overflow: hidden; margin-top: 12px; }
  .bar-fill { height: 100%; width: 0%; background: linear-gradient(90deg, var(--blue), var(--cyan)); }
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <div class="brand">AeroDrop</div>
    <span class="pill">Anywhere Live Stream</span>
  </div>
  <div id="appBanner" class="card" style="display:none;border-color:rgba(48,209,88,0.45);background:linear-gradient(155deg, rgba(48,209,88,0.18), rgba(10,132,255,0.22));">
    <div style="font-weight:800;font-size:17px;margin-bottom:4px;">Open Directly in AeroDrop App</div>
    <div style="font-size:13px;color:var(--muted);margin-bottom:12px;">Tap below to accept and start streaming at full native speed inside AeroDrop.</div>
    <a id="openAppBtn" class="btn btn-green" style="display:block;text-align:center;text-decoration:none;margin-top:0;">Open in AeroDrop App</a>
  </div>
  <div class="card">
    <h2 style="margin:0 0 6px;">Receive Files From Anywhere</h2>
    <p style="margin:0 0 14px;color:var(--muted);font-size:14px;">Zero cloud wait. Enter the 6-digit key to preview and stream straight to your iPhone, Mac, or PC.</p>
    <input id="codeInput" maxlength="6" placeholder="000000" inputmode="numeric" />
    <button class="btn btn-blue" onclick="joinOffer()">Find Stream</button>
    <div id="offerBox" style="margin-top:14px;"></div>
    <div id="progWrap" style="display:none;">
      <div class="bar-bg"><div id="progBar" class="bar-fill"></div></div>
      <div id="progText" style="margin-top:8px;font-size:13px;color:var(--cyan);font-weight:600;"></div>
    </div>
  </div>
</div>
<script>
const params = new URLSearchParams(location.search);
const initialCode = (params.get('code') || '').replace(/\\D/g, '').slice(0, 6);
const isAndroid = /Android/i.test(navigator.userAgent || '');
if (initialCode) {
  document.getElementById('codeInput').value = initialCode;
  if (isAndroid) {
    const relayWs = (location.protocol === 'https:' ? 'wss://' : 'ws://') + location.host;
    const fallbackParams = new URLSearchParams(location.search);
    fallbackParams.set('web', '1');
    fallbackParams.delete('auto');
    const fallbackUrl = location.origin + location.pathname + '?' + fallbackParams.toString();
    const intentUrl = 'intent://code/' + initialCode +
      '?relay=' + encodeURIComponent(relayWs) +
      '&auto=1#Intent;scheme=aerodrop;package=com.example.sendanywhere;S.browser_fallback_url=' +
      encodeURIComponent(fallbackUrl) + ';end';
    const banner = document.getElementById('appBanner');
    const openBtn = document.getElementById('openAppBtn');
    if (banner && openBtn) {
      openBtn.href = intentUrl;
      banner.style.display = 'block';
    }
    if (params.get('auto') === '1' && params.get('web') !== '1') {
      try { window.location.replace(intentUrl); } catch (e) {}
    }
  }
  setTimeout(joinOffer, 150);
}
function fmt(b){if(!b)return '0 B';const u=['B','KB','MB','GB'];let i=0;while(b>=1024&&i<u.length-1){b/=1024;i++;}return b.toFixed(i>=2?2:1)+' '+u[i];}
let ws, currentOffer, chunks = [], currentFileName = 'aerodrop_file', received = 0, streamStartMs = 0, fileWritable = null;

function joinOffer() {
  const code = document.getElementById('codeInput').value.replace(/\\D/g,'').slice(0,6);
  if (code.length !== 6) return alert('Enter a 6-digit key');
  if (ws) ws.close();
  const proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  ws = new WebSocket(proto + location.host);
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => ws.send(JSON.stringify({ type: 'JOIN', code }));
  ws.onmessage = async (ev) => {
    if (typeof ev.data === 'string') {
      const msg = JSON.parse(ev.data);
      if (msg.type === 'OFFER') {
        currentOffer = msg;
        let html = '<div style="font-weight:700;">From ' + msg.senderName + ' (' + fmt(msg.totalBytes) + ')</div>';
        msg.files.forEach(f => { html += '<div class="file-row"><span>' + f.name + '</span><span style="color:var(--muted)">' + fmt(f.sizeBytes) + '</span></div>'; });
        html += '<button class="btn btn-green" onclick="acceptStream()">Accept &amp; Download Now</button>';
        document.getElementById('offerBox').innerHTML = html;
      } else if (msg.type === 'FILE_START') {
        chunks = []; currentFileName = msg.name || 'file';
      } else if (msg.type === 'FILE_END') {
        if (fileWritable) {
          await fileWritable.close();
          fileWritable = null;
        } else {
          const blob = new Blob(chunks);
          const a = document.createElement('a');
          a.href = URL.createObjectURL(blob);
          a.download = currentFileName;
          document.body.appendChild(a); a.click(); a.remove();
        }
        chunks = [];
      } else if (msg.type === 'TRANSFER_DONE') {
        document.getElementById('progBar').style.width = '100%';
        document.getElementById('progText').textContent = 'Download complete!';
      } else if (msg.type === 'CANCEL' || msg.type === 'ERROR') {
        document.getElementById('offerBox').innerHTML = '<p style="color:#FB7185">' + (msg.message || 'Transfer cancelled.') + '</p>';
      }
    } else {
      if (fileWritable) {
        await fileWritable.write(ev.data);
      } else {
        chunks.push(ev.data);
      }
      received += ev.data.byteLength;
      if (currentOffer && currentOffer.totalBytes > 0) {
        const pct = Math.min(100, Math.round((received / currentOffer.totalBytes) * 100));
        const elapsed = Math.max(0.1, (Date.now() - streamStartMs) / 1000);
        const speed = fmt(received / elapsed) + '/s';
        document.getElementById('progBar').style.width = pct + '%';
        document.getElementById('progText').textContent = 'Streaming live: ' + pct + '% (' + fmt(received) + ' • ' + speed + ')';
      }
    }
  };
}
async function acceptStream() {
  received = 0;
  streamStartMs = Date.now();
  fileWritable = null;
  if (window.showSaveFilePicker && currentOffer && currentOffer.files && currentOffer.files.length === 1) {
    try {
      const handle = await window.showSaveFilePicker({ suggestedName: currentOffer.files[0].name || 'aerodrop_file' });
      fileWritable = await handle.createWritable();
    } catch (e) {
      fileWritable = null;
    }
  }
  document.getElementById('progWrap').style.display = 'block';
  document.getElementById('progText').textContent = 'Starting live stream...';
  ws.send(JSON.stringify({ type: 'ACCEPT', code: currentOffer.code, receiverPlatform: 'WEB_BROWSER' }));
}
</script>
</body>
</html>`;
}

const DEFAULT_APP_FINGERPRINTS = [
  "97:28:9E:AF:A3:36:03:6D:DF:6B:15:35:4F:8B:A7:28:96:BD:39:91:DF:C6:79:65:09:4B:95:C7:05:C4:C6:4C"
];
const EXTRA_FINGERPRINTS = (process.env.ASSET_LINKS_SHA256 || "")
  .split(",")
  .map((s) => s.trim())
  .filter(Boolean);
const APP_FINGERPRINTS = Array.from(new Set([...DEFAULT_APP_FINGERPRINTS, ...EXTRA_FINGERPRINTS]));

const server = http.createServer((req, res) => {
  const path = (req.url || "/").split("?")[0];
  if (path === "/.well-known/assetlinks.json") {
    res.writeHead(200, {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "public, max-age=3600"
    });
    res.end(
      JSON.stringify([
        {
          relation: ["delegate_permission/common.handle_all_urls"],
          target: {
            namespace: "android_app",
            package_name: "com.example.sendanywhere",
            sha256_cert_fingerprints: APP_FINGERPRINTS
          }
        }
      ])
    );
    return;
  }
  if (path === "/health") {
    res.writeHead(200, { "Content-Type": "application/json" });
    res.end(JSON.stringify({ status: "ok", activeSessions: sessions.size, pipe: true, cache: true }));
    return;
  }

  if (path.startsWith("/cache/") && req.method === "PUT") {
    const parts = path.slice(7).split("/");
    if (parts.length !== 4) {
      res.writeHead(400);
      res.end("Invalid cache path");
      return;
    }
    const [code, fileIdxStr, startStr, endStr] = parts;
    const s = sessions.get(code);
    if (!s) {
      res.writeHead(404);
      res.end("Session not found");
      return;
    }
    const fileIdx = Number(fileIdxStr);
    const start = Number(startStr);
    const end = Number(endStr);
    const expectedLen = end - start + 1;
    if (!Number.isFinite(fileIdx) || !Number.isFinite(start) || !Number.isFinite(end) || expectedLen <= 0 || expectedLen > 8 * 1024 * 1024) {
      res.writeHead(400);
      res.end("Invalid range");
      return;
    }
    if ((s.cachedBytes || 0) + expectedLen > MAX_SESSION_CACHE_BYTES) {
      res.writeHead(507);
      res.end("Session cache limit reached");
      return;
    }
    evictGlobalCacheIfNeeded(expectedLen, code);
    if (globalCachedBytes + expectedLen > MAX_GLOBAL_CACHE_BYTES) {
      res.writeHead(507);
      res.end("Global cache full");
      return;
    }
    const chunks = [];
    let total = 0;
    let aborted = false;
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > expectedLen + 1024) {
        aborted = true;
        req.destroy();
        if (!res.writableEnded) {
          res.writeHead(413);
          res.end("Too large");
        }
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      if (aborted) return;
      const latest = sessions.get(code);
      if (!latest) {
        res.writeHead(404);
        res.end("Session closed");
        return;
      }
      const buffer = Buffer.concat(chunks);
      if (buffer.length !== expectedLen) {
        res.writeHead(400);
        res.end("Length mismatch");
        return;
      }
      if (!latest.cachedRanges) latest.cachedRanges = new Map();
      const arr = latest.cachedRanges.get(fileIdx) || [];
      arr.push({ start, end, buffer });
      latest.cachedRanges.set(fileIdx, arr);
      latest.cachedBytes = (latest.cachedBytes || 0) + buffer.length;
      globalCachedBytes += buffer.length;
      res.writeHead(200, { "Content-Type": "application/json" });
      res.end(JSON.stringify({ ok: true, cachedBytes: latest.cachedBytes }));
    });
    req.on("error", () => {});
    return;
  }

  if (path.startsWith("/pipe/")) {
    const parts = path.slice(6).split("/");
    if (parts.length !== 3) {
      res.writeHead(400);
      res.end("Invalid pipe path");
      return;
    }
    const [code, fileIdx, streamId] = parts;
    if (!sessions.has(code)) {
      res.writeHead(404);
      res.end("Session not found");
      return;
    }
    const pipeKey = `${code}:${fileIdx}:${streamId}`;
    req.socket?.setNoDelay?.(true);
    req.setTimeout(0);
    res.setTimeout(0);

    if (req.method === "GET") {
      const cached = cachedPipes.get(pipeKey);
      if (cached) {
        clearTimeout(cached.timer);
        cachedPipes.delete(pipeKey);
        const s = sessions.get(code);
        res.writeHead(200, {
          "Content-Type": "application/octet-stream",
          "Content-Length": String(cached.buffer.length),
          "Cache-Control": "no-store, no-transform",
          "X-AeroDrop-Cache": "HIT"
        });
        res.end(cached.buffer);
        if (s && s.senderWs && s.senderWs.readyState === 1) {
          safeSendJson(s.senderWs, { type: "CACHE_HIT", code, bytes: cached.buffer.length });
        }
        return;
      }
    }

    if (req.method === "PUT") {
      const existing = pipes.get(pipeKey);
      if (existing && existing.getRes && !existing.closed) {
        clearTimeout(existing.timer);
        existing.putReq = req;
        existing.putRes = res;
        pipePutToGet(existing);
      } else if (!existing) {
        req.pause();
        const entry = {
          key: pipeKey,
          code,
          putReq: req,
          putRes: res,
          getReq: null,
          getRes: null,
          closed: false,
          timer: setTimeout(() => {
            entry.closed = true;
            pipes.delete(pipeKey);
            if (!res.writableEnded) {
              res.writeHead(504);
              res.end("Receiver pipe timeout");
            }
            if (!req.destroyed) req.destroy();
          }, 30000)
        };
        pipes.set(pipeKey, entry);
        const onEarlyPutClose = () => {
          if (!entry.getRes && !entry.closed) {
            entry.closed = true;
            clearTimeout(entry.timer);
            pipes.delete(pipeKey);
          }
        };
        req.on("aborted", onEarlyPutClose);
        req.on("close", () => {
          if (!req.complete) onEarlyPutClose();
        });
      } else {
        res.writeHead(409);
        res.end("Duplicate PUT pipe");
      }
      return;
    }

    if (req.method === "GET") {
      const existing = pipes.get(pipeKey);
      if (existing && existing.putReq && !existing.closed) {
        clearTimeout(existing.timer);
        existing.getReq = req;
        existing.getRes = res;
        pipePutToGet(existing);
      } else if (!existing) {
        const entry = {
          key: pipeKey,
          code,
          putReq: null,
          putRes: null,
          getReq: req,
          getRes: res,
          closed: false,
          timer: setTimeout(() => {
            entry.closed = true;
            pipes.delete(pipeKey);
            if (!res.writableEnded) {
              res.writeHead(504);
              res.end("Sender pipe timeout");
            }
          }, 30000)
        };
        pipes.set(pipeKey, entry);
        res.on("close", () => {
          if (!entry.putReq && !entry.closed) {
            entry.closed = true;
            clearTimeout(entry.timer);
            pipes.delete(pipeKey);
          }
        });
      } else {
        res.writeHead(409);
        res.end("Duplicate GET pipe");
      }
      return;
    }

    res.writeHead(405);
    res.end("Method not allowed");
    return;
  }

  res.writeHead(200, { "Content-Type": "text/html; charset=utf-8" });
  res.end(buildWebPortalHtml());
});

server.on("connection", (socket) => {
  socket.setNoDelay(true);
});

const wss = new WebSocketServer({
  server,
  perMessageDeflate: false,
  maxPayload: 16 * 1024 * 1024
});

const HIGH_WATER_BYTES = 8 * 1024 * 1024;

wss.on("connection", (ws, req) => {
  req?.socket?.setNoDelay?.(true);
  ws.isAlive = true;
  ws.on("pong", () => { ws.isAlive = true; });
  let boundCode = null;
  let role = null;
  let isPausedForBackpressure = false;

  ws.on("message", (data, isBinary) => {
    if (isBinary) {
      if (!boundCode) return;
      const s = sessions.get(boundCode);
      if (!s) return;
      const target = role === "sender" ? s.receiverWs : s.senderWs;
      if (target && target.readyState === 1) {
        target.send(data, { binary: true });
        if (target.bufferedAmount > HIGH_WATER_BYTES && !isPausedForBackpressure && ws._socket) {
          isPausedForBackpressure = true;
          ws._socket.pause();
          const resumeWhenDrained = () => {
            if (target.bufferedAmount <= HIGH_WATER_BYTES / 2 || target.readyState !== 1) {
              isPausedForBackpressure = false;
              ws._socket?.resume();
            } else {
              setTimeout(resumeWhenDrained, 15);
            }
          };
          setTimeout(resumeWhenDrained, 15);
        }
      }
      return;
    }

    let msg;
    try {
      msg = JSON.parse(data.toString("utf8"));
    } catch {
      return;
    }

    switch (msg.type) {
      case "PING":
        safeSendJson(ws, { type: "PONG" });
        break;
      case "OFFER": {
        const code = String(msg.code || "").trim();
        if (!code) return;
        boundCode = code;
        role = "sender";
        const existing = sessions.get(code);
        if (existing?.reattachTimer) {
          clearTimeout(existing.reattachTimer);
          existing.reattachTimer = null;
        }
        if (msg.resetCache === true) {
          clearSessionCache(code);
        }
        const canReattach = Boolean(existing && (msg.reattach === true || existing.senderWs === ws));
        const receiverWs = canReattach ? existing.receiverWs : null;
        const streamingActive = canReattach ? Boolean(existing.streamingActive) : false;
        const cachedRanges = existing ? existing.cachedRanges : new Map();
        const cachedBytes = existing ? (existing.cachedBytes || 0) : 0;
        const cleanOffer = { ...msg };
        delete cleanOffer.reattach;
        delete cleanOffer.resetCache;
        sessions.set(code, {
          senderWs: ws,
          receiverWs,
          offer: cleanOffer,
          streamingActive,
          cachedRanges,
          cachedBytes,
          reattachTimer: null,
          createdAt: existing?.createdAt || Date.now()
        });
        if (canReattach && receiverWs && receiverWs.readyState === 1 &&
            Array.isArray(cleanOffer.directUrls) && cleanOffer.directUrls.length > 0) {
          safeSendJson(receiverWs, {
            type: "DIRECT_URLS_AVAILABLE",
            code,
            directUrls: cleanOffer.directUrls
          });
        }
        break;
      }
      case "JOIN": {
        const code = String(msg.code || "").trim();
        const s = sessions.get(code);
        const senderAlive = s && ((s.senderWs && s.senderWs.readyState === 1) || s.reattachTimer != null);
        if (!senderAlive) {
          safeSendJson(ws, { type: "ERROR", message: `No active sender for key ${code}.` });
          return;
        }
        boundCode = code;
        role = "receiver";
        s.receiverWs = ws;
        safeSendJson(ws, s.offer);
        break;
      }
      case "ACCEPT":
      case "ACCEPT_PARALLEL": {
        const code = String(msg.code || boundCode || "").trim();
        const s = sessions.get(code);
        if (!s) return;
        s.streamingActive = true;
        const target = role === "receiver" ? s.senderWs : s.receiverWs;
        safeSendJson(target, msg);
        break;
      }
      case "PULL_RANGE": {
        const code = String(msg.code || boundCode || "").trim();
        const s = sessions.get(code);
        if (!s) return;
        const fileIdx = Number(msg.fileIndex);
        const start = Number(msg.start);
        const end = Number(msg.end);
        const streamId = String(msg.streamId || "");
        const cachedBuf = readCachedRange(s, fileIdx, start, end);
        if (cachedBuf && streamId) {
          const pipeKey = `${code}:${fileIdx}:${streamId}`;
          cachedPipes.set(pipeKey, {
            buffer: cachedBuf,
            code,
            timer: setTimeout(() => {
              cachedPipes.delete(pipeKey);
            }, 30000)
          });
        } else {
          const target = role === "receiver" ? s.senderWs : s.receiverWs;
          safeSendJson(target, msg);
        }
        break;
      }
      case "FILE_START":
      case "FILE_END":
      case "TRANSFER_DONE":
      case "DECLINE":
      case "CANCEL": {
        const code = String(msg.code || boundCode || "").trim();
        const s = sessions.get(code);
        if (!s) return;
        const target = role === "receiver" ? s.senderWs : s.receiverWs;
        safeSendJson(target, msg);
        if (msg.type === "DECLINE" || msg.type === "CANCEL" || msg.type === "TRANSFER_DONE") {
          if (s.reattachTimer) {
            clearTimeout(s.reattachTimer);
            s.reattachTimer = null;
          }
          cleanupSessionPipes(code);
          sessions.delete(code);
        }
        break;
      }
    }
  });

  ws.on("close", (closeCode) => {
    if (!boundCode) return;
    const s = sessions.get(boundCode);
    if (!s) return;
    if (role === "sender") {
      if (s.senderWs === ws) {
        const allowReattachGrace = closeCode === 4000 || (closeCode !== 1000 && s.streamingActive);
        if (allowReattachGrace) {
          const graceMs = closeCode === 4000 ? 15000 : 8000;
          if (s.reattachTimer) clearTimeout(s.reattachTimer);
          s.reattachTimer = setTimeout(() => {
            const latest = sessions.get(boundCode);
            if (!latest || latest.senderWs !== ws) return;
            if (latest.receiverWs && latest.receiverWs.readyState === 1) {
              safeSendJson(latest.receiverWs, { type: "CANCEL", code: boundCode, message: "Sender disconnected." });
              latest.receiverWs.close();
            }
            cleanupSessionPipes(boundCode);
            sessions.delete(boundCode);
          }, graceMs);
        } else {
          if (s.receiverWs && s.receiverWs.readyState === 1) {
            safeSendJson(s.receiverWs, { type: "CANCEL", code: boundCode, message: "Sender cancelled transfer." });
            s.receiverWs.close();
          }
          cleanupSessionPipes(boundCode);
          sessions.delete(boundCode);
        }
      }
    } else if (role === "receiver") {
      if (s.receiverWs === ws) {
        s.receiverWs = null;
        if (closeCode === 4000) {
          s.streamingActive = false;
        } else if (s.streamingActive) {
          cleanupSessionPipes(boundCode);
          if (s.senderWs && s.senderWs.readyState === 1) {
            safeSendJson(s.senderWs, { type: "CANCEL", code: boundCode, message: "Receiver cancelled transfer." });
          }
          if (s.reattachTimer) clearTimeout(s.reattachTimer);
          sessions.delete(boundCode);
        }
      }
    }
  });
});

// Keep idle waiting sessions alive through cloud load balancers and clean stale ones
const heartbeatInterval = setInterval(() => {
  wss.clients.forEach((ws) => {
    if (ws.isAlive === false) return ws.terminate();
    ws.isAlive = false;
    ws.ping();
  });
  const cutoff = Date.now() - 2 * 60 * 60 * 1000;
  for (const [code, s] of sessions.entries()) {
    if (s.createdAt && s.createdAt < cutoff && !s.receiverWs) {
      cleanupSessionPipes(code);
      sessions.delete(code);
    }
  }
}, 20000);

wss.on("close", () => clearInterval(heartbeatInterval));

server.keepAliveTimeout = 65000;
server.headersTimeout = 66000;
server.requestTimeout = 0;

server.listen(PORT, () => {
  console.log(`AeroDrop zero-wait relay listening on :${PORT}`);
});
