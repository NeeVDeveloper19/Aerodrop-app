package com.example.sendanywhere.network

object WebPortalHtml {
    fun buildHtml(deviceName: String): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8" />
<meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0" />
<title>AeroDrop • Liquid Glass Bridge</title>
<style>
  :root {
    --bg: #04060D;
    --glass: rgba(16, 24, 48, 0.56);
    --glass-hi: rgba(255, 255, 255, 0.14);
    --border: rgba(255, 255, 255, 0.22);
    --text: #F8FAFC;
    --muted: #A8B5CC;
    --blue: #0A84FF;
    --cyan: #5AC8FA;
    --emerald: #30D158;
  }
  * { box-sizing: border-box; font-family: -apple-system, BlinkMacSystemFont, "SF Pro Display", "Inter", system-ui, sans-serif; }
  body {
    margin: 0; min-height: 100vh; color: var(--text);
    background:
      radial-gradient(circle at 18% 12%, rgba(10,132,255,0.34), transparent 48%),
      radial-gradient(circle at 82% 28%, rgba(90,200,250,0.24), transparent 46%),
      radial-gradient(circle at 28% 82%, rgba(94,92,230,0.28), transparent 50%),
      radial-gradient(circle at 85% 88%, rgba(48,209,88,0.18), transparent 45%),
      var(--bg);
    padding: 22px 16px 44px;
    display: flex; justify-content: center;
  }
  .wrap { width: 100%; max-width: 520px; }
  .header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 18px; }
  .brand { display: flex; align-items: center; gap: 10px; font-weight: 800; font-size: 21px; letter-spacing: -0.4px; }
  .dot { width: 13px; height: 13px; border-radius: 99px; background: linear-gradient(135deg, var(--blue), var(--cyan)); box-shadow: 0 0 16px var(--cyan); }
  .pill {
    font-size: 12px; padding: 7px 14px; border-radius: 999px;
    background: rgba(255,255,255,0.10);
    backdrop-filter: blur(22px) saturate(180%); -webkit-backdrop-filter: blur(22px) saturate(180%);
    color: var(--cyan); border: 1px solid rgba(255,255,255,0.25);
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.35); font-weight: 600;
  }
  .card {
    background: linear-gradient(160deg, rgba(255,255,255,0.11), rgba(16,24,48,0.52));
    backdrop-filter: blur(30px) saturate(190%); -webkit-backdrop-filter: blur(30px) saturate(190%);
    border: 1px solid var(--border); border-radius: 28px; padding: 22px; margin-bottom: 16px;
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.38), inset 0 -1px 0 rgba(255,255,255,0.08), 0 24px 60px rgba(0,0,0,0.45);
  }
  h2 { margin: 0 0 6px; font-size: 18px; font-weight: 700; }
  p { margin: 0 0 14px; color: var(--muted); font-size: 14px; line-height: 1.5; }
  .code-badge {
    display: inline-block; font-size: 28px; font-weight: 800; letter-spacing: 5px;
    padding: 10px 18px; border-radius: 18px;
    background: rgba(10,132,255,0.18);
    border: 1px solid rgba(90,200,250,0.45);
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.35);
    color: #F0F9FF; margin: 4px 0 14px;
  }
  .file-row {
    display: flex; align-items: center; justify-content: space-between; gap: 12px;
    padding: 12px 14px; border-radius: 18px; background: rgba(255,255,255,0.07);
    border: 1px solid rgba(255,255,255,0.14);
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.2); margin-bottom: 10px;
  }
  .file-name { font-weight: 600; font-size: 14px; word-break: break-all; }
  .file-size { font-size: 12px; color: var(--muted); margin-top: 2px; }
  .btn {
    border: none; border-radius: 999px; padding: 13px 18px; font-weight: 700; font-size: 14px;
    cursor: pointer; transition: transform .15s cubic-bezier(.2,.8,.2,1);
    display: inline-flex; align-items: center; justify-content: center; gap: 8px; text-decoration: none;
  }
  .btn:active { transform: scale(0.96); }
  .btn-primary {
    background: linear-gradient(135deg, var(--emerald), #25B84B);
    color: #022C16; width: 100%;
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.5), 0 10px 28px rgba(48,209,88,0.25);
  }
  .btn-dl {
    background: rgba(10,132,255,0.26); color: #E0F2FE;
    border: 1px solid rgba(90,200,250,0.45);
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.35); white-space: nowrap;
  }
  .upload-zone {
    display: block;
    border: 1.5px dashed rgba(90,200,250,0.5); border-radius: 22px; padding: 24px 16px;
    text-align: center; cursor: pointer;
    background: rgba(10,132,255,0.09);
    box-shadow: inset 0 1px 0 rgba(255,255,255,0.22);
  }
  .progress-wrap { margin-top: 12px; display: none; }
  .bar-bg { height: 9px; border-radius: 99px; background: rgba(255,255,255,0.1); overflow: hidden; }
  .bar-fill { height: 100%; width: 0%; background: linear-gradient(90deg, var(--blue), var(--cyan)); transition: width .15s linear; }
  .status { font-size: 13px; color: var(--cyan); margin-top: 8px; font-weight: 600; }
</style>
</head>
<body>
<div class="wrap">
  <div class="header">
    <div class="brand"><span class="dot"></span>AeroDrop</div>
    <span class="pill">Liquid Glass Bridge</span>
  </div>

  <div class="card" id="appBanner" style="display:none;border-color:rgba(48,209,88,0.45);background:linear-gradient(155deg, rgba(48,209,88,0.18), rgba(10,132,255,0.22));">
    <h2 style="margin-bottom:4px;">Open Directly in AeroDrop App</h2>
    <p style="margin-bottom:12px;">Tap below to accept and stream at full native Wi-Fi speed inside AeroDrop.</p>
    <a id="openAppBtn" class="btn btn-dl" style="display:block;text-align:center;text-decoration:none;width:100%;">Open in AeroDrop App</a>
  </div>

  <div class="card" id="receiveCard">
    <h2>Incoming Zero-Wait Stream</h2>
    <p>Connected directly to <strong>${escapeHtml(deviceName)}</strong>. No cloud upload wait — streams straight to your Apple or Desktop device.</p>
    <div id="offerContent"><p style="color:#94A3B8;">Checking for active files...</p></div>
  </div>

  <div class="card">
    <h2>Send from iPhone / iPad / Mac</h2>
    <p>Pick any 4K video, photo, or large file to stream live to <strong>${escapeHtml(deviceName)}</strong>.</p>
    <label class="upload-zone" for="fileInput">
      <div style="font-size:28px;margin-bottom:6px;">⚡</div>
      <div style="font-weight:700;font-size:15px;">Tap to Pick Files</div>
      <div style="font-size:12px;color:var(--muted);margin-top:4px;">iOS Safari • iPadOS • macOS • Desktop</div>
    </label>
    <input id="fileInput" type="file" multiple style="display:none" />
    <div class="progress-wrap" id="upProgressWrap">
      <div class="bar-bg"><div class="bar-fill" id="upBar"></div></div>
      <div class="status" id="upStatus">Waiting for receiver acceptance...</div>
    </div>
  </div>
</div>

<script>
(function checkAndroidAppHandoff() {
  const params = new URLSearchParams(location.search);
  const code = (params.get('code') || '').replace(/\D/g, '').slice(0, 6);
  const isAndroid = /Android/i.test(navigator.userAgent || '');
  if (isAndroid && code.length === 6) {
    const fallbackParams = new URLSearchParams(location.search);
    fallbackParams.set('web', '1');
    fallbackParams.delete('auto');
    const fallbackUrl = location.origin + location.pathname + '?' + fallbackParams.toString();
    const intentUrl = 'intent://code/' + code +
      '?direct=' + encodeURIComponent(location.origin) +
      '&auto=1#Intent;scheme=aerodrop;package=com.example.sendanywhere;S.browser_fallback_url=' +
      encodeURIComponent(fallbackUrl) + ';end';
    const banner = document.getElementById('appBanner');
    const btn = document.getElementById('openAppBtn');
    if (banner && btn) {
      btn.href = intentUrl;
      banner.style.display = 'block';
    }
    if (params.get('auto') === '1' && params.get('web') !== '1') {
      try { window.location.replace(intentUrl); } catch (e) {}
    }
  }
})();

function fmtBytes(b) {
  if (!b || b <= 0) return '0 B';
  const u = ['B','KB','MB','GB']; let i = 0;
  while (b >= 1024 && i < u.length - 1) { b /= 1024; i++; }
  return b.toFixed(i >= 2 ? 2 : 1) + ' ' + u[i];
}

let lastOfferHash = '';
async function refreshInfo() {
  try {
    const res = await fetch('/api/info');
    const data = await res.json();
    const box = document.getElementById('offerContent');
    if (!data.active || !data.files || data.files.length === 0) {
      if (lastOfferHash !== 'empty') {
        lastOfferHash = 'empty';
        box.innerHTML = '<p style="color:#94A3B8;margin:0;">No files are currently being shared from Android. Pick files in the app to stream them here instantly.</p>';
      }
      return;
    }
    const hash = data.code + ':' + data.files.length + ':' + data.totalBytes;
    if (hash === lastOfferHash) return;
    lastOfferHash = hash;

    let html = '<div class="code-badge">' + data.code.slice(0,3) + ' ' + data.code.slice(3) + '</div>';
    html += '<p style="margin-bottom:12px;">Total: <strong>' + fmtBytes(data.totalBytes) + '</strong> (' + data.files.length + ' file' + (data.files.length > 1 ? 's' : '') + ')</p>';
    data.files.forEach(f => {
      html += '<div class="file-row">' +
        '<div><div class="file-name">' + f.name + '</div><div class="file-size">' + fmtBytes(f.sizeBytes) + '</div></div>' +
        '<button class="btn btn-dl" onclick="acceptAndDownload(' + f.index + ', \'' + data.code + '\')">Download</button>' +
      '</div>';
    });
    if (data.files.length > 1) {
      html += '<button class="btn btn-primary" onclick="downloadAll(\'' + data.code + '\', ' + data.files.length + ')">Accept &amp; Download All</button>';
    }
    box.innerHTML = html;
  } catch (e) {}
}

async function acceptAndDownload(index, code) {
  try { await fetch('/api/accept?code=' + encodeURIComponent(code), { method: 'POST' }); } catch(e) {}
  window.location.href = '/api/download/' + index + '?code=' + encodeURIComponent(code);
}

async function downloadAll(code, count) {
  try { await fetch('/api/accept?code=' + encodeURIComponent(code), { method: 'POST' }); } catch(e) {}
  for (let i = 0; i < count; i++) {
    setTimeout(() => {
      const a = document.createElement('a');
      a.href = '/api/download/' + i + '?code=' + encodeURIComponent(code);
      a.download = '';
      document.body.appendChild(a);
      a.click();
      a.remove();
    }, i * 650);
  }
}

document.getElementById('fileInput').addEventListener('change', async (ev) => {
  const files = Array.from(ev.target.files || []);
  if (!files.length) return;
  const wrap = document.getElementById('upProgressWrap');
  const bar = document.getElementById('upBar');
  const status = document.getElementById('upStatus');
  wrap.style.display = 'block';

  for (let i = 0; i < files.length; i++) {
    const file = files[i];
    bar.style.width = '0%';
    status.textContent = 'Asking ' + '${escapeJs(deviceName)}' + ' to accept ' + file.name + '...';
    await new Promise((resolve) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', '/api/upload', true);
      xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
      xhr.setRequestHeader('X-File-Size', String(file.size));
      xhr.setRequestHeader('X-Mime-Type', file.type || 'application/octet-stream');
      xhr.setRequestHeader('X-Sender-Name', navigator.platform || 'Apple / Web Device');
      const startedAt = Date.now();
      xhr.upload.onprogress = (e) => {
        if (e.lengthComputable) {
          const pct = Math.round((e.loaded / e.total) * 100);
          const elapsed = Math.max(0.1, (Date.now() - startedAt) / 1000);
          const speed = e.loaded / elapsed;
          const mbps = (speed / (1024 * 1024)).toFixed(1);
          bar.style.width = pct + '%';
          status.textContent = 'Streaming ' + file.name + ' (' + pct + '% • ' + mbps + ' MB/s)';
        }
      };
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          bar.style.width = '100%';
          status.textContent = 'Delivered ' + file.name + '!';
        } else {
          status.textContent = 'Transfer declined or failed (' + xhr.status + ')';
        }
        resolve();
      };
      xhr.onerror = () => {
        status.textContent = 'Connection error while streaming.';
        resolve();
      };
      xhr.send(file);
    });
  }
});

refreshInfo();
setInterval(refreshInfo, 2000);
</script>
</body>
</html>
    """.trimIndent()

    private fun escapeHtml(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun escapeJs(text: String): String =
        text.replace("\\", "\\\\").replace("'", "\\'")
}
