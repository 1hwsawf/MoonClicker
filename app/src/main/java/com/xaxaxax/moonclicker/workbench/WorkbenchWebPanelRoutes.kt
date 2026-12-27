package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.PersistentLogStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.call
import io.ktor.server.request.receiveText
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
data class PairTokenRequest(val token: String = "")

/**
 * 局域网扫码配对与内置 Web 调试面板路由：
 * - `POST /pair/token`：核销二维码中的一次性配对令牌并换发持久化 Bearer Token；
 * - `GET /web` & `GET /web/`：返回零外部依赖的离线 Web 调试面板（实时投屏、可视化取色与多点找色生成、在线 Lua REPL）。
 */
fun Route.webPanelRoutes(
    authStore: WorkbenchAuthStore?,
    logStore: PersistentLogStore?,
) {
    post("/pair/token") {
        if (authStore == null) {
            call.respondText("Pairing unsupported", status = HttpStatusCode.NotImplemented)
            return@post
        }
        val bodyText = readBoundedUtf8Body(call, WorkbenchServer.MAX_PAIR_BODY_BYTES)
        if (bodyText == null) {
            call.respondText("Pairing request body too large", status = HttpStatusCode.PayloadTooLarge)
            return@post
        }
        val oneTimeToken = bodyText.takeIf { it.isNotBlank() }?.let { body ->
            runCatching { Json.decodeFromString<PairTokenRequest>(body).token }.getOrNull()
        } ?: call.request.queryParameters["token"] ?: ""

        when (val result = authStore.pairWithOneTimeToken(oneTimeToken)) {
            is PairResult.Success -> {
                logStore?.append(
                    "_system_workbench",
                    "[AUTH] QR one-time token pairing succeeded; pairedClients=${authStore.authorizedTokens.value.size}",
                )
                call.respondText(
                    Json.encodeToString(PairResponse(result.token)),
                    ContentType.Application.Json,
                    HttpStatusCode.OK,
                )
            }
            is PairResult.InvalidPin -> {
                logStore?.append("_system_workbench", "[AUTH] QR one-time token pairing failed: invalid token")
                call.respondText("Invalid pairing token", status = HttpStatusCode.Unauthorized)
            }
            is PairResult.LockedOut -> {
                logStore?.append("_system_workbench", "[AUTH] QR pairing locked out for ${result.retryAfterSeconds}s")
                call.respondText(
                    "Too many failed attempts. Try again in ${result.retryAfterSeconds} seconds.",
                    status = HttpStatusCode.TooManyRequests,
                )
            }
            is PairResult.PairingModeInactive -> {
                call.respondText("Pairing mode is not active", status = HttpStatusCode.Forbidden)
            }
        }
    }

    val serveWebPanel: suspend io.ktor.server.application.ApplicationCall.() -> Unit = {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("X-Content-Type-Options", "nosniff")
        response.header("X-Frame-Options", "DENY")
        respondText(WEB_DEBUG_PANEL_HTML, ContentType.Text.Html.withParameter("charset", "utf-8"))
    }
    get("/web") { call.serveWebPanel() }
    get("/web/") { call.serveWebPanel() }
}

private val WEB_DEBUG_PANEL_HTML = """
<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1" />
<title>MoonClicker Web 调试面板</title>
<style>
  :root {
    --bg: #0f172a; --panel: #1e293b; --border: #334155;
    --text: #f1f5f9; --muted: #94a3b8; --accent: #38bdf8;
    --ok: #22c55e; --err: #f87171; --warn: #fbbf24;
  }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: system-ui, -apple-system, sans-serif; background: var(--bg); color: var(--text); }
  header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px;
    padding: 12px 18px; background: var(--panel); border-bottom: 1px solid var(--border); }
  header h1 { margin: 0; font-size: 16px; display: flex; align-items: center; gap: 8px; }
  .badge { font-size: 12px; padding: 2px 8px; border-radius: 999px; background: #0ea5e922; color: var(--accent); border: 1px solid #0ea5e955; }
  .badge.ok { background: #22c55e22; color: var(--ok); border-color: #22c55e55; }
  .badge.err { background: #f8717122; color: var(--err); border-color: #f8717155; }
  main { display: grid; grid-template-columns: minmax(320px, 1.2fr) minmax(320px, 1fr); gap: 14px; padding: 14px; }
  @media (max-width: 900px) { main { grid-template-columns: 1fr; } }
  .card { background: var(--panel); border: 1px solid var(--border); border-radius: 10px; padding: 12px; display: flex; flex-direction: column; gap: 10px; }
  .card h2 { margin: 0; font-size: 14px; color: var(--accent); display: flex; justify-content: space-between; align-items: center; }
  .row { display: flex; flex-wrap: wrap; gap: 8px; align-items: center; }
  button, select, input, textarea {
    background: #0f172a; color: var(--text); border: 1px solid var(--border);
    border-radius: 6px; padding: 6px 10px; font-size: 13px; font-family: inherit;
  }
  button { cursor: pointer; background: #1d4ed8; border-color: #2563eb; }
  button.sec { background: #0f172a; border-color: var(--border); }
  button.danger { background: #991b1b; border-color: #dc2626; }
  button:disabled { opacity: 0.45; cursor: not-allowed; }
  #canvasWrap { position: relative; background: #020617; border: 1px solid var(--border); border-radius: 8px;
    min-height: 260px; display: flex; align-items: center; justify-content: center; overflow: auto; }
  canvas { max-width: 100%; max-height: 68vh; cursor: crosshair; display: block; }
  .swatch { width: 18px; height: 18px; border-radius: 4px; border: 1px solid #fff6; display: inline-block; vertical-align: middle; }
  .mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }
  #pickedList { max-height: 150px; overflow: auto; display: flex; flex-direction: column; gap: 4px; }
  .pickItem { display: flex; align-items: center; justify-content: space-between; gap: 8px;
    background: #0f172a; padding: 4px 8px; border-radius: 6px; border: 1px solid var(--border); }
  pre { margin: 0; padding: 8px; background: #020617; border: 1px solid var(--border); border-radius: 6px;
    overflow: auto; max-height: 180px; white-space: pre-wrap; word-break: break-all; }
  textarea { width: 100%; min-height: 96px; resize: vertical; }
  #authPanel { max-width: 440px; margin: 40px auto; }
  .hidden { display: none !important; }
  .hint { color: var(--muted); font-size: 12px; }
</style>
</head>
<body>
<header>
  <h1>MoonClicker Web 调试面板 <span id="statusBadge" class="badge">未连接</span></h1>
  <div class="row">
    <span id="deviceInfo" class="hint mono"></span>
    <button id="logoutBtn" class="sec hidden" onclick="logout()">断开连接</button>
  </div>
</header>

<section id="authPanel" class="card">
  <h2>局域网配对登录</h2>
  <div id="authMsg" class="hint">请扫描手机端二维码自动登录，或输入 6 位配对 PIN 码。</div>
  <div class="row">
    <input id="pinInput" placeholder="6 位 PIN 码" maxlength="6" style="flex:1" />
    <button onclick="pairWithPin()">PIN 配对</button>
  </div>
  <div class="row">
    <input id="tokenInput" placeholder="或直接粘贴已有 Bearer Token" style="flex:1" />
    <button class="sec" onclick="useManualToken()">使用 Token</button>
  </div>
</section>

<main id="workspace" class="hidden">
  <section class="card">
    <h2>
      <span>实时投屏 &amp; 可视化取色</span>
      <span id="hoverInfo" class="mono hint">悬停画面查看坐标与颜色</span>
    </h2>
    <div class="row">
      <select id="displaySelect"></select>
      <select id="modeSelect">
        <option value="pick">模式：取色</option>
        <option value="tap">模式：点击注入</option>
      </select>
      <select id="intervalSelect" onchange="updateAutoRefresh()">
        <option value="0">刷新：手动</option>
        <option value="500">刷新：0.5s</option>
        <option value="1000" selected>刷新：1s</option>
        <option value="2000">刷新：2s</option>
      </select>
      <button onclick="refreshDisplays()">刷新屏幕列表</button>
      <button class="sec" onclick="captureOnce()">截屏</button>
    </div>
    <div id="canvasWrap">
      <canvas id="screenCanvas"></canvas>
    </div>
    <div class="row">
      <span class="swatch" id="curSwatch"></span>
      <span id="curColorText" class="mono hint">尚未取色</span>
      <button class="sec" onclick="clearPicked()">清空取色点</button>
      <button class="sec" onclick="copyLuaSnippet()">复制 Lua 代码</button>
    </div>
    <div id="pickedList" class="mono"></div>
    <pre id="luaSnippet" class="mono">-- 点击画面取色后自动生成 vision.match_color / find_multi_color 代码</pre>
  </section>

  <section class="card">
    <h2>
      <span>在线 Lua REPL</span>
      <span id="replStatus" class="mono hint">未打开</span>
    </h2>
    <div class="row">
      <button id="replOpenBtn" onclick="openRepl()">打开 REPL</button>
      <button id="replResetBtn" class="sec" onclick="resetRepl()" disabled>重置</button>
      <button id="replInterruptBtn" class="sec" onclick="interruptRepl()" disabled>中断</button>
      <button id="replCloseBtn" class="danger" onclick="closeRepl()" disabled>关闭</button>
    </div>
    <textarea id="replCode" class="mono" placeholder="输入 Lua 代码，例如：&#10;local c = vision.get_color(100, 200)&#10;print(string.format('0x%06X', c))"></textarea>
    <div class="row">
      <button id="replEvalBtn" onclick="evalRepl()" disabled>执行 (Ctrl+Enter)</button>
      <button class="sec" onclick="clearReplOutput()">清空输出</button>
    </div>
    <pre id="replOutput" class="mono"></pre>
  </section>
</main>

<script>
const TOKEN_KEY = 'moonclicker_workbench_token';
let token = localStorage.getItem(TOKEN_KEY) || '';
let refreshTimer = null;
let logicalW = 0, logicalH = 0;
let pickedPoints = [];
let replId = null;

const $ = (id) => document.getElementById(id);

function setStatus(text, cls) {
  const el = $('statusBadge');
  el.textContent = text;
  el.className = 'badge' + (cls ? ' ' + cls : '');
}

async function apiFetch(path, opts = {}) {
  const headers = Object.assign({}, opts.headers || {});
  if (token) headers['Authorization'] = 'Bearer ' + token;
  const resp = await fetch(path, Object.assign({}, opts, { headers }));
  if (resp.status === 401) {
    setStatus('认证失效', 'err');
    showAuth('令牌已失效，请重新扫码或使用 PIN 码配对。');
    throw new Error('Unauthorized');
  }
  return resp;
}

function showAuth(msg) {
  stopAutoRefresh();
  $('authPanel').classList.remove('hidden');
  $('workspace').classList.add('hidden');
  $('logoutBtn').classList.add('hidden');
  if (msg) $('authMsg').textContent = msg;
}

async function enterWorkspace() {
  $('authPanel').classList.add('hidden');
  $('workspace').classList.remove('hidden');
  $('logoutBtn').classList.remove('hidden');
  try {
    const dev = await (await apiFetch('/device')).json();
    $('deviceInfo').textContent = dev.name + ' · v' + dev.protocolVersion;
    setStatus('已连接', 'ok');
    await refreshDisplays();
    updateAutoRefresh();
  } catch (e) {
    setStatus('连接失败', 'err');
  }
}

async function pairWithOneTimeToken(ot) {
  setStatus('正在配对...', '');
  try {
    const resp = await fetch('/pair/token', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ token: ot }),
    });
    if (!resp.ok) {
      const txt = await resp.text();
      setStatus('配对失败', 'err');
      showAuth('扫码配对失败：' + txt);
      return;
    }
    const data = await resp.json();
    token = data.token;
    localStorage.setItem(TOKEN_KEY, token);
    await enterWorkspace();
  } catch (e) {
    setStatus('网络错误', 'err');
    showAuth('网络异常：' + e.message);
  }
}

async function pairWithPin() {
  const pin = $('pinInput').value.trim();
  if (!pin) return;
  const resp = await fetch('/pair', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ pin }),
  });
  if (!resp.ok) {
    $('authMsg').textContent = 'PIN 配对失败：' + await resp.text();
    return;
  }
  const data = await resp.json();
  token = data.token;
  localStorage.setItem(TOKEN_KEY, token);
  await enterWorkspace();
}

function useManualToken() {
  const t = $('tokenInput').value.trim();
  if (!t) return;
  token = t;
  localStorage.setItem(TOKEN_KEY, token);
  enterWorkspace();
}

function logout() {
  stopAutoRefresh();
  token = '';
  localStorage.removeItem(TOKEN_KEY);
  setStatus('未连接', '');
  showAuth('已断开连接。');
}

async function refreshDisplays() {
  const resp = await apiFetch('/displays');
  if (!resp.ok) return;
  const list = await resp.json();
  const sel = $('displaySelect');
  const prev = sel.value;
  sel.innerHTML = '';
  for (const d of list) {
    const opt = document.createElement('option');
    opt.value = d.id;
    opt.textContent = '#' + d.id + ' ' + d.name + ' (' + d.width + 'x' + d.height + ')';
    sel.appendChild(opt);
  }
  if (prev && [...sel.options].some(o => o.value === prev)) sel.value = prev;
  await captureOnce();
}

async function captureOnce() {
  const id = $('displaySelect').value;
  if (id === '') return;
  try {
    const resp = await apiFetch('/displays/' + encodeURIComponent(id) + '/screenshot?maxEdge=960');
    if (!resp.ok) return;
    logicalW = parseInt(resp.headers.get('X-Display-Width') || '0', 10);
    logicalH = parseInt(resp.headers.get('X-Display-Height') || '0', 10);
    const blob = await resp.blob();
    const url = URL.createObjectURL(blob);
    const img = new Image();
    img.onload = () => {
      const canvas = $('screenCanvas');
      canvas.width = img.width;
      canvas.height = img.height;
      const ctx = canvas.getContext('2d', { willReadFrequently: true });
      ctx.drawImage(img, 0, 0);
      URL.revokeObjectURL(url);
    };
    img.src = url;
  } catch (e) { /* handled */ }
}

function stopAutoRefresh() {
  if (refreshTimer) { clearInterval(refreshTimer); refreshTimer = null; }
}

function updateAutoRefresh() {
  stopAutoRefresh();
  const ms = parseInt($('intervalSelect').value, 10);
  if (ms > 0) refreshTimer = setInterval(captureOnce, ms);
}

function readCanvasPoint(evt) {
  const canvas = $('screenCanvas');
  if (!canvas.width || !canvas.height) return null;
  const rect = canvas.getBoundingClientRect();
  const nx = Math.max(0, Math.min(1, (evt.clientX - rect.left) / rect.width));
  const ny = Math.max(0, Math.min(1, (evt.clientY - rect.top) / rect.height));
  const cx = Math.min(canvas.width - 1, Math.floor(nx * canvas.width));
  const cy = Math.min(canvas.height - 1, Math.floor(ny * canvas.height));
  const px = canvas.getContext('2d', { willReadFrequently: true }).getImageData(cx, cy, 1, 1).data;
  const hex = ((px[0] << 16) | (px[1] << 8) | px[2]).toString(16).toUpperCase().padStart(6, '0');
  const lx = logicalW > 0 ? Math.round(nx * (logicalW - 1)) : cx;
  const ly = logicalH > 0 ? Math.round(ny * (logicalH - 1)) : cy;
  return { nx, ny, lx, ly, hex };
}

$('screenCanvas').addEventListener('mousemove', (evt) => {
  const p = readCanvasPoint(evt);
  if (!p) return;
  $('hoverInfo').textContent = '(' + p.lx + ', ' + p.ly + ') #' + p.hex;
});

$('screenCanvas').addEventListener('click', async (evt) => {
  const p = readCanvasPoint(evt);
  if (!p) return;
  if ($('modeSelect').value === 'tap') {
    const id = $('displaySelect').value;
    await apiFetch('/displays/' + encodeURIComponent(id) + '/input', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ points: [[p.nx, p.ny]], durationMs: 60 }),
    });
    setTimeout(captureOnce, 250);
    return;
  }
  pickedPoints.push(p);
  $('curSwatch').style.background = '#' + p.hex;
  $('curColorText').textContent = '(' + p.lx + ', ' + p.ly + ') 0x' + p.hex;
  renderPicked();
});

function renderPicked() {
  const list = $('pickedList');
  list.innerHTML = '';
  pickedPoints.forEach((p, idx) => {
    const row = document.createElement('div');
    row.className = 'pickItem';
    row.innerHTML = '<span><span class="swatch" style="background:#' + p.hex + '"></span> #' + (idx + 1) +
      ' (' + p.lx + ', ' + p.ly + ') 0x' + p.hex + '</span>' +
      '<button class="sec" onclick="removePick(' + idx + ')">删</button>';
    list.appendChild(row);
  });
  if (pickedPoints.length === 0) {
    $('luaSnippet').textContent = '-- 点击画面取色后自动生成 vision.match_color / find_multi_color 代码';
    return;
  }
  const base = pickedPoints[0];
  let code = 'local ok = vision.match_color(' + base.lx + ', ' + base.ly + ', 0x' + base.hex + ', 16)\n';
  if (pickedPoints.length > 1) {
    const offsets = pickedPoints.slice(1).map(p => (p.lx - base.lx) + '|' + (p.ly - base.ly) + '|0x' + p.hex).join(',');
    const w = logicalW || 1080, h = logicalH || 1920;
    code += 'local x, y = vision.find_multi_color(0x' + base.hex + ', "' + offsets + '", 0, 0, ' + w + ', ' + h + ', 0.9)';
  }
  $('luaSnippet').textContent = code;
}

function removePick(idx) { pickedPoints.splice(idx, 1); renderPicked(); }
function clearPicked() { pickedPoints = []; renderPicked(); }
function copyLuaSnippet() {
  navigator.clipboard?.writeText($('luaSnippet').textContent).catch(() => {});
}

function setReplUi(open) {
  $('replStatus').textContent = open ? ('会话 ' + replId) : '未打开';
  $('replResetBtn').disabled = !open;
  $('replInterruptBtn').disabled = !open;
  $('replCloseBtn').disabled = !open;
  $('replEvalBtn').disabled = !open;
}

function appendRepl(line) {
  const out = $('replOutput');
  out.textContent += (out.textContent ? '\n' : '') + line;
  out.scrollTop = out.scrollHeight;
}

async function openRepl() {
  const displayId = parseInt($('displaySelect').value || '0', 10);
  const resp = await apiFetch('/repl/open', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ displayId }),
  });
  if (!resp.ok) { appendRepl('[ERR] 打开 REPL 失败: ' + await resp.text()); return; }
  const data = await resp.json();
  replId = data.id;
  setReplUi(true);
  appendRepl('[OK] REPL 已打开: ' + replId + ' (display=' + data.displayId + ')');
}

async function resetRepl() {
  if (!replId) return;
  const resp = await apiFetch('/repl/' + encodeURIComponent(replId) + '/reset', { method: 'POST' });
  appendRepl(resp.ok ? '[OK] REPL 已重置' : '[ERR] 重置失败: ' + await resp.text());
}

async function interruptRepl() {
  if (!replId) return;
  const resp = await apiFetch('/repl/' + encodeURIComponent(replId) + '/interrupt', { method: 'POST' });
  appendRepl(resp.ok ? '[OK] 已发送中断信号' : '[ERR] 中断失败');
}

async function closeRepl() {
  if (!replId) return;
  await apiFetch('/repl/' + encodeURIComponent(replId) + '/close', { method: 'POST' });
  appendRepl('[OK] REPL 已关闭: ' + replId);
  replId = null;
  setReplUi(false);
}

async function evalRepl() {
  if (!replId) return;
  const code = $('replCode').value;
  if (!code.trim()) return;
  appendRepl('> ' + code);
  const resp = await apiFetch('/repl/' + encodeURIComponent(replId) + '/eval', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ code, client: 'web-panel' }),
  });
  if (!resp.ok) { appendRepl('[ERR] ' + await resp.text()); return; }
  const data = await resp.json();
  appendRepl('[' + data.status + '] ' + (data.output || '(无输出)'));
}

function clearReplOutput() { $('replOutput').textContent = ''; }

$('replCode').addEventListener('keydown', (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key === 'Enter') { e.preventDefault(); evalRepl(); }
});

(async function bootstrap() {
  const params = new URLSearchParams(window.location.search);
  const ot = params.get('ot');
  if (ot) {
    history.replaceState(null, '', '/web');
    await pairWithOneTimeToken(ot);
    return;
  }
  if (token) {
    await enterWorkspace();
  } else {
    showAuth('请扫描手机端二维码自动登录，或输入 6 位配对 PIN 码。');
  }
})();
</script>
</body>
</html>
""".trimIndent()
