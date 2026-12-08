/**
 * 安装包下载：/download/<文件名>
 *
 * 历史背景：线上原来那套函数是从 Azure Blob 拉文件（响应带 x-ms-blob-type），
 * 但那份源码已经丢了，没法照搬。核对过 GitHub Release 上的资产和 Azure 上的
 * 完全一致（字节数逐一相同），所以改成从 GitHub Release 拉。
 *
 * 走服务端拉流而不是 302 跳转，是因为国内直连 GitHub 下 300MB 包基本下不动；
 * 让 Cloudflare 边缘节点去 GitHub 取（走骨干网），再转发给用户，两边都快。
 * Range 头原样透传，断点续传和更新器的分段下载都还能用。
 */

const REPO = 'better6666/jobpilot';
const VERSIONED = /^JobPilot-(\d+\.\d+\.\d+)/;

/**
 * 把下载文件名映射到 GitHub Release 的 tag + 资产名。
 *
 * 注意 Windows 完整版在 Release 里叫 JobPilot-windows.zip（不带版本号），
 * 但下载站对外一直用 JobPilot-<版本>-windows.zip，所以这里要单独换算。
 */
function resolveAsset(segments) {
  const parts = segments.filter(Boolean);
  if (parts.length === 0) return null;

  const file = parts[parts.length - 1];
  const parent = parts.length >= 2 ? parts[parts.length - 2] : '';
  const explicitTag = /^v\d+\.\d+\.\d+$/.test(parent) ? parent : null;

  const matched = file.match(VERSIONED);
  if (!matched) return null;
  const tag = explicitTag || 'v' + matched[1];

  if (/^JobPilot-\d+\.\d+\.\d+\.dmg$/.test(file)) {
    return { tag, asset: file, name: file };
  }
  if (/^JobPilot-\d+\.\d+\.\d+-windows-lite\.zip$/.test(file)) {
    return { tag, asset: file, name: file };
  }
  if (/^JobPilot-\d+\.\d+\.\d+-windows\.zip$/.test(file)) {
    return { tag, asset: 'JobPilot-windows.zip', name: file };
  }
  return null;
}

async function serve(context) {
  const target = resolveAsset(context.params.path || []);
  if (!target) {
    return new Response('安装包不存在\n', {
      status: 404,
      headers: { 'content-type': 'text/plain; charset=utf-8' },
    });
  }

  const upstreamUrl = `https://github.com/${REPO}/releases/download/${target.tag}/${target.asset}`;

  // 只透传这几个头：Range 决定分段下载，If-None-Match / If-Modified-Since
  // 决定能不能走 304，其余（cookie、referer 之类）没必要带给 GitHub。
  const forwarded = new Headers();
  for (const name of ['range', 'if-none-match', 'if-modified-since']) {
    const value = context.request.headers.get(name);
    if (value) forwarded.set(name, value);
  }

  const upstream = await fetch(upstreamUrl, {
    method: context.request.method === 'HEAD' ? 'HEAD' : 'GET',
    headers: forwarded,
    redirect: 'follow',
  });

  if (upstream.status === 404) {
    return new Response(`安装包不存在：${target.tag}/${target.asset}\n`, {
      status: 404,
      headers: { 'content-type': 'text/plain; charset=utf-8' },
    });
  }
  if (!upstream.ok && upstream.status !== 304 && upstream.status !== 206) {
    return new Response(`拉取安装包失败（上游 ${upstream.status}）\n`, {
      status: 502,
      headers: { 'content-type': 'text/plain; charset=utf-8' },
    });
  }

  const headers = new Headers();
  headers.set('content-type', 'application/octet-stream');
  headers.set('content-disposition', `attachment; filename="${target.name}"`);
  headers.set('accept-ranges', 'bytes');
  // Release 资产按 tag 固化，同一个 URL 的内容不会变，可以长缓存
  headers.set('cache-control', 'public, max-age=31536000, immutable');
  for (const name of ['content-length', 'content-range', 'etag', 'last-modified']) {
    const value = upstream.headers.get(name);
    if (value) headers.set(name, value);
  }

  return new Response(upstream.body, { status: upstream.status, headers });
}

export const onRequestGet = serve;
export const onRequestHead = serve;
