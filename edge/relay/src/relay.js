// 片源查询的边缘转发。
//
// 网页查资源站要经过 /api/relay（大多数资源站不允许跨域，见 docs/playback.md）。源站在德国，
// 每次查询都要 用户 → Cloudflare 机房 → 德国 → 资源站 → 德国 → 机房 → 用户。这个 Worker 挂在同一个路径上，
// 在离用户最近的机房直接去资源站取，不再绕到源站。页面上的代码不用改。
//
// 规则和源站的转发（internal/relay/relay.go）一致：只转发文本，最多 2 MB、8 秒，最多跳转 3 次，
// 一律以纯文本交回，状态码的含义也一样（对方超时 504、连不上 502）。不记录转发的地址。
//
// 拿不准的一律交回源站，由源站照原来的方式处理：
//   - 没有通行证、通行证不对或快过期、通行证和这次带的登录凭证对不上（退出登录、换了账号）：
//     源站会检查登录并补发通行证，见 internal/relay/token.go；
//   - 目标是 IP 地址、带了非标准端口、或者就是本站（内网检查和特殊端口交给源站）；
//   - 还没配置密钥；Worker 自己出了意外（见 index.js）；免费额度用完时路由设成"放行"，请求直接到源站。

export const TOKEN_COOKIE = 'mv_relay';
export const SESSION_COOKIE = 'mv_session';
const TOKEN_CONTEXT = 'moovie-relay-v2\n';
const TOKEN_MARGIN = 5 * 60 * 1000; // 剩下不到 5 分钟就交回源站续发，免得刚好在路上过期
const MAX_BODY = 2 << 20;
const TIMEOUT = 8000;
const MAX_REDIRECTS = 3;
const NOT_TEXT = ['video/', 'audio/', 'image/', 'mpegurl', 'octet-stream'];
const USER_AGENT = 'Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36';

const encoder = new TextEncoder();

function base64url(bytes) {
  let text = '';
  for (const byte of new Uint8Array(bytes)) text += String.fromCharCode(byte);
  return btoa(text).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
}

function sameText(a, b) {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

/**
 * 校验通行证，返回用户 ID；不对、过期或快过期、和这次带的登录凭证 session 对不上时返回 null。
 * 格式见 internal/relay/token.go：<用户 ID>.<到期秒数>.<登录凭证摘要>.<签名>。
 */
export async function verifyToken(secret, value, session, now = Date.now()) {
  const parts = String(value ?? '').split('.');
  if (!secret || !session || parts.length !== 4 || !/^\d+$/.test(parts[0]) || !/^\d+$/.test(parts[1])) return null;
  const digest = await crypto.subtle.digest('SHA-256', encoder.encode(session));
  if (!sameText(base64url(new Uint8Array(digest).slice(0, 12)), parts[2])) return null;
  const key = await crypto.subtle.importKey('raw', encoder.encode(secret), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign']);
  const signature = await crypto.subtle.sign('HMAC', key, encoder.encode(TOKEN_CONTEXT + parts.slice(0, 3).join('.')));
  if (!sameText(base64url(signature), parts[3])) return null;
  if (Number(parts[1]) * 1000 - now < TOKEN_MARGIN) return null;
  return parts[0];
}

export function readCookie(header, name) {
  for (const part of String(header ?? '').split(';')) {
    const at = part.indexOf('=');
    if (at > 0 && part.slice(0, at).trim() === name) return part.slice(at + 1).trim();
  }
  return '';
}

/**
 * 检查要转发的地址。返回 { url } 表示可以在边缘取；{ origin: true } 表示交回源站；
 * { status, message } 表示直接拒绝。
 */
export function checkTarget(raw, siteHost) {
  let url;
  try { url = new URL(raw); } catch { return { status: 400, message: '地址不正确' }; }
  if ((url.protocol !== 'http:' && url.protocol !== 'https:') || !url.hostname || url.username || url.password) {
    return { status: 400, message: '地址不正确' };
  }
  if (internalHost(url.hostname) || url.port !== '' || url.hostname === siteHost) return { origin: true };
  return { url };
}

// IP 地址、没有点的单段主机名（localhost、容器名）、内网惯用的后缀：在边缘判断不了是不是内网，交给源站按解析出的地址检查。
function internalHost(hostname) {
  return /^[\d.]+$/.test(hostname) || hostname.startsWith('[') || !hostname.includes('.')
    || /\.(local|localhost|internal|intranet|lan|home|corp|arpa)$/i.test(hostname);
}

function errorResponse(status, message) {
  return new Response(JSON.stringify({ error: message }), {
    status,
    headers: {
      'Content-Type': 'application/json; charset=utf-8',
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'X-Relay': 'edge',
    },
  });
}

const ORIGIN = Symbol('交回源站');

// 去资源站取，自己跟随跳转（和源站一样最多 3 次，每一跳都重新检查地址）。返回资源站的最终响应，或者 ORIGIN。
async function fetchTarget(url, siteHost, signal, fetchImpl) {
  for (let hops = 0; ; hops++) {
    const response = await fetchImpl(url.href, {
      method: 'GET',
      redirect: 'manual',
      signal,
      headers: { 'User-Agent': USER_AGENT, Accept: 'application/json, text/xml, */*;q=0.5' },
    });
    const location = response.headers.get('Location');
    if (response.status < 300 || response.status > 399 || !location) return response;
    response.body?.cancel().catch(() => {});
    if (hops >= MAX_REDIRECTS) throw Object.assign(new Error('跳转次数太多'), { code: 502 });
    let next;
    try { next = new URL(location, url); } catch { throw Object.assign(new Error('跳转地址不正确'), { code: 502 }); }
    if (next.protocol !== 'http:' && next.protocol !== 'https:') throw Object.assign(new Error('不允许访问这个地址'), { code: 403 });
    const checked = checkTarget(next.href, siteHost);
    if (checked.origin) return ORIGIN;
    if (checked.status) throw Object.assign(new Error(checked.message), { code: 502 });
    url = checked.url;
  }
}

// 读出正文，超过上限就放弃。
async function readBody(response) {
  const declared = Number(response.headers.get('Content-Length'));
  if (declared > MAX_BODY) {
    response.body?.cancel().catch(() => {});
    return null;
  }
  if (!response.body) return new Uint8Array();
  const reader = response.body.getReader();
  const chunks = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) break;
    total += value.byteLength;
    if (total > MAX_BODY) {
      reader.cancel().catch(() => {});
      return null;
    }
    chunks.push(value);
  }
  const body = new Uint8Array(total);
  let at = 0;
  for (const chunk of chunks) {
    body.set(chunk, at);
    at += chunk.byteLength;
  }
  return body;
}

function charsetOf(contentType) {
  const match = /;\s*charset\s*=\s*"?([A-Za-z0-9._-]+)"?/i.exec(contentType);
  return match ? match[1] : 'utf-8';
}

/**
 * 处理一个请求。env.RELAY_SECRET 是通行证的签名密钥（和源站 .env 的 RELAY_EDGE_SECRET 相同）。
 * fetchImpl 默认是 Worker 的 fetch：用它把原请求交出去，就是交给源站（不会再进到这个 Worker）。
 */
export async function handle(request, env, fetchImpl = fetch) {
  const toOrigin = () => fetchImpl(request);
  const site = new URL(request.url);
  if (request.method !== 'GET' || site.pathname !== '/api/relay') return toOrigin();
  const cookies = request.headers.get('Cookie');
  const session = readCookie(cookies, SESSION_COOKIE);
  if (!(await verifyToken(env?.RELAY_SECRET, readCookie(cookies, TOKEN_COOKIE), session))) return toOrigin();

  const checked = checkTarget(site.searchParams.get('url') ?? '', site.hostname);
  if (checked.origin) return toOrigin();
  if (checked.status) return errorResponse(checked.status, checked.message);

  const signal = AbortSignal.timeout(TIMEOUT);
  let response;
  let body;
  try {
    response = await fetchTarget(checked.url, site.hostname, signal, fetchImpl);
    if (response === ORIGIN) return toOrigin();
    const contentType = (response.headers.get('Content-Type') ?? '').toLowerCase();
    if (NOT_TEXT.some((kind) => contentType.includes(kind))) {
      response.body?.cancel().catch(() => {});
      return errorResponse(415, '只转发文本，不转发视频和图片');
    }
    body = await readBody(response);
  } catch (error) {
    if (error?.name === 'TimeoutError' || error?.name === 'AbortError' || signal.aborted) return errorResponse(504, '对方响应太慢');
    if (error?.code === 403) return errorResponse(403, error.message);
    return errorResponse(502, '连不上对方');
  }
  if (body === null) return errorResponse(413, '内容太大');
  const head = new TextDecoder().decode(body.subarray(0, 64)).trim();
  if (head.startsWith('#EXTM3U')) return errorResponse(415, '只转发文本，不转发视频和图片');

  // Response 只接受 200～599；fetch 实际不会给出 1xx，保险起见当成连不上
  if (response.status < 200 || response.status > 599) return errorResponse(502, '连不上对方');
  const empty = [204, 205, 304].includes(response.status);
  // 一律当纯文本交回：内容是别人网站的，不能让它以本站的身份被当成网页打开。
  return new Response(empty ? null : body, {
    status: response.status,
    headers: {
      'Content-Type': 'text/plain; charset=' + charsetOf(response.headers.get('Content-Type') ?? ''),
      'Content-Security-Policy': "sandbox; default-src 'none'",
      'Cache-Control': 'no-store',
      'X-Content-Type-Options': 'nosniff',
      'X-Relay': 'edge',
    },
  });
}
