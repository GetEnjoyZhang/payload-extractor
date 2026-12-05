// 极简 CORS 代理：只做 Range 转发，让网页版能抓取无 CORS 头的 OTA 服务器
// 用法: node proxy.js [端口] [允许的上游域名列表(逗号分隔,缺省不限制)]
//   环境变量 BIND 指定监听地址（缺省 127.0.0.1；给局域网里的手机用就设成 0.0.0.0 并同时配置允许列表）
// 302 与防盗链:
//   - 上游返回 3xx 时代理自己跟着跳（最多 5 跳，每一跳都过允许列表），比如 flyme.com/zh/download?key=…
//     这种厂商官网的下载入口链接，最终地址通过响应头 X-Final-Url 告诉页面
//   - 请求没带 Referer 而上游拒绝（如 Flyme 固件 CDN 返回 403）时，自动补一个上游同源的 Referer 重试
// 安全提示: 公网部署时务必设置允许列表，防止被当作开放代理滥用
var http = require("http");
var https = require("https");

var port = parseInt(process.argv[2] || "8787");
var allowArg = process.argv[3];
var allowHosts = allowArg ? allowArg.split(",").map(function (s) { return s.trim(); }) : null;
var MAX_REDIRECTS = 5;

function upstream(urlStr) {
  var u = new URL(urlStr);
  if (u.protocol !== "https:" && u.protocol !== "http:") throw new Error("bad protocol");
  if (allowHosts && allowHosts.indexOf(u.hostname) < 0) throw new Error("host not allowed: " + u.hostname);
  return u;
}

// 默认只监听本机回环地址，避免在公共网络上变成谁都能用的开放代理；
// 需要给局域网里的手机用时，设置环境变量 BIND=0.0.0.0，并同时配置允许列表
var bindHost = process.env.BIND || "127.0.0.1";

http.createServer(function (req, res) {
  res.setHeader("Access-Control-Allow-Origin", "*");
  res.setHeader("Access-Control-Allow-Headers", "*");
  res.setHeader("Access-Control-Expose-Headers", "Content-Range, Content-Length, Content-Type, X-Final-Url");
  if (req.method === "OPTIONS") { res.writeHead(204); res.end(); return; }
  var qs = new URL(req.url, "http://x").searchParams;
  var target = qs.get("u");
  if (!target) { res.writeHead(400); res.end("missing ?u=<encoded url>"); return; }
  var u;
  try { u = upstream(target); } catch (e) { res.writeHead(403); res.end(String(e.message)); return; }

  relay(u, req, res, 0);
}).listen(port, bindHost, function () {
  console.log("Payload 代理已启动: http://" + bindHost + ":" + port +
    (allowHosts ? "（仅允许: " + allowHosts.join(",") + "）" : "（未限制上游域名，公网部署请务必设置允许列表）"));
});

// 逐跳转发；遇到 302 就在服务端跟过去（浏览器拿不到跨域跳转后的地址，比如魅族的官网短链）
function relay(u, req, res, depth) {
  if (depth > MAX_REDIRECTS) { res.writeHead(508); res.end("too many redirects"); return; }
  var headers = {};
  // 防盗链: 有些 CDN（如魅族固件）拒绝空 Referer。透传浏览器带来的，没有就补目标站点自己的源
  var referer = req.headers.referer;
  if (!referer) referer = u.origin + "/";
  if (referer) headers.Referer = referer;
  for (var k in req.headers) {
    if (k.toLowerCase() === "range") headers.Range = req.headers[k];
  }
  var mod = u.protocol === "https:" ? https : http;
  var up = mod.request(u, { headers: headers }, function (ur) {
    var loc = ur.headers.location;
    if (ur.statusCode >= 300 && ur.statusCode < 400 && loc) {
      ur.resume();
      var next;
      try { next = upstream(new URL(loc, u).toString()); } catch (e) { res.writeHead(403); res.end(String(e.message)); return; }
      return relay(next, req, res, depth + 1);
    }
    var out = {};
    ["content-range", "content-length", "content-type"].forEach(function (h) {
      if (ur.headers[h]) out[h] = ur.headers[h];
    });
    if (depth > 0) out["X-Final-Url"] = encodeURIComponent(u.toString());
    out["Access-Control-Allow-Origin"] = "*";
    res.writeHead(ur.statusCode, out);
    ur.pipe(res);
  });
  up.on("error", function (e) { res.writeHead(502); res.end("upstream error: " + e.message); });
  up.end();
}
