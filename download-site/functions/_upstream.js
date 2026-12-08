/**
 * 把 /api/* 和 /admin/* 原样转发给卡密 Worker。
 *
 * 为什么不自己实现：Worker 已经有全套路由（/api/plans、/admin/cards、
 * /admin/plans、/admin/settings、/admin/stats、/admin/ai/*），下载站管理页
 * 调的路径和它逐一对应。转发过去管理页看到的就是真实卡密数据。
 *
 * 线上原来那套是各自硬编码一份，结果下载站显示的套餐名是「体验版/标准版/
 * 进阶版」，而 Worker 的 D1 里是「试用版/标准版 Plus/进阶版 Pro」，两边对不上。
 * 改成转发之后不会再出现这种分裂。
 *
 * 必须整体转发响应体（res.body）而不是 JSON.parse 再 stringify：卡密响应带
 * Ed25519 的 payload + sig 信封，重新序列化会把签名搞坏，客户端一律验签失败。
 */

const UPSTREAM = 'https://jobpilot.better999.dpdns.org';

const HOP_BY_HOP = [
  'connection',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
  'host',
];

export async function proxyToLicenseWorker(context) {
  const incoming = new URL(context.request.url);
  const target = new URL(UPSTREAM);
  target.pathname = incoming.pathname;
  target.search = incoming.search;

  const headers = new Headers(context.request.headers);
  for (const name of HOP_BY_HOP) headers.delete(name);
  // 让 Worker 看到真实的来源域名，便于它做 Origin 校验
  headers.set('x-forwarded-host', incoming.host);

  const init = {
    method: context.request.method,
    headers,
    redirect: 'manual',
  };
  if (!['GET', 'HEAD'].includes(context.request.method)) {
    init.body = context.request.body;
  }

  const upstream = await fetch(target.toString(), init);

  const responseHeaders = new Headers(upstream.headers);
  for (const name of HOP_BY_HOP) responseHeaders.delete(name);

  return new Response(upstream.body, {
    status: upstream.status,
    statusText: upstream.statusText,
    headers: responseHeaders,
  });
}
