"""源包兼容性检查：抓取配置、看 jar 形态、给出各端结论。

为什么需要它
------------
群友问“这个源能不能用”时，只查文档只能回答“要看格式”。真正有用的是把
`api.json` 拉下来、看顶层 spider/jar、判断 dex/class/加密壳，再按端给结论。
这个模块只做**只读静态检查**：不执行 jar、不挂载、不碰生产 data 目录。

安全边界（群友可以贴任意 URL，必须当成不可信输入）
--------------------------------------------------
  · 只允许 http(s)，禁止 URL 带用户密码；
  · 域名必须解析到公网地址，拒绝回环/内网/链路本地/云元数据（防 SSRF）；
  · 连接时用已校验的 IP 直连并保留 SNI，防 DNS rebinding；
  · 限制超时、响应体大小、重定向次数；https 不允许降级到 http；
  · jar 只做 ZIP 目录读取，不执行、不落盘；
  · 配置里的站点名只用于计数，不原样进模型提示，避免提示注入。

环境变量/面板可关：QQBOT_SOURCE_CHECK=0。
"""

from __future__ import annotations

import hashlib
import http.client
import io
import ipaddress
import json
import re
import socket
import ssl
import threading
import time
import urllib.parse
import zipfile
from dataclasses import dataclass, field

import logging

log = logging.getLogger("meowbot.sourcecheck")

MAX_CONFIG_BYTES = 4 * 1024 * 1024
MAX_REDIRECTS = 3
USER_AGENT = "meowbot-source-check/1"
URL_RE = re.compile(r"https?://[A-Za-z0-9\-._~:/?#\[\]@!$&'()*+,;=%]+", re.I)
SOURCE_WORDS = (
    "源", "api.json", "config", "兼容", "支持", "能不能用", "能用吗", "导入",
    "spider", "jar", "dex", "站",
)
DEEP_WORDS = (
    "报错", "错误", "失败", "日志", "堆栈", "异常", "exception", "error", "traceback",
    "converted", "spider", "jar", "dex", "api.json", "config.all", "导入",
    "兼容", "源包", "源", "http://", "https://", "无法", "打不开", "播不了",
    "功能", "实现", "原理", "机制", "怎么用", "怎么设置", "是否支持", "支持吗",
)


@dataclass
class SourceRequest:
    url: str
    explicit: bool = True


@dataclass
class FetchResult:
    url: str
    data: bytes
    content_type: str
    status: int


class SourceError(Exception):
    pass


_FAKE_IP_NET = ipaddress.ip_network("198.18.0.0/15")


def _public_or_fake_ip(addr) -> bool:
    """公网地址，或本地代理 fake-ip 段（198.18.0.0/15）。

    OECT/路由器开了 Clash/Surge 等 fake-ip 后，github.com 等公网域名会解析成
    198.18.x.x，再由本地 TUN/代理按原域名转发；TLS 仍按原域名校验证书。
    这里只额外放行这个保留段，回环/RFC1918/链路本地/云元数据等继续拦截。
    """
    if addr.is_global:
        return True
    return getattr(addr, "version", 0) == 4 and addr in _FAKE_IP_NET


def _clean_url(raw: str) -> str:
    return (raw or "").strip().rstrip(".,;，。；、!?！？")


def detect_source_request(question: str) -> SourceRequest | None:
    """识别“这个源能不能用”类问题；返回 URL（可能为空，表示要追问地址）。"""
    text = question or ""
    m = URL_RE.search(text)
    if m:
        url = _clean_url(m.group(0))
        low = text.lower()
        if any(w in low for w in SOURCE_WORDS) or url.lower().endswith((".json", ".jar")):
            return SourceRequest(url)
        return None
    # 没有 URL 但明确在问“这个源/源能否兼容”：引导用户给地址，不查文档。
    if re.search(
        r"(这个源|这源|源能否|源能不能|源.*兼容|源.*支持|源.*能用|源.*可用|兼容.*源|支持.*源)",
        text,
    ):
        return SourceRequest("")
    return None


def looks_deep(question: str) -> bool:
    """技术排障类问题：不要被 BM25 高分骗去走单轮直答。"""
    low = (question or "").lower()
    return any(w in low for w in DEEP_WORDS)


def redact_url(raw: str) -> str:
    """日志/issue 只保留 scheme+host+path，丢掉 query/fragment/userinfo。"""
    try:
        p = urllib.parse.urlsplit(raw)
        host = p.hostname or ""
        port = f":{p.port}" if p.port and p.port not in (80, 443) else ""
        return f"{p.scheme}://{host}{port}{p.path}"
    except Exception:
        return ""


def _md5(data: bytes) -> str:
    return hashlib.md5(data).hexdigest()


def _expected_md5(spec: str) -> str:
    m = re.search(r";md5;([0-9a-fA-F]{32})", spec or "")
    return m.group(1).lower() if m else ""


def _strip_md5(spec: str) -> str:
    """;md5; 是 CatVod 的缓存后缀，不是 URL 路径；请求前必须去掉。"""
    return re.sub(r";md5;[0-9a-fA-F]{32}", "", spec or "")


def _absolutize(spec: str, base: str) -> str:
    spec = (spec or "").strip()
    if not spec:
        return ""
    md5 = _expected_md5(spec)
    bare = re.sub(r";md5;[0-9a-fA-F]{32}", "", spec)
    if not bare.lower().startswith(("http://", "https://")):
        bare = urllib.parse.urljoin(base, bare)
    return bare + (f";md5;{md5}" if md5 else "")


class SafeFetcher:
    """只用公网 IP 的 GET；连接固定到已校验地址，防 DNS rebinding。"""

    def __init__(self, timeout: float = 20.0, max_bytes: int = MAX_CONFIG_BYTES,
                 allow_private: bool = False):
        self.timeout = max(1.0, float(timeout))
        self.max_bytes = max(1024, int(max_bytes))
        self.allow_private = allow_private
        self._ssl = ssl.create_default_context()

    # -- URL / DNS ---------------------------------------------------------
    def _parts(self, url: str):
        try:
            p = urllib.parse.urlsplit(url)
        except ValueError as exc:
            raise SourceError(f"地址格式不对：{exc}") from exc
        if p.scheme.lower() not in ("http", "https"):
            raise SourceError("只支持 http(s) 地址")
        if p.username or p.password:
            raise SourceError("地址里不能带用户名/密码")
        host = (p.hostname or "").strip()
        if not host:
            raise SourceError("地址没有主机名")
        try:
            host_ascii = host.encode("idna").decode("ascii")
        except UnicodeError as exc:
            raise SourceError("主机名不合法") from exc
        try:
            port = p.port or (443 if p.scheme.lower() == "https" else 80)
        except ValueError as exc:
            raise SourceError("端口不合法") from exc
        if not (1 <= port <= 65535):
            raise SourceError("端口不合法")
        return p.scheme.lower(), host_ascii, port

    def _resolve(self, host: str, port: int) -> list[str]:
        rows = None
        last_exc: socket.gaierror | None = None
        for attempt in range(2):
            try:
                rows = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
                break
            except socket.gaierror as exc:
                last_exc = exc
                if attempt == 0:
                    time.sleep(0.25)
        if rows is None:
            raise SourceError(f"解析不了主机名：{host}") from last_exc
        ips: list[str] = []
        for row in rows:
            ip = row[4][0].split("%", 1)[0]
            if ip not in ips:
                ips.append(ip)
        if not ips:
            raise SourceError("主机名没有可用地址")
        if not self.allow_private:
            blocked = []
            for ip in ips:
                try:
                    addr = ipaddress.ip_address(ip)
                except ValueError:
                    blocked.append(ip)
                    continue
                if not _public_or_fake_ip(addr):
                    blocked.append(ip)
            if blocked:
                raise SourceError("这个地址指向内网/本机，出于安全不能访问")
        return ips

    def _host_header(self, host: str, port: int, scheme: str) -> str:
        default = 443 if scheme == "https" else 80
        if port == default:
            return host
        if ":" in host and not host.startswith("["):
            host = f"[{host}]"
        return f"{host}:{port}"

    # -- HTTP --------------------------------------------------------------
    def _open(self, scheme: str, ip: str, host: str, port: int, path: str,
              headers: dict[str, str]):
        if scheme == "http":
            conn = http.client.HTTPConnection(ip, port, timeout=self.timeout)
        else:
            conn = _PinnedHTTPSConnection(host, ip, port, self.timeout, self._ssl)
        try:
            conn.request("GET", path or "/", headers=headers)
            return conn, conn.getresponse()
        except Exception:
            conn.close()
            raise

    def fetch(self, url: str, max_bytes: int | None = None) -> FetchResult:
        limit = max_bytes or self.max_bytes
        current = _strip_md5(url)
        for _ in range(MAX_REDIRECTS + 1):
            scheme, host, port = self._parts(current)
            ips = self._resolve(host, port)
            ip = ips[0]
            p = urllib.parse.urlsplit(current)
            path = urllib.parse.quote(p.path or "/", safe="/%:@!$&'()*+,;=-._~")
            if p.query:
                path += "?" + urllib.parse.quote(p.query, safe="=&%:@!$'()*+,;/?-._~")
            headers = {
                "Host": self._host_header(host, port, scheme),
                "User-Agent": USER_AGENT,
                "Accept": "application/json, application/java-archive, application/octet-stream, */*",
                "Accept-Encoding": "identity",
                "Connection": "close",
            }
            conn = None
            try:
                conn, resp = self._open(scheme, ip, host, port, path, headers)
                if resp.status in (301, 302, 303, 307, 308):
                    loc = (resp.getheader("Location") or "").strip()
                    resp.read(1)
                    if not loc:
                        raise SourceError(f"HTTP {resp.status} 没有跳转地址")
                    nxt = urllib.parse.urljoin(current, loc)
                    n_scheme = urllib.parse.urlsplit(nxt).scheme.lower()
                    if n_scheme not in ("http", "https"):
                        raise SourceError("跳转到了不支持的协议")
                    if scheme == "https" and n_scheme == "http":
                        raise SourceError("不允许 https 降级到 http")
                    current = nxt
                    continue
                if resp.status < 200 or resp.status >= 300:
                    raise SourceError(f"HTTP {resp.status}")
                length = resp.getheader("Content-Length")
                if length and length.isdigit() and int(length) > limit:
                    raise SourceError(f"文件太大（{int(length)} 字节，上限 {limit}）")
                buf = bytearray()
                while True:
                    chunk = resp.read(min(65536, limit - len(buf) + 1))
                    if not chunk:
                        break
                    buf.extend(chunk)
                    if len(buf) > limit:
                        raise SourceError(f"文件超过上限（{limit} 字节）")
                ctype = (resp.getheader("Content-Type") or "").split(";")[0].strip().lower()
                return FetchResult(current, bytes(buf), ctype, resp.status)
            except SourceError:
                raise
            except (socket.timeout, TimeoutError) as exc:
                raise SourceError("请求超时") from exc
            except Exception as exc:
                raise SourceError(f"请求失败：{type(exc).__name__}: {exc}") from exc
            finally:
                if conn is not None:
                    conn.close()
        raise SourceError("跳转次数太多")


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """连接固定到已校验 IP，但 TLS 仍用原主机名做 SNI/证书校验。"""

    def __init__(self, host: str, ip: str, port: int, timeout: float, context: ssl.SSLContext):
        super().__init__(host, port, timeout=timeout, context=context)
        self._pin_ip = ip

    def connect(self):
        sock = socket.create_connection((self._pin_ip, self.port), self.timeout)
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


# ---------------------------------------------------------------------------
# DEX 解析（只读 class 表，判断 d2j 2.4 的高风险类名）
# ---------------------------------------------------------------------------

@dataclass
class DexInfo:
    classes: int = 0
    csp_classes: int = 0
    non_ascii: int = 0
    samples: list[str] = field(default_factory=list)


def _uleb128(data: bytes, off: int) -> tuple[int, int]:
    value = 0
    shift = 0
    for _ in range(5):
        if off >= len(data):
            raise ValueError("uleb128 out of range")
        b = data[off]
        off += 1
        value |= (b & 0x7F) << shift
        if not (b & 0x80):
            return value, off
        shift += 7
    raise ValueError("bad uleb128")


def parse_dex_classes(data: bytes) -> DexInfo | None:
    """解析 dex 的 class_defs；失败返回 None。只读，不执行。"""
    try:
        if len(data) < 0x70 or data[:4] != b"dex\n":
            return None
        header_size = int.from_bytes(data[36:40], "little")
        if header_size < 0x70:
            return None
        s_size = int.from_bytes(data[56:60], "little")
        s_off = int.from_bytes(data[60:64], "little")
        t_size = int.from_bytes(data[64:68], "little")
        t_off = int.from_bytes(data[68:72], "little")
        c_size = int.from_bytes(data[96:100], "little")
        c_off = int.from_bytes(data[100:104], "little")
        if s_size > 300_000 or t_size > 200_000 or c_size > 200_000:
            return None
        if s_off + s_size * 4 > len(data) or t_off + t_size * 4 > len(data):
            return None
        if c_off + c_size * 32 > len(data):
            return None
        strings: list[str] = []
        for i in range(s_size):
            so = int.from_bytes(data[s_off + i * 4:s_off + i * 4 + 4], "little")
            if so >= len(data):
                strings.append("")
                continue
            try:
                _, p = _uleb128(data, so)
            except ValueError:
                strings.append("")
                continue
            end = data.find(b"\x00", p, min(len(data), p + 4096))
            if end < 0:
                end = min(len(data), p + 4096)
            raw = data[p:end]
            strings.append(raw.decode("utf-8", "replace"))
        descriptors: list[str] = []
        for i in range(t_size):
            to = int.from_bytes(data[t_off + i * 4:t_off + i * 4 + 4], "little")
            if 0 <= to < len(strings):
                descriptors.append(strings[to])
        classes: list[str] = []
        for i in range(c_size):
            # class_def 是 32 字节一条，class_idx 在最前 4 字节。
            ci = int.from_bytes(data[c_off + i * 32:c_off + i * 32 + 4], "little")
            if 0 <= ci < len(descriptors):
                classes.append(descriptors[ci])
        # class_defs 的 class_idx 是 type_ids 下标；个别混淆包会越界，已跳过。
        uniq = []
        seen = set()
        for d in classes:
            if d and d not in seen:
                seen.add(d)
                uniq.append(d)
        csp = sum(1 for d in uniq if d.startswith("Lcom/github/catvod/spider/"))
        non_ascii = sum(1 for d in uniq if any(ord(ch) > 127 for ch in d) or "?" in d)
        return DexInfo(
            classes=len(uniq),
            csp_classes=csp,
            non_ascii=non_ascii,
            samples=[d for d in uniq if any(ord(ch) > 127 for ch in d) or "?" in d][:3],
        )
    except Exception:
        return None


# ---------------------------------------------------------------------------
# 配置 / jar
# ---------------------------------------------------------------------------

@dataclass
class JarInfo:
    spec: str = ""
    url: str = ""
    size: int = 0
    md5: str = ""
    md5_expected: str = ""
    md5_ok: bool = True
    kind: str = "unknown"  # dex / class / guard / native / unknown
    entries: int = 0
    dex_count: int = 0
    class_count: int = 0
    csp_classes: int = 0
    non_ascii: int = 0
    dex_samples: list[str] = field(default_factory=list)
    error: str = ""


@dataclass
class SourceConfig:
    url: str
    sites: int = 0
    csp: int = 0
    py: int = 0
    js: int = 0
    direct: int = 0
    other: int = 0
    spider: str = ""
    spider_jvm: str = ""
    site_jars: int = 0
    lives: int = 0
    repos: int = 0
    repo_names: list[str] = field(default_factory=list)


@dataclass
class SourceReport:
    ok: bool
    text: str
    meta: dict = field(default_factory=dict)
    issue_url: str = ""


def _api_kind(api: str) -> str:
    a = (api or "").strip().lower()
    if a.startswith("csp_"):
        return "csp"
    if a.startswith("node:") or a.startswith("py:"):
        return "other"
    path = a.split("?", 1)[0]
    if path.endswith(".py"):
        return "py"
    if path.endswith(".js"):
        return "js"
    if a.startswith(("http://", "https://")):
        return "direct"
    return "other"


def parse_source_config(doc: dict, base_url: str) -> tuple[SourceConfig, dict | None]:
    sites = doc.get("sites")
    if not isinstance(sites, list):
        raise SourceError("配置里没有 sites 数组")
    cfg = SourceConfig(url=base_url, sites=len(sites))
    cfg.spider = _absolutize(str(doc.get("spider") or ""), base_url)
    cfg.spider_jvm = _absolutize(str(doc.get("spiderJvm") or ""), base_url)
    cfg.lives = len(doc.get("lives") or []) if isinstance(doc.get("lives"), list) else 0
    for s in sites:
        if not isinstance(s, dict):
            continue
        kind = _api_kind(str(s.get("api") or ""))
        if kind == "csp":
            cfg.csp += 1
        elif kind == "py":
            cfg.py += 1
        elif kind == "js":
            cfg.js += 1
        elif kind == "direct":
            cfg.direct += 1
        else:
            cfg.other += 1
        if str(s.get("jar") or "").strip():
            cfg.site_jars += 1
    return cfg, doc


def inspect_jar(spec: str, fetcher: SafeFetcher, max_bytes: int) -> JarInfo:
    info = JarInfo(spec=spec)
    if not spec:
        return info
    info.md5_expected = _expected_md5(spec)
    try:
        res = fetcher.fetch(spec, max_bytes=max_bytes)
        data = res.data
    except SourceError as exc:
        info.error = str(exc)
        return info
    info.url = res.url
    info.size = len(data)
    info.md5 = _md5(data)
    info.md5_ok = not info.md5_expected or info.md5 == info.md5_expected
    try:
        zf = zipfile.ZipFile(io.BytesIO(data))
    except Exception as exc:
        info.error = f"不是 ZIP/jar：{exc}"
        return info
    try:
        infos = zf.infolist()
        info.entries = len(infos)
        if len(infos) > 5000:
            info.error = "jar 条目太多"
            return info
        total = sum(max(0, i.file_size) for i in infos)
        if total > 200 * 1024 * 1024:
            info.error = "jar 解压体积过大"
            return info
        dexes = []
        csp = 0
        guard = False
        native = False
        for i in infos:
            name = i.filename.replace("\\", "/")
            low = name.lower()
            if low.endswith(".dex") and name.startswith("classes"):
                dexes.append(name)
            if name.startswith("com/github/catvod/spider/") and low.endswith(".class"):
                csp += 1
            if ("assets/" in low and low.endswith((".guard", ".grd"))) or (
                low.endswith(".so") and "guard" in low
            ):
                guard = True
            if low.endswith(".so"):
                native = True
        info.dex_count = len(dexes)
        info.csp_classes = csp
        info.class_count = sum(1 for i in infos if i.filename.lower().endswith(".class"))
        if guard:
            info.kind = "guard"
        elif dexes:
            info.kind = "dex"
        elif info.class_count:
            info.kind = "class"
        elif native:
            info.kind = "native"
        # 只解析前 3 个 dex，避免大包拖时间
        for name in dexes[:3]:
            try:
                ent = zf.getinfo(name)
                if ent.file_size > 32 * 1024 * 1024:
                    continue
                dex = parse_dex_classes(zf.read(name))
            except Exception:
                dex = None
            if dex:
                info.csp_classes = max(info.csp_classes, dex.csp_classes)
                info.non_ascii += dex.non_ascii
                info.dex_samples.extend(dex.samples)
    finally:
        zf.close()
    return info


# ---------------------------------------------------------------------------
# 检查器
# ---------------------------------------------------------------------------

class SourceInspector:
    def __init__(self, config, settings=None, *, allow_private: bool = False):
        self.config = config
        self.settings = settings
        self.allow_private = allow_private
        self._cache: dict[str, tuple[float, SourceReport]] = {}
        self._usage: dict[tuple[str, str], list[float]] = {}
        self._lock = threading.Lock()

    def _sv(self, key: str, group: str, default):
        if self.settings is None:
            return getattr(self.config, key, default)
        try:
            return self.settings.value(key, group)
        except Exception:
            return getattr(self.config, key, default)

    def enabled(self, group: str) -> bool:
        return bool(self._sv("source_check_enabled", group, True))

    def _allow(self, group: str, user: str) -> tuple[bool, str]:
        now = time.time()
        cooldown = int(self._sv("source_check_cooldown", group, 60))
        daily_user = int(self._sv("source_check_daily_user", group, 5))
        daily_group = int(self._sv("source_check_daily_group", group, 20))
        with self._lock:
            for key in ((group, f"u:{user}"), (group, "g")):
                rows = [t for t in self._usage.get(key, []) if now - t < 86400]
                self._usage[key] = rows
            user_rows = self._usage.setdefault((group, f"u:{user}"), [])
            group_rows = self._usage.setdefault((group, "g"), [])
            if cooldown > 0 and user_rows and now - user_rows[-1] < cooldown:
                wait = int(cooldown - (now - user_rows[-1])) + 1
                return False, f"刚查过一次，{wait} 秒后再试。"
            if daily_user > 0 and len(user_rows) >= daily_user:
                return False, f"今天你已查了 {daily_user} 次源，先提 issue 或明天再试。"
            if daily_group > 0 and len(group_rows) >= daily_group:
                return False, "本群今天查源次数已用完，直接提 issue 吧。"
            user_rows.append(now)
            group_rows.append(now)
            return True, ""

    def inspect(self, url: str, group: str = "", user: str = "") -> SourceReport:
        if not self.enabled(group):
            return SourceReport(False, "源检查已在设置里关闭；可以看文档或 @ 管理员。", {"status": "source_off"})
        key = _clean_url(url)
        now = time.time()
        with self._lock:
            hit = self._cache.get(key)
            if hit and now - hit[0] < 600:
                return hit[1]
        allowed, why = self._allow(group, user)
        if not allowed:
            return SourceReport(False, why, {"status": "source_rate"})
        try:
            report = self._inspect(key, group)
        except Exception as exc:
            log.warning("源检查异常 %s: %s", redact_url(key), exc)
            issue = self._issue("源检查异常", key, "", type(exc).__name__, "")
            text = (
                f"这个源检查时出错了（{type(exc).__name__}）；把配置内容贴出来，"
                "或提 issue 附地址。"
            )
            if issue:
                text += f"\n\n提 issue：{issue}"
            report = SourceReport(
                False,
                text,
                {"status": "source_check", "reason": type(exc).__name__},
                issue,
            )
        with self._lock:
            self._cache[key] = (now, report)
            while len(self._cache) > 200:
                self._cache.pop(next(iter(self._cache)))
        return report

    def _inspect(self, url: str, group: str = "") -> SourceReport:
        start = time.monotonic()
        timeout = int(self._sv("source_check_timeout", group, 20) or 20)
        max_mb = int(self._sv("source_check_max_mb", group, 16) or 16)
        max_bytes = max(1, max_mb) * 1024 * 1024
        fetcher = SafeFetcher(timeout=timeout, max_bytes=MAX_CONFIG_BYTES,
                              allow_private=self.allow_private)
        meta = {"status": "source_check", "tools": "inspect_source", "source_url": redact_url(url)}
        try:
            cfg_url, doc = self._load_config(fetcher, url)
            cfg, raw = parse_source_config(doc, cfg_url)
            cfg.repos = int(doc.get("_repos") or 0)
            cfg.repo_names = [str(x) for x in (doc.get("_repo_names") or [])][:6]
        except SourceError as exc:
            text = f"这个源我没法直接判断：{exc}\n\n把 api.json/config.all.json 地址发我，或直接把文件内容贴出来；如果确认地址没问题，可以提 issue 附上地址和报错。"
            issue = self._issue("源检查失败", url, "", str(exc), "")
            if issue:
                text += f"\n\n提 issue：{issue}"
            meta.update({"reason": str(exc), "total_ms": int((time.monotonic() - start) * 1000)})
            return SourceReport(False, text, meta, issue)

        jar_spec = cfg.spider or cfg.spider_jvm
        jar = inspect_jar(jar_spec, fetcher, max_bytes) if jar_spec else JarInfo()
        site_jar_infos = []
        # 站点级 jar 只抽查前 2 个不同的，避免一个仓拖几十个下载
        seen = {jar_spec}
        if cfg.site_jars:
            for s in raw.get("sites") or []:
                spec = _absolutize(str((s or {}).get("jar") or ""), cfg.url)
                if not spec or spec in seen:
                    continue
                seen.add(spec)
                site_jar_infos.append(inspect_jar(spec, fetcher, max_bytes))
                if len(site_jar_infos) >= 2:
                    break

        text, verdict, risk = self._render(cfg, jar, site_jar_infos)
        issue = ""
        if risk:
            digest = jar.md5 or (site_jar_infos[0].md5 if site_jar_infos else "")
            issue = self._issue("源兼容性问题", url, digest, verdict, "")
            if issue:
                text += f"\n\n提 issue：{issue}"
        meta.update({
            "reason": verdict,
            "top": urllib.parse.urlsplit(cfg_url).hostname or "",
            "total_ms": int((time.monotonic() - start) * 1000),
            "issue_url": issue,
            "sites": cfg.sites,
            "csp": cfg.csp,
            "py": cfg.py,
            "js": cfg.js,
        })
        return SourceReport(True, text, meta, issue)

    def _load_config(self, fetcher: SafeFetcher, url: str) -> tuple[str, dict]:
        res = fetcher.fetch(url, max_bytes=MAX_CONFIG_BYTES)
        raw = res.data
        if not raw.strip():
            raise SourceError("返回空内容")
        if raw.lstrip().startswith(b"<"):
            raise SourceError("返回的是网页，不是 JSON 配置")
        try:
            doc = json.loads(raw.decode("utf-8-sig", "replace"))
        except Exception as exc:
            raise SourceError(f"不是合法 JSON：{exc}") from exc
        if not isinstance(doc, dict):
            raise SourceError("配置顶层不是对象")
        urls = doc.get("urls")
        if isinstance(urls, list) and urls:
            first = None
            for item in urls:
                if isinstance(item, dict):
                    u = str(item.get("url") or "").strip()
                elif isinstance(item, str):
                    u = item.strip()
                else:
                    continue
                if u:
                    first = _absolutize(u, res.url)
                    break
            if not first:
                raise SourceError("多仓索引里没有可用地址")
            res2 = fetcher.fetch(first, max_bytes=MAX_CONFIG_BYTES)
            try:
                inner = json.loads(res2.data.decode("utf-8-sig", "replace"))
            except Exception as exc:
                raise SourceError(f"多仓里的第一个仓不是 JSON：{exc}") from exc
            if not isinstance(inner, dict):
                raise SourceError("多仓里的第一个仓不是对象")
            # 保留多仓信息给上层；实际检查第一个仓
            inner["_repos"] = len(urls)
            inner["_repo_names"] = [
                str(x.get("name") or x.get("url") or "") for x in urls if isinstance(x, dict)
            ]
            return res2.url, inner
        return res.url, doc

    def _render(self, cfg: SourceConfig, jar: JarInfo, site_jars: list[JarInfo]):
        risk = False
        lines = []
        top = jar
        probe = top
        site_only = False
        if not top.spec and site_jars:
            probe = site_jars[0]
            site_only = True
        if cfg.spider_jvm:
            jvm = "可加载（class 包，JVM 直接用）"
        elif cfg.spider:
            if top.kind == "dex":
                if top.non_ascii:
                    jvm = f"高风险（检测到 {top.non_ascii} 个非 ASCII 类名，dex2jar 2.4 可能失败）"
                    risk = True
                else:
                    jvm = "导入时自动 dex→class；通常可用"
            elif top.kind == "guard":
                jvm = "加密壳（JVM 需自动解密，可能失败）"
                risk = True
            elif top.kind == "class":
                jvm = "可加载（class 包）"
            elif top.kind == "native":
                jvm = "含原生库，JVM 端风险高"
                risk = True
            else:
                jvm = "程序包格式未知"
                risk = True
        elif site_only:
            if probe.kind == "dex":
                jvm = "站点级 dex，导入时自动转换；通常可用"
            elif probe.kind == "class":
                jvm = "站点级 class，JVM 可加载"
            elif probe.kind in ("guard", "native"):
                jvm = "站点级加密/原生包，JVM 端有风险"
                risk = True
            else:
                jvm = "站点级程序包格式未知"
                risk = True
        elif cfg.csp:
            jvm = "依赖当前基础包；单独导入时 csp_ 站会被跳过"
            risk = True
        else:
            jvm = "无 jar 需求（直连/脚本）"

        if cfg.spider:
            if top.kind == "dex":
                tv = "可用（dex 直接加载）"
            elif top.kind == "class":
                tv = "不可用（TV 只认 dex）"
                risk = True
            elif top.kind == "guard":
                tv = "加密壳（看设备是否支持）"
                risk = True
            elif top.kind == "native":
                tv = "含原生库（看 ABI）"
                risk = True
            else:
                tv = "程序包格式未知"
                risk = True
        elif cfg.spider_jvm:
            tv = "不可用（只有 class 包）"
            risk = True
        elif site_only:
            if probe.kind == "dex":
                tv = "站点级 dex，可用"
            elif probe.kind == "class":
                tv = "不可用（站点级只有 class 包）"
                risk = True
            elif probe.kind in ("guard", "native"):
                tv = "站点级加密/原生包，看设备支持"
                risk = True
            else:
                tv = "站点级程序包格式未知"
                risk = True
        elif cfg.csp:
            tv = "依赖当前 TV 基础包；单独导入会被跳过"
            risk = True
        else:
            tv = "无 jar 需求"

        if cfg.spider_jvm:
            ios = "可加载（class 包）"
        elif cfg.spider:
            if top.kind == "dex":
                ios = "端内 dex2jar（慢；非 ASCII 类名会失败）" if top.non_ascii else "端内 dex2jar（慢，通常可用）"
            elif top.kind == "class":
                ios = "可加载（class 包）"
            elif top.kind == "guard":
                ios = "加密壳，不支持"
                risk = True
            elif top.kind == "native":
                ios = "含原生库，不支持"
                risk = True
            else:
                ios = "程序包格式未知"
                risk = True
        elif site_only:
            ios = "看站点级 jar 形态（iOS 只支持 class）" if probe.kind != "class" else "可加载（站点级 class）"
        elif cfg.csp:
            ios = "依赖当前 iOS 基础包"
        else:
            ios = "无 jar 需求"

        lines.append(f"结论：TV / Fongmi：{tv}；Web / PC / Docker / 飞牛：{jvm}；iOS：{ios}")
        lines.append(
            f"配置：{cfg.sites} 站（csp_ {cfg.csp} / py {cfg.py} / js {cfg.js} / 直连 {cfg.direct}"
            + (f" / 其他 {cfg.other}" if cfg.other else "")
            + "）"
        )
        desc = "无程序包"
        if top.spec:
            desc = f"{top.kind}，{top.size / 1024 / 1024:.1f}MB" if top.size else top.kind
            desc += f"，md5 {'对' if top.md5_ok else '不对'}" if top.md5_expected else "，未带 md5"
            if not top.md5_ok:
                risk = True
            if top.error:
                desc += f"（{top.error}）"
                risk = True
        elif site_only:
            desc = (
                f"顶层无包；站点级 jar {cfg.site_jars} 个（抽查 {probe.kind}"
                + (f"，{probe.size / 1024 / 1024:.1f}MB" if probe.size else "")
                + (f"，md5 {'对' if probe.md5_ok else '不对'}）" if probe.md5_expected else "，未带 md5）")
            )
            if not probe.md5_ok or probe.error:
                risk = True
        lines.append("程序包：" + desc)
        if cfg.spider and cfg.spider_jvm:
            lines.append("说明：顶层同时有 dex 和 class 包，JVM 优先用 class。")
        if cfg.site_jars:
            lines.append(f"站点级 jar：{cfg.site_jars} 个" + (f"（抽查 {len(site_jars)} 个）" if site_jars else ""))
        if cfg.py:
            lines.append("运行时：py 站需要 Python 运行时（TV 模块 / pyrt），没装会提示缺失。")
        if cfg.js:
            lines.append("运行时：js 站需要 Node 运行时（drpy / TV Node 模块）。")
        if cfg.repos:
            lines.append(f"这是多仓索引（{cfg.repos} 个仓），我只查了第一个；其它仓可单独发我。")
        if cfg.other:
            lines.append(f"注意：{cfg.other} 个站的 api 是内联 node:/py: 或未知形式，导入时会被跳过。")
            risk = True
        if probe.non_ascii:
            # 类名里的藏文等字形在卡片字体里会变豆腐块，只报数量，不把原文贴给用户。
            lines.append(
                f"风险：程序包里有 {probe.non_ascii} 个非 ASCII 类名，"
                "当前 dex2jar 2.4 已知会转换失败；这类包建议 TV 用，JVM 先别导。"
            )
        lines.append("")
        if risk:
            lines.append("建议：先按上面的结论选端；JVM 失败时提 issue，附源地址、jar md5、站点数和导入报错。")
        else:
            lines.append("建议：可直接导入；导入后看可用站数，异常再提 issue。")
        text = "\n".join(lines)
        if len(text) > 1000:
            text = text[:1000].rstrip() + "…"
        return text, f"tv={tv}; jvm={jvm}", risk

    def _issue(self, title: str, url: str, md5: str, verdict: str, error: str) -> str:
        repo = getattr(self.config, "issue_repo", "upchr/meow")
        host = urllib.parse.urlsplit(url).hostname or "source"
        # 只带标题：QQ 单条正文里塞不进几 KB 的 URL 编码 body，链接会被分段截断。
        # 具体证据（源地址/md5/站点数/报错）已经在回答正文里，用户粘进 issue 即可。
        q = urllib.parse.urlencode({"title": f"[源兼容] {host} {title}", "labels": "qqbot"})
        return f"https://github.com/{repo}/issues/new?{q}"