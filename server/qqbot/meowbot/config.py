"""运行配置：一切从环境变量读，密钥不落盘。

配置项与默认值见 README。这里只做两件事：
  1. 解析环境变量并给出可直接运行的默认值；
  2. 把仓库内路径（site/docs、日志目录）解析成绝对路径。
"""

from __future__ import annotations

import json
import os
from dataclasses import dataclass
from pathlib import Path

_HERE = Path(__file__).resolve()
# 仓库里是 <repo>/server/qqbot/meowbot/config.py；容器里是 /app/meowbot/config.py，
# 后者没有第 4 层父目录，回退到 /app。
REPO_ROOT = _HERE.parents[3] if len(_HERE.parents) > 3 else _HERE.parents[1]
WEB_PACKAGE_JSON = REPO_ROOT / "client" / "apps" / "web" / "package.json"
DEFAULT_LOG_PATH = REPO_ROOT / "tmp" / "2026-12-08-qqbot-p0" / "events.jsonl"


def _env(name: str, default: str = "") -> str:
    return os.environ.get(name, default).strip()


def _env_float(name: str, default: float) -> float:
    raw = _env(name)
    if not raw:
        return default
    try:
        return float(raw)
    except ValueError:
        raise SystemExit(f"{name} 需要是数字，当前值：{raw!r}")


def _env_int(name: str, default: int) -> int:
    raw = _env(name)
    if not raw:
        return default
    try:
        return int(raw)
    except ValueError:
        raise SystemExit(f"{name} 需要是整数，当前值：{raw!r}")


def _env_bool(name: str, default: bool = False) -> bool:
    raw = _env(name).lower()
    if not raw:
        return default
    return raw in ("1", "true", "yes", "on")


DEFAULT_WELCOME_TEXT = (
    "欢迎加入猫窝MeowTV交流群 🎉 @我提问：导入源包 / 播不了 / 片库等"
)


def read_version() -> str:
    """版本号唯一真源是 web 的 package.json，机器人不单独维护一份。"""
    try:
        data = json.loads(WEB_PACKAGE_JSON.read_text(encoding="utf-8"))
        return str(data.get("version", "unknown"))
    except Exception:
        return "unknown"


@dataclass(frozen=True)
class Config:
    appid: str
    secret: str
    docs_root: Path
    llm_base_url: str
    llm_model: str
    llm_api_key: str
    llm_timeout: int
    llm_max_tokens: int
    agent_enabled: bool
    agent_max_steps: int
    admin_openids: frozenset[str]
    code_roots: tuple[Path, ...]
    # 代码检索默认对群友开放（只读、只返回片段）；读整文件仍只给管理员。
    code_search_public: bool
    # 源兼容性检查：群友贴 URL 时只读抓取/看 jar；不执行、不碰生产数据。
    source_check_enabled: bool
    source_check_timeout: int
    source_check_max_mb: int
    source_check_daily_user: int
    source_check_daily_group: int
    source_check_cooldown: int
    followup_ttl: int
    embed_enabled: bool
    embed_base_url: str
    embed_model: str
    embed_api_key: str
    embed_timeout: int
    embed_weight: float
    embed_top: int
    max_images: int
    attach_chars: int
    image_reply: str
    image_min_chars: int
    card_font: str
    card_mono: str
    card_icon: str
    asr_url: str
    asr_key: str
    asr_model: str
    asr_timeout: int
    issue_enabled: bool
    issue_repo: str
    issue_token: str
    issue_label: str
    issue_daily: int
    issue_min_chars: int
    site_base: str
    group_allowlist: frozenset[str]
    group_no: str
    version: str
    top_k: int
    min_score: float
    daily_group_limit: int
    daily_user_limit: int
    max_turns: int
    session_ttl: int
    max_chars: int
    segment_len: int
    max_segments: int
    group_rate: float
    group_burst: float
    user_rate: float
    user_burst: float
    log_path: Path
    log_question: bool
    watchdog_stale: float
    watchdog_grace: float
    view_host: str
    view_port: int
    view_token: str
    notify_enabled: bool
    notify_repo: str
    notify_groups: frozenset[str]
    notify_baseline: str
    notify_poll: int
    notify_at_all: bool
    notify_links: bool
    notify_quiet: str
    notify_state: Path
    state_dir: Path
    faq_root: Path
    rewrite_enabled: bool
    recent_ttl: int
    recent_max: int
    # 非 @ 自动答疑：默认全关，按群开；这些只是 .env 默认值，面板/群内命令可覆盖。
    auto_answer: str
    auto_groups: frozenset[str]
    auto_delay: int
    auto_admin_delay: int
    auto_admin_takeover: bool
    auto_skip_admins: bool
    auto_min_score: float
    auto_min_docs: int
    auto_max_chars: int
    auto_user_cooldown: int
    auto_group_gap: int
    auto_daily_group: int
    auto_daily_user: int
    auto_per_minute: int
    auto_quiet: str
    welcome_reply: str
    welcome_bot: str
    welcome_text: str
    welcome_daily_group: int
    welcome_gap: int
    # --- 长期记忆 / 拟人节奏 / web_fetch（不配置也有合理默认） ---
    case_ttl_days: int = 30
    group_memory_ttl_days: int = 30
    topic_window: int = 1800
    human_delay_max: float = 1.5
    ack_delay_sec: float = 15.0
    web_fetch_timeout: int = 12
    web_fetch_max_bytes: int = 1024 * 1024
    # 内部 SearXNG（留空则不暴露 web_search 工具）
    search_base_url: str = ""
    search_timeout: int = 10
    # k3s 隔离沙箱探针（留空则不暴露 sandbox_probe 工具）
    sandbox_probe_url: str = ""
    sandbox_probe_token: str = ""
    sandbox_probe_timeout: int = 85
    code_release_dir: Path = Path("/code/meow-release")
    code_release_repo: str = "upchr/meow"
    # --- 上下文预算 / Agent 循环（1M 模型可用大窗口，但不无脑灌满） ---
    agent_max_calls: int = 24
    agent_timeout_sec: int = 120
    history_keep: int = 40
    history_summary_msgs: int = 40
    history_summary_chars: int = 240
    context_budget_chars: int = 120000
    group_context_limit: int = 120
    group_context_window: int = 1440
    auto_gate_per_minute: int = 6

    def group_allowed(self, group_openid: str) -> bool:
        return not self.group_allowlist or group_openid in self.group_allowlist

    def doc_url(self, source: str) -> str:
        """把 site/docs 相对路径转成文档站 URL。

        VitePress 站点是 cleanUrls=false：`/guide/playback/` 会 404，
        正确形式是 `/guide/playback.html` 或省略斜杠的 `/guide/playback`。
        """
        rel = source.replace("\\", "/")
        if rel == "index.md":
            return self.site_base
        if rel.endswith(".md"):
            rel = rel[:-3] + ".html"
        return self.site_base.rstrip("/") + "/" + rel.lstrip("/")

    @classmethod
    def from_env(cls, require_credentials: bool = True) -> "Config":
        appid = _env("QQ_APPID")
        secret = _env("QQ_APP_SECRET")
        if require_credentials and (not appid or not secret):
            raise SystemExit(
                "缺少 QQ_APPID / QQ_APP_SECRET。\n"
                "在 QQ 开放平台 -> 开发 -> 开发设置 里获取，然后：\n"
                '  PowerShell:  $env:QQ_APPID="..."; $env:QQ_APP_SECRET="..."\n'
                "Secret 只在创建时展示一次，丢失只能重置。"
            )

        docs_raw = _env("QQBOT_DOCS_ROOT")
        docs_root = Path(docs_raw) if docs_raw else REPO_ROOT / "site" / "docs"
        if not docs_root.is_absolute():
            docs_root = (REPO_ROOT / docs_root).resolve()

        groups = {
            item.strip()
            for item in _env("QQBOT_GROUPS").replace("，", ",").split(",")
            if item.strip()
        }
        notify_groups = {
            item.strip()
            for item in _env("QQBOT_NOTIFY_GROUPS").replace("，", ",").split(",")
            if item.strip()
        }
        auto_groups = {
            item.strip()
            for item in _env("QQBOT_AUTO_GROUPS").replace("，", ",").split(",")
            if item.strip()
        }
        admin_openids = frozenset(
            item.strip()
            for item in _env("QQBOT_ADMIN_OPENIDS").replace("，", ",").split(",")
            if item.strip()
        )
        code_roots = tuple(
            (REPO_ROOT / item).resolve() if not Path(item).is_absolute() else Path(item)
            for item in _env("QQBOT_CODE_ROOTS").replace("，", ",").split(",")
            if item.strip()
        )

        log_raw = _env("QQBOT_LOG")
        log_path = Path(log_raw) if log_raw else DEFAULT_LOG_PATH
        if not log_path.is_absolute():
            log_path = (REPO_ROOT / log_path).resolve()

        state_raw = _env("QQBOT_NOTIFY_STATE")
        notify_state = Path(state_raw) if state_raw else REPO_ROOT / "tmp" / "2026-12-08-qqbot-p0" / "notify_state.json"
        if not notify_state.is_absolute():
            notify_state = (REPO_ROOT / notify_state).resolve()

        # 引用消息缓存必须落盘：容器里 /app/state 是 bind mount，重启不丢。
        state_dir_raw = _env("QQBOT_STATE_DIR")
        state_dir = Path(state_dir_raw) if state_dir_raw else REPO_ROOT / "state"
        if not state_dir.is_absolute():
            state_dir = (REPO_ROOT / state_dir).resolve()

        return cls(
            appid=appid,
            secret=secret,
            docs_root=docs_root,
            llm_base_url=_env("MEOW_LLM_BASE_URL", "http://127.0.0.1:8788/v1").rstrip("/"),
            llm_model=_env("MEOW_LLM_MODEL", "hy4flash-free"),
            llm_api_key=_env("MEOW_LLM_KEY"),
            llm_timeout=_env_int("MEOW_LLM_TIMEOUT", 60),
            llm_max_tokens=_env_int("MEOW_LLM_MAX_TOKENS", 8000),
            agent_enabled=_env_bool("QQBOT_AGENT_ENABLED", True),
            agent_max_steps=max(2, _env_int("QQBOT_AGENT_MAX_STEPS", 12)),
            admin_openids=admin_openids,
            code_roots=code_roots,
            code_search_public=_env_bool("QQBOT_CODE_SEARCH_PUBLIC", True),
            source_check_enabled=_env_bool("QQBOT_SOURCE_CHECK", True),
            source_check_timeout=max(3, _env_int("QQBOT_SOURCE_TIMEOUT", 20)),
            source_check_max_mb=max(1, _env_int("QQBOT_SOURCE_MAX_MB", 16)),
            source_check_daily_user=max(0, _env_int("QQBOT_SOURCE_DAILY_USER", 5)),
            source_check_daily_group=max(0, _env_int("QQBOT_SOURCE_DAILY_GROUP", 20)),
            source_check_cooldown=max(0, _env_int("QQBOT_SOURCE_COOLDOWN", 60)),
            followup_ttl=max(60, _env_int("QQBOT_FOLLOWUP_TTL", 600)),
            embed_enabled=_env_bool("QQBOT_EMBED_ENABLED", False),
            embed_base_url=_env("QQBOT_EMBED_BASE_URL"),
            embed_model=_env("QQBOT_EMBED_MODEL", "bge-small-zh-v1.5"),
            embed_api_key=_env("QQBOT_EMBED_KEY"),
            embed_timeout=_env_int("QQBOT_EMBED_TIMEOUT", 30),
            embed_weight=_env_float("QQBOT_EMBED_WEIGHT", 0.7),
            embed_top=_env_int("QQBOT_EMBED_TOP", 20),
            max_images=max(1, _env_int("QQBOT_MAX_IMAGES", 8)),
            attach_chars=_env_int("QQBOT_ATTACH_CHARS", 6000),
            image_reply=_env("QQBOT_IMAGE_REPLY", "always").lower(),
            image_min_chars=_env_int("QQBOT_IMAGE_MIN_CHARS", 350),
            card_font=_env("QQBOT_CARD_FONT", "/usr/share/fonts/truetype/wqy/wqy-microhei.ttc"),
            card_mono=_env("QQBOT_CARD_MONO", "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf"),
            card_icon=_env(
                "QQBOT_CARD_ICON", str(REPO_ROOT / "client" / "apps" / "web" / "public" / "icon.png")
            ),
            asr_url=_env("QQBOT_ASR_URL"),
            asr_key=_env("QQBOT_ASR_KEY"),
            asr_model=_env("QQBOT_ASR_MODEL", "whisper-1"),
            asr_timeout=_env_int("QQBOT_ASR_TIMEOUT", 60),
            issue_enabled=_env_bool("QQBOT_ISSUE_ENABLED", False),
            issue_repo=_env("QQBOT_ISSUE_REPO", "upchr/meow"),
            issue_token=_env("QQBOT_ISSUE_TOKEN"),
            issue_label=_env("QQBOT_ISSUE_LABEL", "qqbot"),
            issue_daily=_env_int("QQBOT_ISSUE_DAILY", 5),
            issue_min_chars=_env_int("QQBOT_ISSUE_MIN_CHARS", 4),
            site_base=_env("QQBOT_SITE_BASE", "https://upchr.github.io/meow/"),
            group_allowlist=frozenset(groups),
            group_no=_env("QQBOT_GROUP_NO", "93217947"),
            version=read_version(),
            top_k=_env_int("QQBOT_TOP_K", 4),
            min_score=_env_float("QQBOT_MIN_SCORE", 8.0),
            daily_group_limit=_env_int("QQBOT_DAILY_GROUP", 300),
            daily_user_limit=_env_int("QQBOT_DAILY_USER", 30),
            max_turns=_env_int("QQBOT_MAX_TURNS", 50),
            session_ttl=max(600, _env_int("QQBOT_SESSION_TTL", 86400)),
            max_chars=_env_int("QQBOT_MAX_CHARS", 1200),
            segment_len=_env_int("QQBOT_SEGMENT_LEN", 700),
            max_segments=_env_int("QQBOT_MAX_SEGMENTS", 3),
            group_rate=_env_float("QQBOT_GROUP_RATE", 1.0),
            group_burst=_env_float("QQBOT_GROUP_BURST", 3.0),
            user_rate=_env_float("QQBOT_USER_RATE", 0.34),
            user_burst=_env_float("QQBOT_USER_BURST", 2.0),
            log_path=log_path,
            log_question=_env_bool("QQBOT_LOG_QUESTION", False),
            watchdog_stale=_env_float("QQBOT_WATCHDOG_STALE", 90.0),
            watchdog_grace=_env_float("QQBOT_WATCHDOG_GRACE", 120.0),
            view_host=_env("QQBOT_VIEW_HOST", "127.0.0.1"),
            view_port=_env_int("QQBOT_VIEW_PORT", 8088),
            view_token=_env("QQBOT_VIEW_TOKEN"),
            notify_enabled=_env_bool("QQBOT_NOTIFY_ENABLED", False),
            notify_repo=_env("QQBOT_NOTIFY_REPO", "upchr/meow"),
            notify_groups=frozenset(notify_groups),
            notify_baseline=_env("QQBOT_NOTIFY_BASELINE", "1.5.5").lstrip("vV"),
            notify_poll=max(60, _env_int("QQBOT_NOTIFY_POLL", 300)),
            notify_at_all=_env_bool("QQBOT_NOTIFY_AT_ALL", True),
            notify_links=_env_bool("QQBOT_NOTIFY_LINKS", False),
            notify_quiet=_env("QQBOT_NOTIFY_QUIET"),
            notify_state=notify_state,
            state_dir=state_dir,
            faq_root=Path(_env("QQBOT_FAQ_ROOT") or (state_dir / "faq")),
            rewrite_enabled=_env_bool("QQBOT_REWRITE_ENABLED", True),
            recent_ttl=_env_int("QQBOT_RECENT_TTL", 172800),
            recent_max=_env_int("QQBOT_RECENT_MAX", 8000),
            auto_answer=_env("QQBOT_AUTO_ANSWER", "off").lower(),
            auto_groups=frozenset(auto_groups),
            auto_delay=_env_int("QQBOT_AUTO_DELAY", 90),
            auto_admin_delay=_env_int("QQBOT_AUTO_ADMIN_DELAY", 180),
            auto_admin_takeover=_env_bool("QQBOT_AUTO_ADMIN_TAKEOVER", True),
            auto_skip_admins=_env_bool("QQBOT_AUTO_SKIP_ADMINS", True),
            auto_min_score=_env_float("QQBOT_AUTO_MIN_SCORE", 12.0),
            auto_min_docs=_env_int("QQBOT_AUTO_MIN_DOCS", 2),
            auto_max_chars=_env_int("QQBOT_AUTO_MAX_CHARS", 600),
            auto_user_cooldown=_env_int("QQBOT_AUTO_USER_COOLDOWN", 600),
            auto_group_gap=_env_int("QQBOT_AUTO_GROUP_GAP", 180),
            auto_daily_group=_env_int("QQBOT_AUTO_DAILY_GROUP", 10),
            auto_daily_user=_env_int("QQBOT_AUTO_DAILY_USER", 2),
            auto_per_minute=_env_int("QQBOT_AUTO_PER_MINUTE", 1),
            auto_quiet=_env("QQBOT_AUTO_QUIET"),
            # 入群欢迎：不自己欢迎，蹭 Q群管家 的欢迎消息被动回一句（默认关）
            welcome_reply=_env("QQBOT_WELCOME_REPLY", "off").lower(),
            welcome_bot=_env(
                "QQBOT_WELCOME_BOT", "B13DB866C00B9114BFD63E0725E6E0DE"
            ),
            welcome_text=_env("QQBOT_WELCOME_TEXT", DEFAULT_WELCOME_TEXT),
            welcome_daily_group=_env_int("QQBOT_WELCOME_DAILY", 20),
            welcome_gap=_env_int("QQBOT_WELCOME_GAP", 30),
            case_ttl_days=max(1, _env_int("QQBOT_CASE_TTL_DAYS", 30)),
            group_memory_ttl_days=max(1, _env_int("QQBOT_GROUP_MEMORY_TTL_DAYS", 30)),
            topic_window=max(300, _env_int("QQBOT_TOPIC_WINDOW", 1800)),
            human_delay_max=max(0.0, _env_float("QQBOT_HUMAN_DELAY_MAX", 1.5)),
            ack_delay_sec=max(0.0, _env_float("QQBOT_ACK_DELAY", 15.0)),
            web_fetch_timeout=max(3, _env_int("QQBOT_WEB_FETCH_TIMEOUT", 12)),
            web_fetch_max_bytes=max(4096, _env_int("QQBOT_WEB_FETCH_MAX_BYTES", 1024 * 1024)),
            search_base_url=_env("MEOW_SEARCH_URL").strip(),
            search_timeout=max(3, _env_int("MEOW_SEARCH_TIMEOUT", 10)),
            sandbox_probe_url=_env("MEOW_SANDBOX_PROBE_URL").strip(),
            sandbox_probe_token=_env("MEOW_SANDBOX_PROBE_TOKEN").strip(),
            sandbox_probe_timeout=max(15, _env_int("MEOW_SANDBOX_PROBE_TIMEOUT", 85)),
            code_release_dir=Path(_env("QQBOT_CODE_RELEASE_DIR") or "/code/meow-release"),
            code_release_repo=_env("QQBOT_CODE_RELEASE_REPO", "upchr/meow"),
            agent_max_calls=max(4, _env_int("QQBOT_AGENT_MAX_CALLS", 24)),
            agent_timeout_sec=max(15, _env_int("QQBOT_AGENT_TIMEOUT", 120)),
            history_keep=max(4, _env_int("QQBOT_HISTORY_KEEP", 40)),
            history_summary_msgs=max(0, _env_int("QQBOT_HISTORY_SUMMARY_MSGS", 40)),
            history_summary_chars=max(80, _env_int("QQBOT_HISTORY_SUMMARY_CHARS", 240)),
            context_budget_chars=max(20000, _env_int("QQBOT_CONTEXT_BUDGET_CHARS", 120000)),
            group_context_limit=max(20, _env_int("QQBOT_GROUP_CONTEXT_LIMIT", 120)),
            group_context_window=max(30, _env_int("QQBOT_GROUP_CONTEXT_WINDOW", 1440)),
            auto_gate_per_minute=max(0, _env_int("QQBOT_AUTO_GATE_PER_MINUTE", 6)),
        )
