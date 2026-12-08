import { DEFAULT_PLANS, HIGHLIGHT, Plan, PlanRow, parseJson, toPublicPlan } from './plans'
import { Hono } from 'hono'
import { cors } from 'hono/cors'
import {
  generateCardKey,
  generateToken,
  isValidCardKey,
  normalizeCardKey,
  addDays,
  daysLeft
} from './lib/cards'
import {
  normalizeRelayBaseUrl,
  maskKey,
  modelListPaths,
  parseModelList,
  parsePricingModels,
  relayTimeout
} from './lib/relay'

export interface Env {
  DB: D1Database
  RATE_LIMIT: KVNamespace
  ADMIN_KEY: string
  /** Ed25519 私钥（PKCS#8 DER 的 base64）。缺失时拒绝下发授权数据 */
  SIGNING_KEY?: string
}

interface Card {
  card_key: string
  batch: string
  type: string
  plan?: Plan
  duration_days: number | null
  quota_total: number | null
  quota_used: number
  max_devices: number
  status: string
  activated_at: string | null
  expires_at: string | null
  unbind_count: number
  last_unbind_at: string | null
  created_at: string
  note: string
}

interface Activation {
  id: number
  card_key: string
  device_id: string
  device_name: string
  token: string
  created_at: string
  last_verify: string | null
}

interface ActivateBody {
  card_key?: string
  device_id?: string
  device_name?: string
}
interface AuthBody {
  token?: string
  device_id?: string
}
interface ReportBody extends AuthBody {
  n?: number
}
interface CreateCardsBody {
  count?: number
  type?: string
  plan?: Plan
  duration_days?: number
  quota_total?: number
  max_devices?: number
  batch?: string
  note?: string
}
interface AiChatBody extends AuthBody {
  purpose?: string
  system?: string
  user?: string
  temperature?: number
  model?: string
}
interface AiRelay {
  base_url: string
  api_key: string
  model: string
}
interface AiSettingsBody {
  ai?: {
    base_url?: string | null
    api_key?: string | null
    model?: string | null
  }
}

// ---------------------------------------------------------------- 基础工具

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json; charset=utf-8' }
  })
}

const ok = (data: Record<string, unknown> = {}): Response => json({ success: true, data })
const fail = (status: number, code: string, message: string): Response =>
  json({ success: false, error: { code, message } }, status)

// ---------------------------------------------------------------- 响应签名
//
// 客户端内置 Ed25519 公钥，只认签过名的响应。攻击者把 api-base 指向自建服务端
// 也没用——没有私钥就造不出客户端认可的 payload。私钥只放 Worker secret
// （wrangler secret put SIGNING_KEY），不进仓库、不进客户端。

/** 服务端签发的宽限窗口；客户端离线时只认 grace_until */
const GRACE_HOURS = 72

let cachedSignKey: CryptoKey | null = null
let cachedSignKeySource: string | null = null

function b64url(bytes: Uint8Array): string {
  let binary = ''
  for (const b of bytes) binary += String.fromCharCode(b)
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '')
}

function b64ToBytes(text: string): Uint8Array {
  const normalized = text.replace(/-/g, '+').replace(/_/g, '/')
  const padded = normalized + '='.repeat((4 - (normalized.length % 4)) % 4)
  const binary = atob(padded)
  const bytes = new Uint8Array(binary.length)
  for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i)
  return bytes
}

async function signingKey(env: Env): Promise<CryptoKey | null> {
  const raw = (env.SIGNING_KEY ?? '').trim()
  if (!raw) return null
  if (cachedSignKey && cachedSignKeySource === raw) return cachedSignKey
  try {
    cachedSignKey = await crypto.subtle.importKey(
      'pkcs8', b64ToBytes(raw), { name: 'Ed25519' }, false, ['sign']
    )
    cachedSignKeySource = raw
    return cachedSignKey
  } catch {
    return null
  }
}

/**
 * 客户端信任的成功响应一律走这里：
 *   payload = base64url(UTF-8 JSON of data)
 *   sig     = base64url(Ed25519(payload 的 ASCII 字节))
 * 客户端先验签、再解码，见 LicenseClient#verifyAndUnwrap。
 *
 * 同时保留明文字段 data：1.0.20 及更早的客户端、下载站套餐页都直接读
 * body.data，去掉会让已安装用户和价格页同时坏掉。新客户端只认 payload+sig，
 * 明文 data 不参与任何判定——它是给老版本过渡用的，等老版本淘汰后可删。
 */
async function signedOk(env: Env, data: Record<string, unknown>): Promise<Response> {
  const key = await signingKey(env)
  if (!key) {
    return fail(503, 'SIGNING_NOT_CONFIGURED', '服务端签名密钥未配置，拒绝下发授权数据')
  }
  const payload = b64url(new TextEncoder().encode(JSON.stringify(data)))
  const sigBytes = new Uint8Array(
    await crypto.subtle.sign('Ed25519', key, new TextEncoder().encode(payload))
  )
  return json({ success: true, data, payload, sig: b64url(sigBytes) })
}

/** 每次成功响应都刷新服务端时间与宽限截止点 */
function graceFields(): Record<string, string> {
  const now = new Date()
  return {
    server_time: now.toISOString(),
    grace_until: new Date(now.getTime() + GRACE_HOURS * 3600_000).toISOString()
  }
}

function nowIso(): string {
  return new Date().toISOString()
}

function clampInt(v: unknown, min: number, max: number, dflt: number): number {
  const n = Number(v)
  if (!Number.isFinite(n)) return dflt
  return Math.min(max, Math.max(min, Math.floor(n)))
}

/** 滑动窗口限流：windowSec 内最多 limit 次 */
async function rateLimit(kv: KVNamespace, key: string, limit: number, windowSec: number): Promise<boolean> {
  const raw = await kv.get(key)
  const count = raw === null ? 0 : Number(raw)
  if (Number.isFinite(count) && count >= limit) return false
  await kv.put(key, String(count + 1), { expirationTtl: windowSec })
  return true
}

/**
 * token + 设备校验，返回卡；失败直接返回 Response。
 *
 * 两种失败必须分开报：
 *   token 查不到      → TOKEN_INVALID，token 是伪造的或已被解绑清掉
 *   token 对但设备不符 → DEVICE_MISMATCH，最常见的是把本机数据目录拷到了另一台机器
 * 混成一句话"激活信息无效"的话，用户不知道该重新激活还是该找卖家，
 * 也没法发现自己的卡正在别人机器上跑。
 */
async function authenticate(db: D1Database, token: string, deviceId: string): Promise<{ card: Card } | Response> {
  const activation = await db.prepare('SELECT * FROM activations WHERE token = ?').bind(token).first<Activation>()
  if (!activation) {
    return fail(401, 'TOKEN_INVALID', '激活信息无效，请重新激活')
  }
  if (activation.device_id !== deviceId) {
    return fail(401, 'DEVICE_MISMATCH',
      '当前设备与激活时不一致。若你换了电脑或改了主机名/用户名，请重新激活；'
      + '若并未更换设备，请检查是否有人复制了本机的 JobPilot 数据目录')
  }
  const card = await db.prepare('SELECT * FROM cards WHERE card_key = ?').bind(activation.card_key).first<Card>()
  if (!card || card.status !== 'active') {
    return fail(403, 'CARD_DISABLED', '卡密已被作废')
  }
  return { card }
}

/** 距到期还有几天；null / 已过期返回 0 */
function daysUntil(iso: string | null): number {
  if (!iso) return 0
  const ms = new Date(iso).getTime() - Date.now()
  return ms <= 0 ? 0 : Math.ceil(ms / 86400000)
}

/**
 * 归一档位。
 *
 * <p><b>不合法返回 null，不静默兜底成 trial</b>——静默兜底的话，后台选错档位
 * 不会报错，客户拿到卡才发现权益不对，查起来要绕一圈。调用方拿到 null 自己
 * 决定怎么报（本项目没有全局 onError，抛异常会变成 500 + HTML 错误页）。
 *
 * <p>没传（undefined/null/空串）才兜底成 trial，保持老调用方兼容。
 */
function normalizePlan(v: unknown): Plan | null {
  if (v === undefined || v === null || v === '') {
    return 'trial'
  }
  if (v === 'standard' || v === 'advanced' || v === 'trial') return v
  return null
}

/**
 * 读套餐配置。三个来源按优先级：
 *   1. settings 表的 plans（后台刚保存的，最高优先级——改完立刻生效）
 *   2. plans 表（早先的形态，老库可能还在用）
 *   3. 代码里的 DEFAULT_PLANS 兜底，保证前台不至于全灰
 */
async function loadPlans(db: D1Database): Promise<PlanRow[]> {
  try {
    const row = await db.prepare(
      'SELECT value FROM settings WHERE key = ?'
    ).bind('plans').first<{ value: string }>()
    const fromSettings = parseJson<PlanRow[]>(row?.value ?? '', [])
    // 注意是「解析出来非空才用」：settings 里没有、或存了空数组，
    // 都要继续往下找，不能现在就 return 空——那会让会员页三档全消失
    if (fromSettings.length > 0) return fromSettings
  } catch { /* settings 表还没建时继续往下找 */ }
  try {
    const rows = await db.prepare(
      'SELECT * FROM plans WHERE active = 1 ORDER BY sort_order'
    ).all<PlanRow>()
    if (rows.results && rows.results.length > 0) return rows.results
  } catch { /* plans 表还没建（老库）时走兜底 */ }
  return DEFAULT_PLANS
}

/** 时效/次数校验：过期或用完的卡不能继续用平台额度。通过返回 null */
function checkCardUsable(card: Card): Response | null {
  const now = nowIso()
  if ((card.type === 'time' || card.type === 'trial') && (!card.expires_at || card.expires_at <= now)) {
    return fail(403, 'CARD_EXPIRED', '卡密已到期')
  }
  if (card.type === 'quota' && card.quota_used >= (card.quota_total ?? 0)) {
    return fail(403, 'QUOTA_EXHAUSTED', '卡密次数已用完')
  }
  return null
}

// ---------------------------------------------------------------- AI 中转

const SETTINGS_AI_KEY = 'ai_relay'

/**
 * 平台自备的 OpenAI 兼容中转。三项缺任意一项都算"没配"——
 * 客户端看到没配就提示用户改用"我自己的接口"，不会把空地址传出去。
 */
async function getAiRelay(db: D1Database): Promise<AiRelay | null> {
  const row = await db.prepare('SELECT value FROM settings WHERE key = ?').bind(SETTINGS_AI_KEY).first<{ value: string }>()
  if (!row) return null
  try {
    const v = JSON.parse(row.value) as Partial<AiRelay>
    const baseUrl = normalizeRelayBaseUrl(v.base_url)
    if (!baseUrl || !v.api_key?.trim() || !v.model?.trim()) return null
    return { base_url: baseUrl, api_key: v.api_key.trim(), model: v.model.trim() }
  } catch {
    return null
  }
}

async function saveAiRelay(db: D1Database, relay: AiRelay): Promise<void> {
  await db.prepare(
    `INSERT INTO settings (key, value, updated_at) VALUES (?, ?, ?)
     ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at`
  ).bind(SETTINGS_AI_KEY, JSON.stringify(relay), nowIso()).run()
}

/** 服务端代理调中转。返回文本或错误文案，绝不抛异常、绝不带 key */
async function callRelay(
  relay: AiRelay,
  system: string,
  user: string,
  temperature: number,
  model = relay.model,
  timeoutMs = 45000
): Promise<{ text: string } | { error: string }> {
  const payload = {
    model,
    stream: false,
    temperature,
    messages: [
      { role: 'system', content: system },
      { role: 'user', content: user }
    ]
  }
  let response: Response
  try {
    response = await fetch(relay.base_url + '/chat/completions', {
      method: 'POST',
      headers: {
        Authorization: 'Bearer ' + relay.api_key,
        'Content-Type': 'application/json'
      },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(timeoutMs)
    })
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e)
    return { error: '连接中转失败或超时: ' + msg }
  }
  const body = await response.text()
  if (response.status < 200 || response.status >= 300) {
    return { error: describeRelayStatus(response.status, body) }
  }
  try {
    const parsed = JSON.parse(body) as { choices?: { message?: { content?: string } }[] }
    const content = parsed.choices?.[0]?.message?.content
    if (!content || !content.trim()) return { error: '中转返回 200 但没有内容（choices 为空）' }
    return { text: content }
  } catch {
    return { error: '中转响应不是合法 JSON' }
  }
}

/**
 * 拉中转站的模型列表，给管理页"模型名"用——填好地址和 Key 点一下就出列表，
 * 不用去中转站文档里抄模型名再手打。
 *
 * <p>逐个路径试（见 {@link modelListPaths}）：各家中转站挂 /models 的位置
 * 不统一，只试标准那条的话，一半的站会 404 然后用户以为 key 错了。
 * 有一个路径返回得了非空列表就收工。
 *
 * <p>拿到列表后再问一次 {@link fetchPricingGroups}：NewAPI 一类站点的
 * `/v1/models` 只列令牌所属分组的模型，其他分组的模型要靠 `/api/pricing`
 * 才列得全。合并后 available=false 的那些属于其他分组——名字列得出来，
 * 令牌分组不改过去还是调不通，所以一并回传分组名给页面标注。
 */
async function listRelayModels(
  baseUrl: string,
  apiKey: string
): Promise<{ models: string[]; details: Record<string, { groups: string[]; available: boolean }> } | { error: string }> {
  const paths = modelListPaths(baseUrl)
  if (paths.length === 0) return { error: '中转地址没配或不是 http(s) 地址' }
  if (!apiKey) return { error: 'API Key 没配' }

  let lastError = ''
  for (const path of paths) {
    let response: Response
    try {
      response = await fetch(path, {
        method: 'GET',
        headers: { Authorization: 'Bearer ' + apiKey },
        signal: AbortSignal.timeout(20000)
      })
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e)
      lastError = '连接中转失败或超时: ' + msg
      continue
    }
    const body = await response.text()
    if (response.status < 200 || response.status >= 300) {
      // 404 只说明这个路径没有，换下一条；别的状态码是 key 或权限问题，
      // 换路径也白搭，直接结束
      if (response.status === 404) {
        lastError = '该地址下没有 /models 接口'
        continue
      }
      return { error: describeRelayStatus(response.status, body) }
    }
    let models: string[] = []
    try {
      models = parseModelList(JSON.parse(body))
    } catch {
      return { error: '中转响应不是合法 JSON' }
    }
    if (models.length > 0) {
      const grouped = await fetchPricingGroups(baseUrl)
      if (Object.keys(grouped).length === 0) {
        // 认不出分组接口的站点就按老样子只回 /models 的结果
        return { models, details: {} }
      }
      const names = Object.keys(grouped)
      const extras = names.filter(name => !models.includes(name)).sort()
      const details: Record<string, { groups: string[]; available: boolean }> = {}
      for (const name of models) details[name] = { groups: grouped[name] ?? [], available: true }
      for (const name of extras) details[name] = { groups: grouped[name] ?? [], available: false }
      return { models: [...models, ...extras], details }
    }
    lastError = '中转没返回任何模型'
  }
  return { error: lastError || '没找到模型列表接口' }
}

/**
 * 站点根上的分组模型清单（NewAPI：GET {origin}/api/pricing，不需要 Key）。
 * 任何失败都返回空表，让调用方退回 /models 的结果。
 */
async function fetchPricingGroups(baseUrl: string): Promise<Record<string, string[]>> {
  let origin = ''
  try {
    origin = new URL(baseUrl).origin
  } catch {
    return {}
  }
  if (!origin) return {}
  try {
    const response = await fetch(origin + '/api/pricing', {
      method: 'GET',
      signal: AbortSignal.timeout(15000)
    })
    if (response.status < 200 || response.status >= 300) return {}
    return parsePricingModels(JSON.parse(await response.text()))
  } catch {
    return {}
  }
}

// ------------------------------------------------------------ 平台模型清单缓存
// 客户端选完模型后每次生成话术都要校验这个名字，不能每次都打中转站。
// 清单本身变得很慢（后台加渠道才变），缓存 10 分钟足够。

const RELAY_MODELS_TTL_SEC = 600

function relayModelsCacheKey(relay: AiRelay): string {
  return 'ai:models:' + relay.base_url
}

async function cacheRelayModels(kv: KVNamespace, relay: AiRelay, models: string[]): Promise<void> {
  if (models.length === 0) return
  try {
    await kv.put(relayModelsCacheKey(relay), JSON.stringify(models), {
      expirationTtl: RELAY_MODELS_TTL_SEC
    })
  } catch {
    // 缓存写不进去不影响本次响应，下次校验回源重拉就行
  }
}

/**
 * 校验用的模型清单。命中缓存就不打中转；缓存没有时回源拉一次并写回。
 * 拉不到返回 null，由调用方决定退回默认模型——这里不抛。
 */
async function cachedRelayModels(kv: KVNamespace, relay: AiRelay): Promise<string[] | null> {
  const key = relayModelsCacheKey(relay)
  try {
    const hit = await kv.get(key)
    if (hit) {
      const parsed = JSON.parse(hit) as unknown
      if (Array.isArray(parsed) && parsed.length > 0) return parsed as string[]
    }
  } catch {
    // 缓存内容坏了当没有，回源
  }
  const listed = await listRelayModels(relay.base_url, relay.api_key)
  if ('error' in listed || listed.models.length === 0) return null
  await cacheRelayModels(kv, relay, listed.models)
  return listed.models
}

/** 非 2xx 的中转响应翻成人话。和 callRelay 里的判断保持一套说法 */
function describeRelayStatus(status: number, body: string): string {
  let detail = ''
  try {
    const parsed = JSON.parse(body) as { error?: { message?: string }; message?: string }
    detail = parsed.error?.message ?? parsed.message ?? ''
  } catch {
    detail = body.length > 200 ? body.slice(0, 200) : body
  }
  const reason =
    status === 401 || status === 403
      ? '中转拒绝了（key 无效或没有该模型权限）'
      : status === 404
        ? '中转地址或模型不存在'
        : status === 429
          ? '中转限流'
          : status >= 500
            ? '中转服务端错误'
            : '中转返回 ' + status
  return detail ? reason + '：' + detail : reason
}

// ---------------------------------------------------------------- 应用

const app = new Hono<{ Bindings: Env }>()

app.use('*', cors())

// 根路径留给 public/index.html（激活页），服务信息挪到 /api/info
app.get('/api/info', (c) => ok({ name: 'jobpilot-license', version: '0.1.0' }))

// ---------------------------------------------------------------- 客户端接口

/** 激活：绑设备、发 token；同一设备重复激活幂等返回原 token */
app.post('/activate', async (c) => {
  const ip = c.req.header('cf-connecting-ip') ?? 'unknown'
  if (!(await rateLimit(c.env.RATE_LIMIT, `rl:activate:ip:${ip}`, 10, 60))) {
    return fail(429, 'RATE_LIMITED', '尝试过于频繁，请稍后再试')
  }

  const body = await c.req.json<ActivateBody>().catch(() => null)
  const cardKey = normalizeCardKey(body?.card_key ?? '')
  const deviceId = body?.device_id?.trim() ?? ''
  if (!cardKey || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 card_key 或 device_id')
  }
  if (!isValidCardKey(cardKey)) {
    return fail(400, 'BAD_CARD_FORMAT', '卡密格式不正确')
  }

  // 防枚举：单卡连续失败 10 次锁定 1 小时
  const failKey = `rl:activate:card:${cardKey}`
  const fails = Number((await c.env.RATE_LIMIT.get(failKey)) ?? 0)
  if (Number.isFinite(fails) && fails >= 10) {
    return fail(429, 'CARD_LOCKED', '该卡密失败次数过多，已锁定 1 小时')
  }

  const card = await c.env.DB.prepare('SELECT * FROM cards WHERE card_key = ?').bind(cardKey).first<Card>()
  if (!card) {
    await c.env.RATE_LIMIT.put(failKey, String(fails + 1), { expirationTtl: 3600 })
    return fail(404, 'CARD_NOT_FOUND', '卡密不存在')
  }
  if (card.status !== 'active') {
    return fail(403, 'CARD_DISABLED', '卡密已被作废')
  }

  const existing = await c.env.DB.prepare(
    'SELECT * FROM activations WHERE card_key = ? AND device_id = ?'
  ).bind(cardKey, deviceId).first<Activation>()

  if (!existing) {
    const bound = await c.env.DB.prepare(
      'SELECT COUNT(*) AS n FROM activations WHERE card_key = ?'
    ).bind(cardKey).first<{ n: number }>()
    if ((bound?.n ?? 0) >= card.max_devices) {
      return fail(403, 'DEVICE_LIMIT', '该卡密绑定的设备数已达上限')
    }
    // 试用卡每设备限领一次
    if (card.type === 'trial') {
      const used = await c.env.DB.prepare(
        `SELECT COUNT(*) AS n FROM activations a
         JOIN cards c ON a.card_key = c.card_key
         WHERE a.device_id = ? AND c.type = 'trial'`
      ).bind(deviceId).first<{ n: number }>()
      if ((used?.n ?? 0) > 0) {
        return fail(403, 'TRIAL_USED', '该设备已领取过试用卡')
      }
    }
  }

  const now = nowIso()
  let token = existing?.token
  if (!token) {
    token = generateToken()
    await c.env.DB.prepare(
      `INSERT INTO activations (card_key, device_id, device_name, token, created_at, last_verify)
       VALUES (?, ?, ?, ?, ?, ?)`
    ).bind(cardKey, deviceId, (body?.device_name ?? '').slice(0, 64), token, now, now).run()
  }

  // 时长/试用卡：首次激活即开始计时
  let expiresAt = card.expires_at
  if (!existing && (card.type === 'time' || card.type === 'trial') && !card.activated_at) {
    expiresAt = addDays(now, card.duration_days ?? 0)
    await c.env.DB.prepare(
      'UPDATE cards SET activated_at = ?, expires_at = ? WHERE card_key = ?'
    ).bind(now, expiresAt, cardKey).run()
  }

  await c.env.RATE_LIMIT.delete(failKey)
  return signedOk(c.env, {
    token,
    type: card.type,
    expires_at: expiresAt ?? null,
    remaining_days: expiresAt ? daysLeft(expiresAt) : null,
    quota_total: card.quota_total ?? null,
    quota_used: card.quota_used ?? 0,
    quota_remaining:
      card.quota_total != null ? Math.max(0, card.quota_total - card.quota_used) : null,
    ...graceFields()
  })
})

/** 心跳：客户端每 10 分钟调用一次 */
app.post('/verify', async (c) => {
  const body = await c.req.json<AuthBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const { card } = auth

  const expired = checkCardUsable(card)
  if (expired) return expired

  const now = nowIso()
  await c.env.DB.prepare('UPDATE activations SET last_verify = ? WHERE token = ?').bind(now, token).run()
  return signedOk(c.env, {
    type: card.type,
    expires_at: card.expires_at ?? null,
    remaining_days: card.expires_at ? daysLeft(card.expires_at) : null,
    quota_total: card.quota_total ?? null,
    quota_used: card.quota_used ?? 0,
    quota_remaining:
      card.quota_total != null ? Math.max(0, card.quota_total - card.quota_used) : null,
    ...graceFields()
  })
})

/** 上报投递次数（仅次数卡扣减） */
app.post('/report', async (c) => {
  const body = await c.req.json<ReportBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const { card } = auth

  if (card.type !== 'quota') {
    return fail(400, 'NOT_QUOTA_CARD', '该卡密不是次数卡，无需上报')
  }
  const raw = Number(body?.n ?? 1)
  const n = Number.isFinite(raw) ? Math.min(1000, Math.max(0, Math.floor(raw))) : 1

  await c.env.DB.prepare(
    `UPDATE cards
     SET quota_used = MIN(COALESCE(quota_total, 0), COALESCE(quota_used, 0) + ?)
     WHERE card_key = ?`
  ).bind(n, card.card_key).run()

  const fresh = await c.env.DB.prepare(
    'SELECT quota_used, quota_total FROM cards WHERE card_key = ?'
  ).bind(card.card_key).first<Pick<Card, 'quota_used' | 'quota_total'>>()

  return signedOk(c.env, {
    reported: n,
    quota_used: fresh?.quota_used ?? 0,
    quota_remaining:
      fresh?.quota_total != null ? Math.max(0, fresh.quota_total - fresh.quota_used) : null,
    ...graceFields()
  })
})

/** 自助解绑：终身 3 次，每次冷却 7 天 */
app.post('/unbind', async (c) => {
  const body = await c.req.json<AuthBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const { card } = auth

  if (card.unbind_count >= 3) {
    return fail(403, 'UNBIND_LIMIT', '换绑次数已用完（终身 3 次）')
  }
  if (card.last_unbind_at && Date.now() - new Date(card.last_unbind_at).getTime() < 7 * 86400000) {
    return fail(403, 'UNBIND_COOLDOWN', '解绑冷却期内（7 天），请稍后再试')
  }

  const now = nowIso()
  await c.env.DB.prepare(
    'UPDATE cards SET unbind_count = COALESCE(unbind_count, 0) + 1, last_unbind_at = ? WHERE card_key = ?'
  ).bind(now, card.card_key).run()
  await c.env.DB.prepare('DELETE FROM activations WHERE card_key = ? AND device_id = ?')
    .bind(card.card_key, deviceId).run()

  return signedOk(c.env, { unbound: true, unbind_count: card.unbind_count + 1, unbind_limit: 3 })
})

// ---------------------------------------------------------------- AI 中转（客户端）

/**
 * 平台中转有没有配。不需要鉴权：只回答"配了没"和"用的什么模型"，
 * 不含 key 也不含地址——客户端要靠这个决定页面上显示哪种模式。
 */
/**
 * 公开套餐列表：会员页用，不需要鉴权。
 * 价格/天数/权益全来自 plans 表，后台改完这里立刻变，前端不存硬编码价格。
 */
app.get('/api/plans', async (c) => {
  const rows = await loadPlans(c.env.DB)
  return signedOk(c.env, {
    plans: rows.map(toPublicPlan),
    highlight: HIGHLIGHT,
  })
})

/**
 * 当前设备的 entitlement：plan + 功能开关 + 配额 + 卡片状态。
 *
 * 客户端每次启动和每次心跳后拉这个，用它决定哪些功能可用、今天还能投几次。
 * 服务端是唯一真相源——客户端缓存只用于断网时兜底。
 */
app.post('/api/license/entitlement', async (c) => {
  const body = await c.req.json<AuthBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const { card } = auth

  const cardPlan = normalizePlan(card.plan) ?? 'trial'
  const rows = await loadPlans(c.env.DB)
  const row = rows.find(r => r.plan === cardPlan) ?? rows[0] ?? DEFAULT_PLANS[0]
  const usable = checkCardUsable(card)

  return signedOk(c.env, {
    plan: normalizePlan(card.plan),
    plan_name: row.name,
    card_type: card.type,
    card_status: card.status,
    usable: usable === null,
    expires_at: card.expires_at,
    remaining_days: daysUntil(card.expires_at),
    quota_total: card.quota_total,
    quota_remaining: card.quota_total == null ? null : card.quota_total - card.quota_used,
    features: parseJson<Record<string, boolean>>(row.features, {}),
    quotas: parseJson<Record<string, number>>(row.quotas, {}),
    recommended: row.recommended === 1,
    ...graceFields()
  })
})

app.get('/api/ai/info', async (c) => {
  const relay = await getAiRelay(c.env.DB)
  return signedOk(c.env, { configured: !!relay, model: relay?.model ?? null })
})

/**
 * 平台中转代理。客户端只带 token + device_id + 提示词，中转的地址和 key
 * 全程留在服务端——买卡的人从安装目录里翻不出这把 key。
 *
 * 失败一律走 fail()：调用方（GreetingService）会退回固定话术，不让投递中断。
 */
app.post('/api/ai/chat', async (c) => {
  const body = await c.req.json<AiChatBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const { card } = auth

  const expired = checkCardUsable(card)
  if (expired) return expired

  // 按卡限流：一张卡每分钟最多 120 次，够跑批又不至于被一个客户端打爆中转额度
  if (!(await rateLimit(c.env.RATE_LIMIT, `rl:ai:card:${card.card_key}`, 120, 60))) {
    return fail(429, 'RATE_LIMITED', '请求过于频繁，请稍后再试')
  }

  const relay = await getAiRelay(c.env.DB)
  if (!relay) {
    return fail(503, 'AI_NOT_CONFIGURED', '平台未配置 AI 中转，请在客户端改用"我自己的接口"')
  }

  const user = body?.user ?? ''
  if (!user.trim()) {
    return fail(400, 'BAD_REQUEST', '缺少 user 提示词')
  }
  const rawTemp = Number(body?.temperature)
  const temperature = Number.isFinite(rawTemp) ? Math.min(2, Math.max(0, rawTemp)) : 0.9

  // 客户端可以指定模型，但名字必须是这台中转列得出来的——不然一张卡报个任意模型名
  // 就能让平台买单。对不上号就退回平台默认模型，不拒请求：老用户在"我自己的接口"
  // 里填过的模型名升级后会留在配置里，拿它当错误把人卡住没道理。
  const requested = (body?.model ?? '').trim().slice(0, 80)
  let model = relay.model
  if (requested && requested !== relay.model) {
    const allowed = await cachedRelayModels(c.env.RATE_LIMIT, relay)
    if (allowed?.includes(requested)) model = requested
  }

  const result = await callRelay(relay, body?.system ?? '', user, temperature, model, relayTimeout(body?.purpose))
  if ('error' in result) {
    return fail(502, 'RELAY_FAILED', result.error)
  }
  return ok({ text: result.text, model })
})

/**
 * 平台模式下客户端的「拉取模型」按钮。
 *
 * 发请求用的是平台自己那把中转 key，地址和 key 一个字都不回传——买卡的人
 * 只看得到模型名。限到每分钟 10 次：够配置页点几下，又不至于被人拿这个接口刷中转。
 * 拉到的清单同时写进缓存，/api/ai/chat 校验客户端指定的模型时就不用再打一次中转。
 */
app.post('/api/ai/models', async (c) => {
  const body = await c.req.json<AuthBody>().catch(() => null)
  const token = body?.token?.trim() ?? ''
  const deviceId = body?.device_id?.trim() ?? ''
  if (!token || !deviceId) {
    return fail(400, 'BAD_REQUEST', '缺少 token 或 device_id')
  }

  const auth = await authenticate(c.env.DB, token, deviceId)
  if (auth instanceof Response) return auth
  const unusable = checkCardUsable(auth.card)
  if (unusable) return unusable

  if (!(await rateLimit(c.env.RATE_LIMIT, `rl:ai:models:${auth.card.card_key}`, 10, 60))) {
    return fail(429, 'RATE_LIMITED', '拉取太频繁，稍后再试')
  }

  const relay = await getAiRelay(c.env.DB)
  if (!relay) {
    return fail(503, 'AI_NOT_CONFIGURED', '平台没配 AI 中转，请在客户端改用"我自己的接口"')
  }
  const listed = await listRelayModels(relay.base_url, relay.api_key)
  if ('error' in listed) {
    return fail(502, 'RELAY_FAILED', listed.error)
  }
  await cacheRelayModels(c.env.RATE_LIMIT, relay, listed.models)
  // 分组只当"这个模型挂在哪"的说明用，不判可用不可用：平台这台中转由运营方配，
  // 后台的模型清单也是同一份，客户端再说"调不通"就和后台自相矛盾了。
  const groups = Object.fromEntries(listed.models.map(name => [
    name,
    { groups: listed.details[name]?.groups ?? [], available: true }
  ]))
  return signedOk(c.env, {
    models: listed.models,
    model_groups: groups,
    available_count: listed.models.length,
    model: relay.model
  })
})

// ---------------------------------------------------------------- 管理接口

app.use('/admin/*', async (c, next) => {
  const auth = c.req.header('authorization') ?? ''
  if (auth !== `Bearer ${c.env.ADMIN_KEY}`) {
    return fail(401, 'UNAUTHORIZED', 'admin key 错误')
  }
  await next()
})

/** 批量发卡。卡密只在创建响应里完整返回一次，之后查询一律打码。 */
app.post('/admin/cards', async (c) => {
  const body = await c.req.json<CreateCardsBody>().catch(() => null)
  const type = body?.type ?? ''
  if (type !== 'time' && type !== 'quota' && type !== 'trial') {
    return fail(400, 'BAD_TYPE', 'type 必须是 time / quota / trial')
  }

  const count = clampInt(body?.count, 1, 100, 1)
  const batch = (body?.batch ?? nowIso().slice(0, 10)).slice(0, 40)
  const note = (body?.note ?? '').slice(0, 200)
  const maxDevices = clampInt(body?.max_devices, 1, 10, 1)
  const plan = normalizePlan(body?.plan)
  if (plan === null) {
    return fail(400, 'BAD_PLAN', 'plan 必须是 trial / standard / advanced')
  }

  let durationDays: number | null = null
  let quotaTotal: number | null = null
  if (type === 'quota') {
    quotaTotal = clampInt(body?.quota_total, 1, 1000000, 1000)
  } else {
    // 套餐天数没显式给就按档位默认值来（3 天 / 30 天 / 30 天）
    durationDays = clampInt(body?.duration_days, 1, 3650,
      plan === 'trial' ? 3 : 30)
  }

  const keys: string[] = []
  const stmts: D1PreparedStatement[] = []
  for (let i = 0; i < count; i++) {
    const key = generateCardKey()
    keys.push(key)
    stmts.push(
      c.env.DB.prepare(
        `INSERT INTO cards
           (card_key, batch, type, duration_days, quota_total, quota_used, max_devices, status, unbind_count, created_at, note, plan)
         VALUES (?, ?, ?, ?, ?, 0, ?, 'active', 0, ?, ?, ?)`
      ).bind(key, batch, type, durationDays, quotaTotal, maxDevices, nowIso(), note, plan)
    )
  }
  // D1 单批语句数有限制，分片提交
  for (let i = 0; i < stmts.length; i += 50) {
    await c.env.DB.batch(stmts.slice(i, i + 50))
  }

  return ok({ keys, count: keys.length, batch, type, plan })
})

/** 卡密列表（卡号打码，只显示前 9 位） */
app.get('/admin/cards', async (c) => {
  const status = c.req.query('status')
  const batch = c.req.query('batch')
  const limit = clampInt(c.req.query('limit'), 1, 500, 100)

  const where: string[] = []
  const binds: (string | number)[] = []
  if (status) {
    where.push('status = ?')
    binds.push(status)
  }
  if (batch) {
    where.push('batch = ?')
    binds.push(batch)
  }
  binds.push(limit)

  const { results } = await c.env.DB.prepare(
    `SELECT card_key, batch, type, duration_days, quota_total, quota_used, max_devices, status,
            activated_at, expires_at, unbind_count, last_unbind_at, created_at, note,
            (SELECT COUNT(*) FROM activations a WHERE a.card_key = cards.card_key) AS bound_devices
     FROM cards
     ${where.length ? 'WHERE ' + where.join(' AND ') : ''}
     ORDER BY created_at DESC
     LIMIT ?`
  )
    .bind(...binds)
    .all<Record<string, unknown>>()

  const cards = (results ?? []).map((row) => ({
    ...row,
    card_key_masked: String(row.card_key).slice(0, 9) + '****',
    card_key: undefined
  }))
  return ok({ cards })
})

/** 作废卡密 */
app.post('/admin/cards/:key/disable', async (c) => {
  const key = normalizeCardKey(c.req.param('key'))
  if (!isValidCardKey(key)) {
    return fail(400, 'BAD_CARD_FORMAT', '卡密格式不正确')
  }
  await c.env.DB.prepare(`UPDATE cards SET status = 'disabled' WHERE card_key = ?`).bind(key).run()
  return ok({ disabled: key })
})

/** 运营统计 */
app.get('/admin/stats', async (c) => {
  const byStatus = await c.env.DB.prepare('SELECT status, COUNT(*) AS n FROM cards GROUP BY status').all()
  const byType = await c.env.DB.prepare('SELECT type, COUNT(*) AS n FROM cards GROUP BY type').all()
  const since = new Date(Date.now() - 86400000).toISOString()
  const recent = await c.env.DB.prepare(
    'SELECT COUNT(*) AS n FROM activations WHERE last_verify >= ?'
  ).bind(since).first<{ n: number }>()
  return ok({
    by_status: byStatus.results ?? [],
    by_type: byType.results ?? [],
    verified_last_24h: recent?.n ?? 0
  })
})

/** 平台配置（AI 中转）。key 一律打码，和客户端一个规矩 */
/**
 * 套餐配置的读写。存 settings 表，key = plans。
 *
 * 价格、天数、功能开关、每日额度全放这里，后台改完立刻生效——
 * 不发版就能调价、加功能、改额度。代码里的 DEFAULT_PLANS 只是表空着时的兜底。
 */
const PLANS_SETTING_KEY = 'plans'

app.get('/admin/plans', async (c) => {
  const row = await c.env.DB.prepare(
    'SELECT value FROM settings WHERE key = ?'
  ).bind(PLANS_SETTING_KEY).first<{ value: string }>()
  return ok({
    configured: row != null,
    plans: row ? parseJson<unknown[]>(row.value, []) : [],
  })
})

app.put('/admin/plans', async (c) => {
  const body = await c.req.json<{ plans?: unknown[] }>().catch(() => null)
  const plans = body?.plans
  if (!Array.isArray(plans) || plans.length === 0) {
    return fail(400, 'BAD_REQUEST', 'plans 必须是非空数组')
  }
  // 每个档位至少要有 plan / name / price_cents / duration_days，
  // features 和 quotas 缺了就当空对象——清洗放在这，别让脏数据落库
  for (let i = 0; i < plans.length; i++) {
    const plan = String(((plans[i] || {}) as Record<string, unknown>).plan || '').trim()
    if (!['trial', 'standard', 'advanced'].includes(plan)) {
      return fail(400, 'BAD_PLAN', `第 ${i + 1} 行的 plan 必须是 trial / standard / advanced`)
    }
  }
  const cleaned = plans.map((raw, i) => {
    const p = (raw || {}) as Record<string, unknown>
    const plan = String(p.plan || '').trim()
    if (!['trial', 'standard', 'advanced'].includes(plan)) {
      return fail(400, 'BAD_PLAN', `第 ${i + 1} 行的 plan 必须是 trial / standard / advanced`)
    }
    return {
      plan,
      name: String(p.name || plan).slice(0, 20),
      price_cents: clampInt(p.price_cents, 0, 1000000, 0),
      duration_days: clampInt(p.duration_days, 1, 3650, 30),
      highlight_days: clampInt(p.highlight_days, 0, 3650, 0),
      recommended: p.recommended === true ? 1 : 0,
      sort_order: clampInt(p.sort_order, 0, 99, i + 1),
      features: typeof p.features === 'object' && p.features ? p.features : {},
      quotas: typeof p.quotas === 'object' && p.quotas ? p.quotas : {},
    }
  })

  await c.env.DB.prepare(
    `INSERT INTO settings (key, value, updated_at) VALUES (?, ?, ?)
     ON CONFLICT(key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at`
  ).bind(PLANS_SETTING_KEY, JSON.stringify(cleaned), nowIso()).run()

  return ok({ saved: cleaned.length })
})


app.get('/admin/settings', async (c) => {
  const relay = await getAiRelay(c.env.DB)
  if (!relay) {
    return ok({
      ai: {
        configured: false,
        base_url: '',
        model: '',
        api_key_set: false,
        api_key_masked: null
      }
    })
  }
  return ok({
    ai: {
      configured: true,
      base_url: relay.base_url,
      model: relay.model,
      api_key_set: true,
      api_key_masked: maskKey(relay.api_key)
    }
  })
})

/**
 * 保存平台配置。语义和客户端的 /api/ai/config 一致：
 * api_key 传 null/不传 = 保留原值，空串 = 清除，其他 = 替换。
 * 地址在这里就归一，存进去的永远是能直接拼 /chat/completions 的形状。
 */
app.put('/admin/settings', async (c) => {
  const body = await c.req.json<AiSettingsBody>().catch(() => null)
  if (!body?.ai) {
    return fail(400, 'BAD_REQUEST', '缺少 ai 段')
  }
  const existing = await getAiRelay(c.env.DB)
  const baseUrl = normalizeRelayBaseUrl(body.ai.base_url ?? existing?.base_url ?? '')
  const model = (body.ai.model ?? existing?.model ?? '').trim()
  let apiKey = existing?.api_key ?? ''
  if (body.ai.api_key != null) {
    apiKey = body.ai.api_key.trim()
  }
  await saveAiRelay(c.env.DB, { base_url: baseUrl, api_key: apiKey, model })
  return ok({ saved: true, configured: !!(baseUrl && apiKey && model), base_url: baseUrl })
})

/** 测平台中转通不通。可以带临时覆盖值，改完先测再存 */
app.post('/admin/ai/test', async (c) => {
  const body = await c.req.json<{ base_url?: string; api_key?: string; model?: string }>().catch(() => null)
  const existing = await getAiRelay(c.env.DB)
  const baseUrl = normalizeRelayBaseUrl(body?.base_url ?? existing?.base_url ?? '')
  const apiKey = (body?.api_key ?? existing?.api_key ?? '').trim()
  const model = (body?.model ?? existing?.model ?? '').trim()
  if (!baseUrl || !apiKey || !model) {
    return ok({ ok: false, error: '地址 / Key / 模型没配全，先填好再测' })
  }
  const result = await callRelay(
    { base_url: baseUrl, api_key: apiKey, model },
    '你是连通性测试助手。',
    '请用一句中文回答：你能正常工作吗？',
    0.3
  )
  if ('error' in result) {
    return ok({ ok: false, error: result.error, base_url: baseUrl })
  }
  return ok({ ok: true, reply: result.text, base_url: baseUrl, model })
})

/**
 * 拉中转站的模型列表。和 /admin/ai/test 一样可以带临时覆盖值——用户刚把地址
 * 和 Key 敲进去、还没保存时就想看有哪些模型可选，这时候库里还是旧的。
 *
 * <p>key 只在这个请求里用，响应里一个字符都不带回。
 */
app.post('/admin/ai/models', async (c) => {
  const body = await c.req
    .json<{ base_url?: string; api_key?: string }>()
    .catch(() => null)
  const existing = await getAiRelay(c.env.DB)
  const baseUrl = normalizeRelayBaseUrl(body?.base_url ?? existing?.base_url ?? '')
  const apiKey = (body?.api_key ?? existing?.api_key ?? '').trim()
  if (!baseUrl || !apiKey) {
    return ok({ ok: false, error: '地址 / Key 没填全，先填好再拉' })
  }
  const result = await listRelayModels(baseUrl, apiKey)
  if ('error' in result) {
    return ok({ ok: false, error: result.error, base_url: baseUrl })
  }
  return ok({
    ok: true,
    models: result.models,
    base_url: baseUrl,
    model_groups: result.details,
    available_count: Object.values(result.details).filter(d => d.available).length
  })
})

export default app
