/**
 * /manage → /manage/，跟线上原来的行为一致（原来返回 308）。
 *
 * 注意这个函数也会被 /manage/ 命中，所以必须先判路径：只有不带斜杠时
 * 才跳转，否则 308 指向自己会变成死循环（实测踩过）。
 */
export async function onRequest({ request, env }) {
  const url = new URL(request.url);
  if (url.pathname === '/manage') {
    return Response.redirect(url.origin + '/manage/' + url.search, 308);
  }
  return env.ASSETS.fetch(request);
}
