// Cloudflare Worker 版 CORS 代理（免费额度 10 万请求/天，无需备案）
// 部署: dash.cloudflare.com → Workers → 新建 → 粘贴本文件 → 部署
// 公网部署请务必配置 ALLOW_HOSTS，防止被当作开放代理滥用
// 与 proxy.js 行为一致：跟随 302（最多 5 跳，每跳都过允许列表）、响应头 X-Final-Url 带最终地址、
// 上游因缺 Referer 拒绝时补同源 Referer 重试
const ALLOW_HOSTS = null; // 例如 ["bkt-sgp-miui-ota-update-alisgp.oss-ap-southeast-1.aliyuncs.com", "gauss-opexcostmanual-cn.allawnfs.com"]
const MAX_REDIRECTS = 5;

function allowed(u) {
  return !ALLOW_HOSTS || ALLOW_HOSTS.includes(u.hostname);
}

export default {
  async fetch(request) {
    if (request.method === "OPTIONS") {
      return new Response(null, {
        headers: {
          "Access-Control-Allow-Origin": "*",
          "Access-Control-Allow-Headers": "*",
          "Access-Control-Allow-Methods": "GET,HEAD,OPTIONS",
          "Access-Control-Expose-Headers": "Content-Range, Content-Length, Content-Type, X-Final-Url"
        }
      });
    }
    const u = new URL(request.url);
    const target = u.searchParams.get("u");
    if (!target) return text("missing ?u=<encoded url>", 400);
    let up;
    try { up = new URL(target); } catch (e) { return text("bad url", 400); }
    if (!/^https?:$/.test(up.protocol)) return text("bad protocol", 400);
    if (!allowed(up)) return text("host not allowed", 403);

    // 防盗链: 有些 CDN（如魅族固件）拒绝空 Referer。透传浏览器带来的，没有就补目标站点自己的源
    const headers = {};
    headers.Referer = request.headers.get("referer") || (up.origin + "/");
    const range = request.headers.get("range");
    if (range) headers.Range = range;

    // 逐跳跟随 302（浏览器拿不到跨域跳转后的地址，比如魅族的官网短链）
    let resp = await fetch(up, { headers: headers, redirect: "manual" });
    for (let hop = 0; hop < MAX_REDIRECTS; hop++) {
      const loc = resp.headers.get("location");
      if (resp.status < 300 || resp.status >= 400 || !loc) break;
      try { up = new URL(loc, up); } catch (e) { return text("bad redirect", 502); }
      if (!/^https?:$/.test(up.protocol)) return text("bad protocol", 400);
      if (!allowed(up)) return text("host not allowed", 403);
      headers.Referer = request.headers.get("referer") || (up.origin + "/");
      resp = await fetch(up, { headers: headers, redirect: "manual" });
    }

    const out = new Headers();
    ["content-range", "content-length", "content-type"].forEach(function (h) {
      const v = resp.headers.get(h);
      if (v) out.set(h, v);
    });
    out.set("Access-Control-Allow-Origin", "*");
    out.set("Access-Control-Expose-Headers", "Content-Range, Content-Length, Content-Type, X-Final-Url");
    out.set("X-Final-Url", encodeURIComponent(up.toString()));
    return new Response(resp.body, { status: resp.status, headers: out });
  }
};

function text(s, code) {
  return new Response(s, { status: code, headers: { "Access-Control-Allow-Origin": "*", "Content-Type": "text/plain" } });
}
