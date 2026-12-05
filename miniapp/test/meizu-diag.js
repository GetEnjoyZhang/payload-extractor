// 魅族 OTA 诊断：解析 zip 目录 + payload manifest，并提取一个分区校验 SHA-256（这次修复的端到端验证入口）
// 用法: node test/meizu-diag.js <ota url> [分区名]
//   链接可以是 Flyme 官网的下载入口链接（flyme.com/zh/download?key=…，Node 的 fetch 会自动跟随 302），
//   也可以是 zip 直链。环境变量 PROXY=http://127.0.0.1:8787 时改走 web/tools/proxy.js（由代理补 Referer）。
var path = require("path");
var crypto = require("crypto");
var fs = require("fs");
var root = path.resolve(__dirname, "..");
var remotezip = require(path.join(root, "utils/remotezip.js"));
var payloadParser = require(path.join(root, "utils/payload.js"));
var extractor = require(path.join(root, "utils/extractor.js"));

var url = process.argv[2];
var wantPart = process.argv[3] || "init_boot";
if (!url) { console.error("missing url"); process.exit(1); }

var lastReq = 0, reqCount = 0, statuses = {};
// PROXY=http://127.0.0.1:8799 时经代理访问（代理负责补 Referer、跟随 302），客户端自己不带 Referer
var PROXY = process.env.PROXY || "";
function fetchRange(u, start, endIncl) {
  var wait = Math.max(0, lastReq + 1200 - Date.now());
  return new Promise(function (r) { setTimeout(r, wait); }).then(function () {
    lastReq = Date.now(); reqCount++;
    var headers = { Range: "bytes=" + start + "-" + endIncl };
    if (!PROXY) headers.Referer = "https://firmware-res.flyme.com/";
    return fetch(PROXY ? PROXY + "?u=" + encodeURIComponent(u) : u, { headers: headers });
  }).then(function (r) {
    statuses[r.status] = (statuses[r.status] || 0) + 1;
    if (r.status !== 206) throw new Error("HTTP " + r.status + " for range " + start + "-" + endIncl);
    var cr = r.headers.get("content-range"), total = null;
    if (cr) { var m = /\/(\d+)\s*$/.exec(cr); if (m) total = parseInt(m[1]); }
    return r.arrayBuffer().then(function (ab) { return { buf: new Uint8Array(ab), total: total }; });
  });
}

function sinkFor(file) {
  var fd = fs.openSync(file, "w");
  var size = 0;
  return {
    setLength: function (n) { size = n; fs.ftruncateSync(fd, n); },
    writeAt: function (pos, u8, off, len) {
      fs.writeSync(fd, Buffer.from(u8.buffer, u8.byteOffset + off, len), 0, len, pos);
    },
    close: function () { fs.closeSync(fd); },
    size: function () { return size; }
  };
}

(async function main() {
  var z = new remotezip.RemoteZip(url, fetchRange);
  var t0 = Date.now();
  await z.open();
  console.log("zip size: " + z.totalSize + " (" + (z.totalSize / 1073741824).toFixed(2) + " GiB), entries: " + z.entries.length + ", reqs: " + reqCount);
  z.entries.forEach(function (e) {
    console.log("  " + (e.method === 0 ? "STORED" : "DEFLATE") + " c=" + e.csize + " u=" + e.usize + " lho=" + e.lho + "  " + e.name);
  });
  var pe = z.entries.filter(function (e) { return /payload\.bin$/.test(e.name); })[0];
  if (!pe) { console.log("NO payload.bin"); return; }
  var mf = await payloadParser.parse(function (off, len) { return z.readEntryBytes(pe, off, len); });
  console.log("manifest: block=" + mf.blockSize + " partitions=" + mf.partitions.length + " dataStart=" + mf.dataStart);
  var typeCount = {};
  mf.partitions.forEach(function (p) {
    var types = {};
    p.ops.forEach(function (o) { types[o.type] = (types[o.type] || 0) + 1; typeCount[o.type] = (typeCount[o.type] || 0) + 1; });
    var data = 0;
    p.ops.forEach(function (o) { data += o.dataLength; });
    console.log("  " + p.name + " size=" + p.size + " ops=" + p.ops.length + " types=" + JSON.stringify(types) + " dataBytes=" + data + " hash=" + (p.imageHash ? "yes" : "no"));
  });
  console.log("op types: " + JSON.stringify(typeCount));
  var part = null;
  mf.partitions.forEach(function (p) { if (p.name === wantPart) part = p; });
  if (!part) part = mf.partitions.reduce(function (a, b) { return (a.ops.length <= b.ops.length && a.size < 8 * 1024 * 1024) ? a : (b.size < 8 * 1024 * 1024 ? b : a); });
  console.log("extracting partition: " + part.name + " (" + part.size + " bytes)");
  var out = path.join(require("os").tmpdir(), "meizu_" + part.name + ".img");
  var sink = sinkFor(out);
  await extractor.extractPartition(z, pe, mf, part, sink, function () {});
  sink.close();
  var buf = fs.readFileSync(out);
  var sha = crypto.createHash("sha256").update(buf).digest("hex");
  var expect = part.imageHash ? Buffer.from(part.imageHash).toString("hex") : null;
  console.log("sha256   : " + sha);
  console.log("expected : " + expect);
  console.log("VERIFY   : " + (expect ? (sha === expect ? "PASS" : "FAIL") : "(no hash in manifest)"));
  console.log("magic    : " + JSON.stringify(buf.slice(0, 8).toString("latin1")));
  console.log("out: " + out + "  reqs=" + reqCount + " statuses=" + JSON.stringify(statuses) + " time=" + ((Date.now() - t0) / 1000).toFixed(1) + "s");
})().catch(function (e) { console.error("ERROR: " + (e && e.stack || e)); console.error("reqs=" + reqCount + " statuses=" + JSON.stringify(statuses)); process.exit(2); });
