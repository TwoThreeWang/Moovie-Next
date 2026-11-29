// 连接电视时，把订阅配置加密交给电视（tv/README.md 第 4.2 节）。服务器只转交密文。
//
// 格式（电视端 tv/app/.../pair/Seal.kt 按同样的步骤解开，两边改动要同步）：
//   1. 电视生成 P-256 密钥对，公钥（SPKI，base64）经服务器交给手机；
//   2. 手机生成一次性 P-256 密钥对，和电视公钥做 ECDH，得到 32 字节共享秘密；
//   3. HKDF-SHA256（salt = 配对码的 UTF-8，info = "moovie-tv-pair-v1"）派生 32 字节 AES-GCM 密钥；
//   4. 用 12 字节随机 IV 加密 JSON 明文；
//   5. 密文写成 "v1.<手机公钥 SPKI>.<IV>.<密文和 16 字节校验码>"，三段都是标准 base64。
import { toBase64, fromBase64 } from './vault.js';

const INFO = new TextEncoder().encode('moovie-tv-pair-v1');
const CURVE = { name: 'ECDH', namedCurve: 'P-256' };

async function aesKey(privateKey, publicKey, code, usage) {
  const shared = await crypto.subtle.deriveBits({ name: 'ECDH', public: publicKey }, privateKey, 256);
  const ikm = await crypto.subtle.importKey('raw', shared, 'HKDF', false, ['deriveKey']);
  return crypto.subtle.deriveKey(
    { name: 'HKDF', hash: 'SHA-256', salt: new TextEncoder().encode(code), info: INFO },
    ikm, { name: 'AES-GCM', length: 256 }, false, [usage],
  );
}

/** 用电视的公钥加密 payload（会被 JSON 序列化）。返回可以直接交给服务器的字符串。 */
export async function sealForTV(tvKey, code, payload) {
  const tvPublic = await crypto.subtle.importKey('spki', fromBase64(tvKey), CURVE, false, []);
  const mine = await crypto.subtle.generateKey(CURVE, true, ['deriveBits']);
  const key = await aesKey(mine.privateKey, tvPublic, code, 'encrypt');
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const plain = new TextEncoder().encode(JSON.stringify(payload));
  const cipher = new Uint8Array(await crypto.subtle.encrypt({ name: 'AES-GCM', iv }, key, plain));
  const spki = new Uint8Array(await crypto.subtle.exportKey('spki', mine.publicKey));
  return ['v1', toBase64(spki), toBase64(iv), toBase64(cipher)].join('.');
}

/** 电视那边的解法，只给测试用：确认上面的格式能被按文档的步骤解开。 */
export async function openSealed(privateKey, code, sealed) {
  const [version, spki, iv, cipher] = String(sealed).split('.');
  if (version !== 'v1' || !spki || !iv || !cipher) throw new Error('格式不对');
  const phone = await crypto.subtle.importKey('spki', fromBase64(spki), CURVE, false, []);
  const key = await aesKey(privateKey, phone, code, 'decrypt');
  const plain = await crypto.subtle.decrypt({ name: 'AES-GCM', iv: fromBase64(iv) }, key, fromBase64(cipher));
  return JSON.parse(new TextDecoder().decode(plain));
}

/** 交给电视的明文：订阅地址和已经解析好的源（电视不用再解析 TVBox 之类的格式）。没有订阅时返回 null。 */
export function tvPayload(subscription) {
  if (!subscription?.url) return null;
  const sources = (subscription.sources ?? []).map(({ key, name, api }) => ({ key, name, api }));
  return { v: 1, subscription: subscription.url, sources };
}
