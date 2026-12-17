"""控制台页面：概览 / 问答 / 自动答 / 群发 / 未命中 / 反馈 / 日志 / 设置 / 系统。

为什么不用前端框架：
  * 控制台跑在 ARM 容器里，离线、无构建链；引入 Vue/React 需要 node 构建与大包体；
  * 页面结构是「读多写少 + 一张动态表单」，用原生 HTML/CSS + 少量 JS 足够；
  * 统一在这里维护一套组件样式（panel/toolbar/field/segmented/switch），
    新页面只拼类名，不各写一套内联样式。
"""

from __future__ import annotations

import html
import time
from pathlib import Path
from urllib.parse import quote, urlencode

GROUP_NAMES = {
    "6EC14988548B02EC15D9DE35E4854326": "hhh（测试）",
    "51FF2158CCB953371CD4CB74CB20B79D": "猫窝MeowTV交流群",
}

QBOT_GUANJIA = "B13DB866C00B9114BFD63E0725E6E0DE"

STATUS_LABEL = {
    "agent": ("查文档回答", "ok"),
    "agent_ask": ("Agent 追问", "blue"),
    "llm": ("直接回答", "blue"),
    "cache": ("命中缓存", "muted"),
    "fixed": ("固定回答", "muted"),
    "intent": ("文档直答", "ok"),
    "no_hit": ("文档没找到", "warn"),
    "source_check": ("源兼容检查", "blue"),
    "source_need_url": ("等源地址", "muted"),
    "source_rate": ("查源限流", "warn"),
    "source_off": ("源检查关闭", "muted"),
    "fallback": ("模型不可用", "warn"),
    "quota": ("配额上限", "err"),
    "blocked": ("拒答", "err"),
    "empty": ("空问题", "muted"),
    "auto": ("自动答疑", "blue"),
    "welcome": ("入群欢迎", "blue"),
    "command": ("群内配置", "muted"),
    "help": ("帮助模板", "muted"),
}

AUTO_ACTION_LABEL = {
    "candidate": ("候选", "blue"),
    "sent": ("已发", "ok"),
    "shadow": ("影子会答", "warn"),
    "cancelled": ("取消", "muted"),
    "skipped": ("跳过", "muted"),
    "blocked": ("限额拦截", "err"),
    "filtered": ("不像问题", "muted"),
    "welcome_sent": ("欢迎回复", "ok"),
    "welcome_shadow": ("欢迎影子", "warn"),
    "welcome_failed": ("欢迎失败", "err"),
}

AUTO_REASON_LABEL = {
    "question": "普通提问",
    "admin_mentioned": "@了管理员",
    "admin_replied": "管理员已回",
    "someone_replied": "有人接话",
    "solved": "提问者说解决了",
    "bot_mentioned": "又 @ 了 bot",
    "low_confidence": "置信度不够",
    "hedged": "回答不确定",
    "daily_group": "群日限",
    "daily_user": "用户日限",
    "user_cooldown": "用户冷却",
    "group_gap": "群间隔",
    "global_rate": "全局每分钟",
    "quiet_hours": "夜间静默",
    "no_topic": "没提产品/故障词",
    "no_question": "没有疑问信号",
    "image_buffered": "图片先缓存",
    "image_cached": "图片已缓存",
    "send_failed": "发送失败",
    "error": "生成失败",
    "would_answer": "影子判定会答",
    "would_send": "影子会发",
    "sent": "已发送",
}

DELIVERY_LABEL = {
    "image": "图片",
    "text": "文本",
    "text_fallback": "文本（图失败）",
    "failed": "发送失败",
}

MODE_LABEL = {"off": "关闭", "shadow": "影子", "on": "开启"}

ISSUE_LABEL = {
    "empty": "空回答",
    "degraded": "降级路径",
    "hedged": "回答犹豫",
    "invalid_citation": "引用无效",
    "unverified_citation": "引用未验证",
    "faq_guard_fallback": "手册守门回退",
    "image_answer": "看图回答",
    "off_topic": "疑似跑题",
}

JUDGE_STATUS_LABEL = {
    "pending": "待复核",
    "done": "已复核",
    "failed": "复核失败",
}

MEM_KIND_LABEL = {
    "fact": "群事实",
    "faq": "FAQ 摘要",
    "config": "配置备注",
    "user": "群友备注",
    "user_note": "个人偏好",
    "note": "备注",
}

MEM_VIEW_LABEL = {
    "active": "生效中",
    "expired": "已过期",
    "deleted": "回收站",
    "superseded": "已被覆盖",
    "all": "全部",
}

TABS = [
    ("overview", "概览"),
    ("qa", "问答"),
    ("auto", "自动答"),
    ("announce", "群发"),
    ("members", "群成员"),
    ("miss", "未命中"),
    ("faq", "FAQ"),
    ("feedback", "反馈"),
    ("insights", "智能运营"),
    ("log", "日志"),
    ("settings", "设置"),
    ("system", "系统"),
]

TITLES = {
    "overview": ("概览", "今天的运行状态、最近问答与需要处理的事。"),
    "qa": ("问答", "每一次 @ 触发：谁问了什么、机器人做了什么、发的是图还是文本。"),
    "auto": ("自动答疑", "非 @ 提问的候选、判定与实答；点任意一行看回答全文。"),
    "announce": ("群发", "主动消息与定时群发；@全体每天每群 1 次。"),
    "members": ("群成员", "本地名册：openid 尾巴、备注名与最近发言；QQ 群接口不返回昵称。"),
    "miss": ("未命中", "文档没答上的问题。7 天内同问去重，可一键搜回问答记录。"),
    "faq": ("FAQ", "人工确认过的问答，写成 Markdown 直接进检索；可导出回仓库。"),
    "feedback": ("反馈", "引用回复发「赞/踩」的记录；点一行回到那次问答。"),
    "insights": ("智能运营", "评测看板、群记忆、FAQ 草稿审核、健康巡检与周报。"),
    "log": ("日志", "今日事件流水与进程日志尾部。"),
    "settings": ("设置", "全局默认 → 每群覆盖，保存立即生效，无需重启。"),
    "system": ("系统", "只读的运行配置与环境信息。"),
}


def _ts(value: float) -> str:
    try:
        return time.strftime("%m-%d %H:%M:%S", time.localtime(float(value)))
    except Exception:
        return "-"


def _uptime(sec: int) -> str:
    h, rem = divmod(max(0, sec), 3600)
    m, s = divmod(rem, 60)
    return f"{h}h {m}m {s}s"


def _group_name(openid: str) -> str:
    return GROUP_NAMES.get(openid or "", (openid or "")[-6:] or "-")


def _user_tag(openid: str) -> str:
    return (openid or "")[-6:] or "-"


def _member_tag(status, group: str, openid: str) -> str:
    """控制台显示：有本地备注名就用「备注（尾号）」，没有就只显示尾号。"""
    tail = _user_tag(openid)
    members = getattr(status, "members", None) if status is not None else None
    if members is None or not group or not openid:
        return tail
    try:
        item = members.get(group, openid)
    except Exception:
        item = None
    alias = (item or {}).get("alias") or ""
    return f"{alias}（{tail}）" if alias else tail


def _badge(status: str) -> str:
    label, tone = STATUS_LABEL.get(status or "", (status or "-", "muted"))
    return f'<span class="badge {tone}">{html.escape(label)}</span>'


def _auto_badge(action: str) -> str:
    label, tone = AUTO_ACTION_LABEL.get(action or "", (action or "-", "muted"))
    return f'<span class="badge {tone}">{html.escape(str(label))}</span>'


def _delivery(value: str) -> str:
    return DELIVERY_LABEL.get(value or "", value or "-")


def _q(text: str, limit: int = 180) -> str:
    clean = " ".join((text or "").split())
    return html.escape(clean[:limit] + ("…" if len(clean) > limit else ""))


def _pill(text: str, tone: str = "") -> str:
    return f'<span class="pill {tone}">{html.escape(str(text))}</span>'


def _link(tab: str, **params) -> str:
    query = {"tab": tab, **{k: v for k, v in params.items() if v not in (None, "")}}
    return "/?" + urlencode(query)


CSS = r"""
:root{
  --bg:#0b0f14; --bg2:#0e141b; --panel:#131a22; --panel2:#171f29;
  --line:#212b37; --line2:#2c3846; --ink:#e6edf3; --ink2:#aebbc9;
  --muted:#7d8fa3; --accent:#2dd4bf; --accent-dim:#0f2f2c; --accent-ink:#04211d;
  --ok:#3fb950; --warn:#d9a53a; --err:#f85149; --blue:#58a6ff; --purple:#a371f7;
  --r:12px; --r-sm:8px; --shadow:0 1px 0 rgba(255,255,255,.03) inset,0 8px 24px rgba(0,0,0,.25);
}
*{box-sizing:border-box}
html{min-height:100%;background:var(--bg)}
body{margin:0;min-height:100vh;background:radial-gradient(1200px 600px at 80% -10%,#12202a 0,transparent 60%),var(--bg);
  background-attachment:fixed;
  color:var(--ink);font:14px/1.6 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC","Microsoft YaHei",sans-serif;
  -webkit-font-smoothing:antialiased}
a{color:var(--accent);text-decoration:none}
a:hover{text-decoration:underline}
code,.mono{font-family:ui-monospace,SFMono-Regular,Menlo,Consolas,monospace;font-size:12px}
.muted{color:var(--muted)}
.err{color:var(--err)}
.ok{color:var(--ok)}
.warn{color:var(--warn)}

/* 布局：左侧导航 + 主区 */
.app{display:grid;grid-template-columns:216px minmax(0,1fr);min-height:100vh}
.side{position:sticky;top:0;height:100vh;display:flex;flex-direction:column;gap:18px;
  padding:20px 14px;background:linear-gradient(180deg,#0f151c,#0c1117);border-right:1px solid var(--line)}
.brand{display:flex;align-items:center;gap:10px;padding:4px 8px 14px;border-bottom:1px solid var(--line)}
.brand .logo{width:26px;height:26px;border-radius:8px;background:linear-gradient(135deg,#2dd4bf,#3b82f6);
  display:grid;place-items:center;color:#04120f;font-weight:800;font-size:14px}
.brand b{font-size:15px;letter-spacing:.2px}
.brand small{display:block;color:var(--muted);font-size:11px;font-weight:400}
.sidenav{display:flex;flex-direction:column;gap:2px}
.sidenav a{display:flex;align-items:center;justify-content:space-between;gap:8px;padding:9px 10px;
  border-radius:9px;color:var(--ink2);font-size:13px}
.sidenav a:hover{background:#151d26;color:var(--ink);text-decoration:none}
.sidenav a.active{background:var(--accent-dim);color:var(--accent);font-weight:600}
.sidenav a .dot{width:5px;height:5px;border-radius:3px;background:currentColor;opacity:0}
.sidenav a.active .dot{opacity:1}
.sidefoot{margin-top:auto;display:flex;flex-direction:column;gap:8px;padding:10px 8px 0;border-top:1px solid var(--line);
  font-size:11px;color:var(--muted)}
.sidefoot>span{padding-left:9px}
.sidefoot form .btn{width:100%;box-sizing:border-box;justify-content:flex-start;padding-left:8px}
.gwrow{display:flex;align-items:center;gap:8px;padding-left:8px;width:100%;box-sizing:border-box}
.gwrow .pill{flex:1;min-width:0}
.gw-switch{flex:0 0 auto;width:30px;height:17px;padding:0;border-radius:999px;border:1px solid var(--line2);
  background:#1b2530;position:relative;cursor:pointer;transition:background .15s,border-color .15s}
.gw-switch span{position:absolute;top:2px;left:2px;width:11px;height:11px;border-radius:50%;
  background:var(--muted);transition:left .15s,background .15s}
.gw-switch.on{background:#143a2a;border-color:#1f4d2b}
.gw-switch.on span{left:15px;background:var(--ok)}
.gw-switch:disabled{opacity:.5;cursor:not-allowed}
.main{min-width:0;width:100%;min-height:100vh;padding:22px 30px 64px;max-width:1680px}

/* 页头 */
.page-head{display:flex;align-items:flex-end;gap:16px;margin-bottom:18px}
.page-head h1{font-size:20px;margin:0 0 4px;letter-spacing:.2px}
.page-head p{margin:0;color:var(--muted);font-size:12.5px}
.page-head .actions{margin-left:auto;display:flex;gap:8px;align-items:center}

/* 通用件 */
.btn{display:inline-flex;align-items:center;gap:6px;background:#161f29;border:1px solid var(--line2);
  color:var(--ink2);border-radius:9px;padding:6px 12px;font-size:13px;cursor:pointer;line-height:1.4}
.btn:hover{color:var(--ink);border-color:#3a4b5f;text-decoration:none}
.btn.primary{background:var(--accent);border-color:var(--accent);color:var(--accent-ink);font-weight:700}
.btn.primary:hover{filter:brightness(1.06);color:var(--accent-ink)}
.btn.ghost{background:transparent}
.btn.danger{color:#ffb4b0;border-color:#5a2525}
.btn:disabled{opacity:.5;cursor:not-allowed}
.btn.sm{padding:3px 8px;font-size:12px;border-radius:7px}
.pill{display:inline-flex;align-items:center;gap:5px;padding:2px 9px;border-radius:999px;font-size:11.5px;
  border:1px solid var(--line2);color:var(--ink2);background:#141c25;white-space:nowrap}
.pill.ok{color:var(--ok);border-color:#1f4d2b;background:#0e1d13}
.pill.off{color:var(--err);border-color:#5a2525;background:#1e1010}
.pill.warn{color:var(--warn);border-color:#4d3a10;background:#1d1708}
.pill.err{color:var(--err);border-color:#5a2525;background:#1e1010}
.badge{display:inline-flex;align-items:center;font-size:11px;padding:1px 8px;border-radius:999px;
  border:1px solid var(--line2);color:var(--muted);white-space:nowrap}
.badge.ok{color:var(--ok);border-color:#1f4d2b;background:#0e1d13}
.badge.blue{color:var(--blue);border-color:#1d3a52;background:#0c1822}
.badge.warn{color:var(--warn);border-color:#4d3a10;background:#1d1708}
.badge.err{color:var(--err);border-color:#5a2525;background:#1e1010}
.badge.muted{color:var(--muted)}

.panel{background:linear-gradient(180deg,var(--panel2),var(--panel));border:1px solid var(--line);
  border-radius:var(--r);box-shadow:var(--shadow);padding:16px 18px;margin-bottom:16px}
.panel-head{display:flex;align-items:flex-start;gap:12px;margin-bottom:12px}
.panel-head h2{font-size:14px;margin:0 0 2px}
.panel-head p{margin:0;color:var(--muted);font-size:12px}
.panel-head .panel-actions{margin-left:auto;display:flex;gap:8px;align-items:center}

.kpis{display:grid;grid-template-columns:repeat(auto-fill,minmax(172px,1fr));gap:10px;margin-bottom:16px}
.kpis.k4{grid-template-columns:repeat(4,minmax(0,1fr))}
.kpi{background:linear-gradient(180deg,var(--panel2),var(--panel));border:1px solid var(--line);
  border-radius:var(--r);padding:12px 14px}
.kpi .k{color:var(--muted);font-size:11.5px;letter-spacing:.3px}
.kpi .v{font-size:19px;font-weight:650;margin-top:5px;word-break:break-all}
.kpi .v small{font-size:12px;color:var(--muted);font-weight:400;margin-left:4px}

.toolbar{display:flex;flex-wrap:wrap;gap:8px;align-items:center;background:var(--panel);
  border:1px solid var(--line);border-radius:var(--r);padding:10px 12px;margin-bottom:12px}
.toolbar .grow{flex:1 1 220px;min-width:160px}
.toolbar .count{margin-left:auto;color:var(--muted);font-size:12px;white-space:nowrap}
input:not([type]),input[type=text],input[type=password],input[type=number],input[type=search],input[type=time],input[type=datetime-local],
select,textarea{background:#0a1017;border:1px solid var(--line2);border-radius:8px;color:var(--ink);
  padding:7px 9px;font:13px/1.4 inherit;min-width:0}
input:focus,select:focus,textarea:focus{outline:none;border-color:var(--accent);box-shadow:0 0 0 3px rgba(45,212,191,.12)}
input:-webkit-autofill,input:-webkit-autofill:hover,input:-webkit-autofill:focus{
  -webkit-box-shadow:0 0 0 1000px #0a1017 inset;-webkit-text-fill-color:var(--ink);caret-color:var(--ink)}
input:disabled,select:disabled{opacity:.55;cursor:not-allowed}
.toolbar input,.toolbar select{padding:6px 9px;font-size:12.5px}
.toolbar label{display:inline-flex;align-items:center;gap:6px;color:var(--muted);font-size:12px}

.tags{display:flex;flex-wrap:wrap;gap:6px}
.tag{background:#151d26;border:1px solid var(--line);border-radius:999px;padding:2px 9px;font-size:11.5px;color:#b9c8d7}

table{width:100%;border-collapse:collapse;font-size:13px}
th,td{text-align:left;padding:9px 10px;border-bottom:1px solid var(--line);vertical-align:top}
th{color:var(--muted);font-weight:500;font-size:11.5px;letter-spacing:.2px;position:sticky;top:0;background:var(--panel)}
tbody tr:hover{background:#151d26}
tr.clickable{cursor:pointer}
tr.clickable:hover{background:#18212c}
pre{background:#080d12;border:1px solid var(--line);border-radius:10px;padding:12px;overflow:auto;
  max-height:420px;font-size:12px;line-height:1.55;margin:0}

/* 问答/自动答行 */
.rows{display:flex;flex-direction:column;gap:8px}
.row-card{display:grid;grid-template-columns:auto minmax(0,1fr);gap:12px;background:var(--panel);
  border:1px solid var(--line);border-radius:var(--r);padding:11px 13px;transition:border-color .15s}
.row-card.clickable{cursor:pointer}
.row-card.clickable:hover{border-color:#33465b;background:#151d26}
.row-card.noimg{grid-template-columns:minmax(0,1fr)}
.row-card .thumb{width:58px;height:58px;border-radius:9px;object-fit:cover;border:1px solid var(--line2);background:#0a1017}
.row-card .no-thumb{width:58px;height:58px;border-radius:9px;border:1px dashed var(--line2);display:grid;place-items:center;
  color:#3d4c5c;font-size:11px}
.rmeta{display:flex;flex-wrap:wrap;align-items:center;gap:7px;font-size:11.5px;color:var(--muted)}
.rmeta .when{color:#94a7ba}
.rmeta .grp{color:var(--ink2)}
.rmeta .tail{margin-left:auto;display:flex;gap:6px;align-items:center}
.rq{font-size:13.5px;color:var(--ink);margin:5px 0 3px;line-height:1.5}
.ra{font-size:12.5px;color:#a9b9c9;line-height:1.55;display:-webkit-box;-webkit-line-clamp:2;
  -webkit-box-orient:vertical;overflow:hidden}
.rfoot{display:flex;flex-wrap:wrap;gap:4px 8px;margin-top:6px;font-size:11.5px;color:var(--muted)}
.rfoot span::before{content:"";display:inline-block;width:3px;height:3px;border-radius:2px;background:#3c4c5d;
  margin-right:6px;vertical-align:2px}
.rfoot span:first-child::before{display:none}

.pager{display:flex;gap:8px;align-items:center;justify-content:center;margin:16px 0 8px;color:var(--muted);font-size:12px}
.empty{padding:28px 10px;text-align:center;color:var(--muted);font-size:13px}

/* 设置页 */
.settings{display:flex;flex-direction:column;gap:16px}
.sect{border:1px solid var(--line);border-radius:var(--r);background:var(--panel);overflow:hidden}
.sect>summary{display:flex;align-items:center;gap:10px;padding:12px 16px;cursor:pointer;list-style:none;
  background:#141c25;border-bottom:1px solid transparent}
.sect[open]>summary{border-bottom-color:var(--line)}
.sect>summary::-webkit-details-marker{display:none}
.sect>summary .arrow{color:var(--muted);transition:transform .15s;width:12px}
.sect[open]>summary .arrow{transform:rotate(90deg)}
.sect>summary .sname{font-weight:600;font-size:13px}
.sect>summary .schips{margin-left:auto;display:flex;gap:6px;flex-wrap:wrap}
.fields{display:grid;grid-template-columns:repeat(auto-fill,minmax(232px,1fr));gap:14px 16px;padding:16px}
.fields.cols-1{grid-template-columns:1fr}
.field{display:flex;flex-direction:column;gap:5px;min-width:0}
.field .fhead{display:flex;align-items:center;gap:6px}
.field label,.field .flabel{font-size:12.5px;color:var(--ink2)}
.field .fhint{font-size:11px;color:var(--muted);line-height:1.45}
.field.wide{grid-column:1/-1}
.field .fbody{display:flex;gap:6px;align-items:center;flex-wrap:wrap}
.field .fbody.col{flex-direction:column;align-items:stretch}
.field .fbody>.txt{flex:1 1 120px;min-width:0}
.field .fbody.col>.txt{flex:0 0 auto;width:100%}
.field.is-inherited .fbody{opacity:.72}
.ovr{font-size:10.5px;color:var(--muted);border:1px solid var(--line2);background:transparent;border-radius:999px;
  padding:0 7px;line-height:16px;cursor:pointer}
.ovr:hover{color:var(--ink)}
.field.on .ovr{color:var(--accent-ink);background:var(--accent);border-color:var(--accent);font-weight:700}

/* 分段控件 */
.seg{display:inline-flex;background:#0a1017;border:1px solid var(--line2);border-radius:9px;padding:2px;gap:2px}
.seg button{border:0;background:transparent;color:var(--muted);font-size:12.5px;padding:4px 11px;border-radius:7px;cursor:pointer}
.seg button:hover{color:var(--ink)}
.seg button.active{background:#1e2a37;color:var(--ink);font-weight:600}
.seg button:disabled{cursor:not-allowed}

/* 开关 */
.switch{position:relative;display:inline-flex;align-items:center;gap:8px;cursor:pointer;font-size:12.5px;color:var(--ink2)}
.switch input{position:absolute;opacity:0;width:0;height:0}
.switch .track{width:36px;height:20px;border-radius:999px;background:#2a3543;transition:background .15s;flex:none}
.switch .track::after{content:"";display:block;width:16px;height:16px;border-radius:50%;background:#8fa1b5;
  margin:2px;transition:transform .15s,background .15s}
.switch input:checked+.track{background:var(--accent-dim)}
.switch input:checked+.track::after{transform:translateX(16px);background:var(--accent)}
.switch input:disabled+.track{opacity:.5}
.switch input:disabled~.sw-label{color:var(--muted)}

/* 群选择（白名单） */
.chips{display:flex;flex-wrap:wrap;gap:6px}
.chip{display:inline-flex;align-items:center;gap:6px;border:1px solid var(--line2);border-radius:999px;
  padding:3px 10px;font-size:12px;color:var(--ink2);cursor:pointer;background:#0f161d}
.chip input{accent-color:var(--accent);margin:0}
.chip.checked{border-color:var(--accent);color:var(--accent);background:var(--accent-dim)}

/* 群徽章/群主 */
.copy{font-size:11px;color:var(--muted);cursor:pointer;border:1px solid var(--line2);background:transparent;
  border-radius:6px;padding:0 6px;line-height:18px}
.copy:hover{color:var(--ink)}

/* 主从：本群覆盖 */
.md{display:grid;grid-template-columns:236px minmax(0,1fr);gap:14px}
.glist{display:flex;flex-direction:column;gap:6px;align-self:start;flex:0 0 auto}
.gitem{flex:0 0 auto;text-align:left;border:1px solid var(--line);background:#111820;border-radius:10px;padding:9px 11px;
  cursor:pointer;color:var(--ink2);display:flex;flex-direction:column;gap:4px}
.gitem:hover{border-color:#33465b}
.gitem.active{border-color:var(--accent);background:#0f2320}
.gitem .gname{font-size:13px;color:var(--ink);font-weight:600}
.gitem.active .gname{color:var(--accent)}
.gitem .gmeta{display:flex;gap:6px;flex-wrap:wrap;font-size:11px;color:var(--muted)}
.gdetail{border:1px solid var(--line);border-radius:var(--r);background:#111820;min-width:0;display:flex;flex-direction:column}
.gdetail .ghead{display:flex;align-items:flex-start;gap:12px;padding:14px 16px;border-bottom:1px solid var(--line)}
.gdetail .ghead h3{margin:0 0 3px;font-size:14px}
.gdetail .ghead .oid{font-size:11.5px;color:var(--muted);word-break:break-all}
.gdetail .ghead .gactions{margin-left:auto;display:flex;gap:6px;flex-wrap:wrap;justify-content:flex-end}
.gbody{padding:14px 16px}
.ownerbox{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-bottom:12px;padding-bottom:12px;border-bottom:1px dashed var(--line)}
.ownerbox .olabel{font-size:12px;color:var(--muted)}
.gfoot{display:flex;gap:8px;align-items:center;flex-wrap:wrap;margin-top:auto;padding:12px 16px;
  border-top:1px solid var(--line);background:#0e151c;border-radius:0 0 var(--r) var(--r)}
.msg{font-size:12px;color:var(--muted)}
.wl-note{font-size:11.5px;color:var(--muted);margin:0 0 10px}

/* 抽屉 */
.mask{position:fixed;inset:0;background:rgba(3,7,11,.62);backdrop-filter:blur(2px);display:none;z-index:60}
.cmdk{position:fixed;inset:0;background:rgba(3,7,11,.6);backdrop-filter:blur(3px);display:none;z-index:95;padding:10vh 16px}
.cmdk.open{display:block}
.cmdk-box{width:min(760px,100%);margin:0 auto;background:var(--panel);border:1px solid var(--line2);
  border-radius:14px;box-shadow:0 24px 80px rgba(0,0,0,.55);overflow:hidden}
.cmdk-box input{width:100%;border:0;border-bottom:1px solid var(--line);border-radius:0;padding:14px 16px;font-size:14px;background:#0b1219}
.cmdk-body{max-height:60vh;overflow:auto;padding:8px 10px 12px}
.cmdk-group{margin:8px 0 2px;color:var(--muted);font-size:11px;letter-spacing:.4px}
.cmdk-item{display:block;padding:7px 8px;border-radius:8px;color:var(--ink2);font-size:12.5px;cursor:pointer;
  overflow:hidden;text-overflow:ellipsis;white-space:nowrap}
.cmdk-item:hover{background:#16212c;color:var(--ink)}
.cmdk-item b{color:var(--accent);font-weight:500}
.mask.open{display:block}
.drawer{position:absolute;right:0;top:0;bottom:0;width:min(680px,100%);background:var(--bg2);
  border-left:1px solid var(--line2);display:flex;flex-direction:column;box-shadow:-24px 0 60px rgba(0,0,0,.45)}
.drawer-head{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:14px 18px;
  border-bottom:1px solid var(--line)}
.drawer-head b{font-size:14px}
.drawer-body{overflow:auto;padding:16px 18px 40px}
.drawer-body h4{font-size:12px;color:var(--muted);letter-spacing:.4px;margin:18px 0 7px;font-weight:600}
.drawer-body h4:first-child{margin-top:0}
.dmeta{display:flex;flex-wrap:wrap;gap:6px;align-items:center;color:var(--muted);font-size:12px}
.dtext{white-space:pre-wrap;background:#080d12;border:1px solid var(--line);border-radius:10px;padding:11px;
  font-size:13px;line-height:1.65;margin:0}
.dimg{max-width:100%;border-radius:10px;border:1px solid var(--line2);margin:10px 0}
.kv{display:grid;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:6px 14px}
.kv.wide{grid-template-columns:repeat(auto-fill,minmax(320px,1fr))}
.kv.stack{grid-template-columns:1fr}
details.adv{margin-top:6px}
details.adv>summary{cursor:pointer;color:var(--muted);font-size:11.5px;padding:2px 0}
details.adv input{margin-top:6px;width:100%}
.kv div{display:flex;justify-content:space-between;gap:10px;border-bottom:1px dashed #1d2732;padding:5px 0;font-size:12.5px}
.kv span{color:var(--muted);white-space:nowrap}
.kv b{font-weight:500;text-align:right;word-break:break-all}
details.raw{margin-top:14px;color:var(--muted);font-size:12px}
details.raw summary{cursor:pointer}

/* 群发表单 */
.an-form{display:flex;flex-direction:column;gap:12px}
.an-form .frow{display:flex;gap:10px;flex-wrap:wrap;align-items:center}
.an-form .frow>label{display:inline-flex;gap:6px;align-items:center;color:var(--ink2);font-size:12.5px}
.an-form textarea{width:100%;resize:vertical;font:13px/1.6 inherit}
.an-form .preview{margin-top:4px}
.chks{display:flex;gap:8px;flex-wrap:wrap}
.chk{display:inline-flex;align-items:center;gap:6px;border:1px solid var(--line2);border-radius:999px;
  padding:3px 10px;font-size:12px;color:var(--ink2);cursor:pointer}
.chk input{accent-color:var(--accent);margin:0}
.mdd{position:relative;min-width:260px;max-width:100%}
.msel{display:flex;flex-wrap:wrap;align-items:center;gap:4px;box-sizing:border-box;min-height:32px;
  max-height:84px;overflow-y:auto;padding:3px 6px;background:#0b1219;border:1px solid var(--line2);
  border-radius:8px;cursor:pointer}
.msel-tags{display:flex;flex-wrap:wrap;align-items:center;gap:4px;min-width:0}
.msel-tag{display:inline-flex;align-items:center;gap:3px;padding:1px 5px 1px 6px;border-radius:6px;
  background:var(--accent-dim);color:var(--accent);font-size:12px;line-height:1.5}
.msel-tag b{cursor:pointer;font-weight:400;opacity:.75;padding:0 1px}
.msel-tag b:hover{opacity:1}
.msel-menu{position:absolute;z-index:80;top:calc(100% + 4px);left:0;min-width:320px;max-width:min(560px,90vw);
  max-height:min(52vh,360px);overflow:auto;padding:8px;background:var(--panel2);
  border:1px solid var(--line2);border-radius:10px;box-shadow:0 18px 50px rgba(0,0,0,.5)}
.msel-glabel{padding:7px 8px 4px;color:var(--muted);font-size:11px;letter-spacing:.3px;
  border-top:1px solid var(--line);margin-top:4px}
[data-member-group]:first-child .msel-glabel{border-top:0;margin-top:0}
.msel-opt{display:block;width:100%;text-align:left;border:0;background:none;color:var(--ink2);
  padding:6px 8px;border-radius:6px;cursor:pointer;font:inherit;font-size:12.5px}
.msel-opt:hover{background:#16212c;color:var(--ink)}
.msel-opt.selected{color:var(--accent);background:var(--accent-dim)}
.msel-opt.selected::before{content:'✓ '}

/* 趋势 / 漏斗 / 待办 */
.trend{display:flex;align-items:flex-end;gap:3px;height:90px;padding:8px 2px 0}
.trend .bar{flex:1;min-width:3px;background:linear-gradient(180deg,#2dd4bf,#1b7f76);border-radius:3px 3px 0 0;
  position:relative;opacity:.9;display:block;text-decoration:none}
.trend .bar span{position:absolute;bottom:-18px;left:50%;transform:translateX(-50%);font-size:10px;color:var(--muted);white-space:nowrap}
.trend .bar:hover{filter:brightness(1.25)}
.trend-wrap{padding-bottom:20px;overflow-x:auto}
.trend-empty{margin:18px 0 6px;color:var(--muted);font-size:12.5px;text-align:center}
.spark{display:flex;align-items:flex-end;gap:6px;height:56px}
.spark .bar{flex:1;background:#1f6f68;border-radius:3px 3px 0 0}
.spark .bar.b{background:#77452a}
.funnel{display:flex;gap:8px;flex-wrap:wrap}
.funnel .step{flex:1;min-width:110px;border:1px solid var(--line);border-radius:10px;padding:8px 10px;background:var(--panel2)}
.funnel .step b{display:block;font-size:18px}
.funnel .step small{color:var(--muted);font-size:11px}
.todo{display:flex;flex-direction:column;gap:6px}
.todo .row{display:flex;align-items:center;gap:8px;padding:6px 0;border-bottom:1px dashed var(--line)}
.todo .row:last-child{border:0}
.todo .row b{margin-left:auto}
.todo.setup .row b{margin-left:0}
.todo.setup .row span{flex:1;min-width:0}
table.compact td,table.compact th{padding:5px 8px;font-size:12px}
.row-actions{display:flex;gap:6px;flex-wrap:wrap}
.llm-card{border:1px solid var(--line2);border-radius:10px;padding:10px;background:var(--panel2);margin-bottom:10px}
.llm-card .lh{display:flex;gap:8px;align-items:center;margin-bottom:8px}
.llm-card .lh input{flex:1}
.llm-model{display:grid;grid-template-columns:1fr 110px 64px 32px;gap:6px;align-items:center;margin:4px 0}
.llm-model .btn{padding:2px 6px}
.llm-tools{display:flex;gap:8px;flex-wrap:wrap;margin-top:8px}
.danger-text{color:#ffb4b0}
.mono-wrap{word-break:break-all}

@media (max-width:1100px){
  .kpis.k4{grid-template-columns:repeat(2,minmax(0,1fr))}
}
@media (max-width:1000px){
  .md{grid-template-columns:1fr}
  .glist{flex-direction:row;overflow-x:auto;padding-bottom:2px}
  .gitem{min-width:170px}
}
@media (max-width:820px){
  .app{grid-template-columns:1fr}  .side{position:static;height:auto;flex-direction:column;gap:10px;padding:12px 14px;border-right:0;border-bottom:1px solid var(--line)}
  .brand{padding-bottom:10px}
  .sidenav{flex-direction:row;overflow-x:auto;gap:4px;padding-bottom:2px}
  .sidenav a{white-space:nowrap;padding:7px 10px}
  .sidefoot{display:none}
  .main{padding:16px 14px 48px}
  .page-head{flex-wrap:wrap}
  .page-head .actions{margin-left:0}
  .toolbar{flex-wrap:wrap}
  table{display:block;white-space:normal}
  table thead{display:none}
  table tbody tr{display:block;border:1px solid var(--line);border-radius:10px;padding:8px 10px;margin-bottom:8px;background:#111820}
  table tbody td{display:flex;justify-content:space-between;align-items:flex-start;gap:14px;border:0;padding:3px 0;white-space:normal}
  table tbody td::before{content:attr(data-label);color:var(--muted);font-size:11px;flex:0 0 auto;padding-top:1px}
  table tbody td:empty{display:none}
  .llm-model{grid-template-columns:1fr 90px 56px 30px}
}
"""


PAGE_JS = r"""
const $ = (s) => document.querySelector(s);
const esc = (v) => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));

function drawerOpen(html, title){
  const mask = document.getElementById('mask');
  document.getElementById('drawer-title').textContent = title || '详情';
  document.getElementById('drawer-body').innerHTML = html;
  mask.classList.add('open');
  document.body.style.overflow = 'hidden';
}
function drawerClose(){
  document.getElementById('mask').classList.remove('open');
  document.body.style.overflow = '';
}
document.addEventListener('keydown', e => { if (e.key === 'Escape') drawerClose(); });

function dmeta(items){
  return '<div class="dmeta">' + items.map(x => x).join('<span class="muted">·</span>') + '</div>';
}
function kvHtml(pairs){
  return '<div class="kv">' + pairs.map(([k,v]) => `<div><span>${esc(k)}</span><b>${v}</b></div>`).join('') + '</div>';
}

async function openDetail(id){
  drawerOpen('<p class="muted">加载中…</p>', '问答详情');
  try {
    const r = await fetch('/api/interaction/' + id);
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const d = await r.json();
    const fbItems = (d.feedback && d.feedback.items) || [];
    const fb = fbItems.length
      ? fbItems.map(v => `${v.vote === 'up' ? '👍' : '👎'} ${esc((v.voter || '').slice(-6))}${v.reason ? '（' + esc(v.reason) + '）' : ''}`).join('、')
      : '无';
    const img = d.card_url ? `<img class="dimg" src="${d.card_url}" alt="回答卡片">` : '';
    const trace = d.note ? (() => { try { return JSON.stringify(JSON.parse(d.note), null, 2); } catch (e) { return d.note; } })() : '';
    const obs = d.meta || {};
    const mi = obs.memory_injection || null;
    const miItems = (mi && Array.isArray(mi.items)) ? mi.items : [];
    const miHtml = mi ? `<h4>记忆注入</h4>
      <div class="muted" style="font-size:12px">约 ${mi.chars || 0} 字 · 记忆 ${esc(JSON.stringify(mi.memory_ids || []))} · 话题 ${esc(JSON.stringify(mi.topic_ids || []))} · 共享 ${esc(JSON.stringify(mi.shared_ids || []))}</div>
      ${miItems.length ? `<details style="margin-top:4px" open><summary>注入明细（${miItems.length} 条）</summary>
        <table class="compact"><tr><th>类型</th><th>作用域</th><th>#</th><th>内容</th><th>来源</th><th>命中原因</th><th>字数</th><th>分数</th></tr>
        ${miItems.map(x => `<tr><td>${esc(x.type || '')}</td><td>${esc(x.scope || '')}</td><td>#${x.id ?? '-'}</td><td>${esc(String(x.content || '').slice(0, 140))}</td><td>${esc(x.source || x.kind || '')}</td><td>${esc(x.reason || '')}</td><td>${x.chars ?? '-'}</td><td>${x.score ?? '-'}</td></tr>`).join('')}
        </table></details>` : '<div class="muted" style="font-size:12px">本轮未注入记忆</div>'}` : '';
    const ctxLine = (obs.context_chars || obs.context_budget_chars) ? `<div class="muted" style="font-size:12px">上下文 ${obs.context_chars || '-'} / ${obs.context_budget_chars || '-'} 字 · 保留历史 ${obs.history_kept ?? '-'} 条 · Agent ${obs.agent_steps ?? '-'} 步</div>` : '';
    const nb = d.neighbors || {};
    const nav = `<div class="row-actions" style="margin:12px 0">
      <button class="btn sm" ${nb.prev?'':'disabled'} onclick="openDetail(${nb.prev || 0})">← 上一条</button>
      <button class="btn sm" ${nb.next?'':'disabled'} onclick="openDetail(${nb.next || 0})">下一条 →</button>
      <button class="btn sm" onclick="copyText(${JSON.stringify(d.answer || '')})">复制回答</button>
      <button class="btn sm" onclick="faqFromInteraction(${id})">收录 FAQ</button>
    </div>`;
    drawerOpen(`
      ${dmeta([esc(d.ts_text), esc(d.group_name), `<span class="badge">${esc(d.status_label)}</span>`, esc(d.delivery_label)])}
      <h4>问题</h4><pre class="dtext">${esc(d.question)}</pre>
      <h4>回答</h4><pre class="dtext">${esc(d.answer || '（未记录）')}</pre>
      ${trace ? `<h4>工具轨迹</h4><pre class="dtext">${esc(trace)}</pre>` : ''}
      ${miHtml}
      ${ctxLine}
      ${img}
      ${nav}
      <h4>指标</h4>
      ${kvHtml([
        ['用户', esc(d.user_tail)],
        ['工具', esc(d.tools || '无')],
        ['命中文档', esc(d.top || '无')],
        ['检索分', d.top_score ? Number(d.top_score).toFixed(1) : '-'],
        ['命中篇数', d.docs || '-'],
        ['耗时', `${((d.total_ms||0)/1000).toFixed(1)}s（模型 ${((d.llm_ms||0)/1000).toFixed(1)}s）`],
        ['回复长度', `${d.reply_len || 0} 字`],
        ['引用', esc(d.quote || '-')],
        ['反馈', fb],
      ])}
      <details class="raw"><summary>原始 JSON</summary><pre>${esc(JSON.stringify(d.raw, null, 2))}</pre></details>
    `, '问答详情');
  } catch (e) {
    drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', '问答详情');
  }
}

async function faqFromInteraction(id){
  try {
    const r = await fetch('/api/interaction/' + id);
    const d = await r.json();
    if (!d.answer) throw new Error('这条没有回答全文');
    const out = await postAction('faq.add', {question:d.question, answer:d.answer, group:d.group});
    toast(out.duplicated ? '已存在，未重复收录' : '已收录到 FAQ，下轮检索生效');
  } catch(e){ toast('收录失败：' + e.message, true); }
}

function toast(text, bad){
  const el = document.getElementById('toast');
  if (!el) return;
  el.textContent = text;
  el.style.color = bad ? 'var(--err)' : 'var(--accent)';
  el.style.borderColor = bad ? '#5a2525' : 'var(--accent)';
  el.classList.add('show');
  clearTimeout(window.__toastTimer);
  window.__toastTimer = setTimeout(() => el.classList.remove('show'), 2600);
}

async function postAction(action, body){
  const r = await fetch('/api/action', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'X-Requested-With': 'meow'},
    body: JSON.stringify(Object.assign({action}, body || {}))
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || ('HTTP ' + r.status));
  return data;
}

async function reviewVote(btn, state){
  btn.disabled = true;
  try {
    await postAction('feedback.review', {
      group: btn.dataset.group, bot_msg_id: btn.dataset.mid,
      voter: btn.dataset.voter, state
    });
    toast(state === 'done' ? '已标记处置' : '已忽略');
    btn.closest('tr').querySelectorAll('button').forEach(b => b.disabled = true);
  } catch(e){ toast('操作失败：' + e.message, true); btn.disabled = false; }
}
window.reviewVote = reviewVote;

async function openAuto(id){
  drawerOpen('<p class="muted">加载中…</p>', '自动答详情');
  try {
    const r = await fetch('/api/auto/' + id);
    if (!r.ok) throw new Error('HTTP ' + r.status);
    const d = await r.json();
    const img = d.card_url ? `<img class="dimg" src="${d.card_url}" alt="回答卡片">` : '';
    const go = d.interaction_id
      ? `<div style="margin-top:14px"><button class="btn" onclick="drawerClose();openDetail(${d.interaction_id})">查看这次问答记录 →</button></div>`
      : '';
    const answer = d.answer
      ? `<pre class="dtext">${esc(d.answer)}</pre>`
      : `<p class="muted">${d.action === 'skipped' || d.action === 'blocked' || d.action === 'cancelled' ? '没有生成回答（被跳过/拦截/取消）。' : '（未记录回答正文）'}</p>`;
    drawerOpen(`
      ${dmeta([esc(d.ts_text), esc(d.group_name), `<span class="badge ${esc(d.tone||'')}">${esc(d.action_label)}</span>`, esc(d.reason_label)])}
      <h4>群友消息</h4><pre class="dtext">${esc(d.question)}</pre>
      <h4>回答</h4>${answer}${img}
      <h4>判定</h4>
      ${kvHtml([
        ['用户', esc(d.user_tail)],
        ['检索分', d.score ? Number(d.score).toFixed(1) : '-'],
        ['命中文档', esc(d.top || '无')],
        ['命中篇数', d.docs || '-'],
        ['延迟', d.delay ? `${d.delay}s` : '-'],
        ['@管理员', d.admin ? '是' : '否'],
        ['发送形态', esc(d.delivery_label || '-')],
      ])}
      ${d.note ? `<h4>备注</h4><pre class="dtext">${esc(d.note)}</pre>` : ''}
      ${go}
    `, '自动答详情');
  } catch (e) {
    drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', '自动答详情');
  }
}

function copyText(text){
  const done = () => { const t = document.getElementById('toast'); if (t) { t.textContent = '已复制'; t.classList.add('show'); setTimeout(()=>t.classList.remove('show'), 1200); } };
  if (navigator.clipboard) navigator.clipboard.writeText(text).then(done, done);
  else done();
}
function copyNode(id){
  const el = document.getElementById(id);
  if (!el) return;
  copyText(el.dataset.value || el.textContent.trim());
}

let cmdkTimer = null;
function cmdkOpen(){
  const box = document.getElementById('cmdk');
  if (!box) return;
  box.classList.add('open');
  const input = document.getElementById('cmdk-input');
  input.value = '';
  document.getElementById('cmdk-body').innerHTML = '<p class="muted">输入至少 1 个字开始搜索。</p>';
  input.focus();
}
function cmdkClose(){
  const box = document.getElementById('cmdk');
  if (box) box.classList.remove('open');
}
function cmdkRun(value){
  clearTimeout(cmdkTimer);
  const q = String(value || '').trim();
  const body = document.getElementById('cmdk-body');
  if (!q) { body.innerHTML = '<p class="muted">输入至少 1 个字开始搜索。</p>'; return; }
  cmdkTimer = setTimeout(async () => {
    try {
      const r = await fetch('/api/search?q=' + encodeURIComponent(q));
      const d = await r.json();
      const blocks = [];
      if ((d.interactions || []).length) {
        blocks.push('<div class="cmdk-group">问答</div>' + d.interactions.map(x =>
          `<div class="cmdk-item" onclick="cmdkClose();openDetail(${Number(x.id)})">${esc(x.question)} <span class="muted">· ${esc(String(x.group || '').slice(-6))}</span></div>`).join(''));
      }
      if ((d.misses || []).length) {
        blocks.push('<div class="cmdk-group">未命中</div>' + d.misses.map(x =>
          `<a class="cmdk-item" href="/?tab=miss">${esc(x.question)} <span class="muted">· ${x.count} 次</span></a>`).join(''));
      }
      if ((d.faq || []).length) {
        blocks.push('<div class="cmdk-group">FAQ</div>' + d.faq.map(x =>
          `<a class="cmdk-item" href="/?tab=faq">${esc(x.title)}</a>`).join(''));
      }
      if ((d.logs || []).length) {
        blocks.push('<div class="cmdk-group">日志</div>' + d.logs.map(x =>
          `<a class="cmdk-item" href="/?tab=log&q=${encodeURIComponent(q)}">${esc(x.line)}</a>`).join(''));
      }
      body.innerHTML = blocks.length ? blocks.join('') : '<p class="muted">没有匹配结果。</p>';
    } catch(e) { body.innerHTML = '<p class="err">搜索失败：' + esc(e.message) + '</p>'; }
  }, 180);
}
document.addEventListener('keydown', (e) => {
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'k') {
    e.preventDefault(); cmdkOpen();
  } else if (e.key === 'Escape') {
    cmdkClose();
  }
});

async function codeReleaseSync(btn){
  if (!confirm('拉取并切换最新 release-v* 代码？只同步发布版，不拉 main；文档索引会重建。')) return;
  btn.disabled = true; btn.textContent = '同步中…';
  try {
    const d = await postAction('code_release.sync', {});
    toast(d.message || `已同步 ${d.tag || ''}`);
    sysInfo();
  } catch(e){ toast('同步失败：' + e.message, true); }
  btn.disabled = false; btn.textContent = '同步最新 release';
}
async function rebuildIndex(btn){
  if (!confirm('重建检索索引？文档多时可能几秒到几十秒。')) return;
  btn.disabled = true; btn.textContent = '重建中…';
  try {
    const d = await postAction('index.rebuild', {});
    toast(`索引已重建：${d.docs} 篇 / ${d.chunks} 块`);
    sysInfo();
  } catch(e){ toast('重建失败：' + e.message, true); }
  btn.disabled = false; btn.textContent = '重建索引';
}
async function sysInfo(){
  const box = document.getElementById('sys-extra');
  if (!box) return;
  try {
    const r = await fetch('/api/system');
    const d = await r.json();
    const index = d.index || {};
    const cr = d.code_release || {};
    const model = d.model || {};
    const chain = (model.chain || []).map(x => `${x.provider || '-'} / ${x.model || '-'}`).join(' → ');
    const routes = Object.entries(model.routes || {}).map(([k, v]) => `${k}:${v}`).join('，');
    const ctx = d.context || {};
    const taskStats = (d.models && d.models.tasks) || [];
    const maintRows = d.maintenance || [];
    const taskHtml = taskStats.length
      ? `<table class="compact" style="margin-top:6px"><tr><th>模型任务</th><th>调用</th><th>成功率</th><th>降级</th><th>失败</th><th>平均耗时</th></tr>` +
        taskStats.map(t => `<tr><td>${esc(t.task || '')}</td><td>${t.count || 0}</td>` +
          `<td>${Math.round((t.ok_rate || 0) * 100)}%</td><td>${t.fallback || 0}</td><td>${t.failed || 0}</td>` +
          `<td>${t.avg_ms || 0}ms</td></tr>`).join('') + `</table>`
      : '<div class="muted" style="font-size:12px">近 24 小时还没有模型调用记录</div>';
    const maintHtml = maintRows.length
      ? `<table class="compact" style="margin-top:6px"><tr><th>后台任务</th><th>最近运行</th><th>状态</th><th>耗时</th><th>详情</th></tr>` +
        maintRows.map(r => `<tr><td>${esc(r.kind || '')}</td>` +
          `<td>${esc(new Date((r.ts || 0) * 1000).toLocaleString())}</td>` +
          `<td><span class="pill ${r.ok ? 'ok' : 'err'}">${r.ok ? '成功' : '失败'}</span></td>` +
          `<td>${r.duration_ms || 0}ms</td>` +
          `<td class="muted" style="font-size:11px">${esc(JSON.stringify(r.detail || {}).slice(0, 160))}</td></tr>`).join('') + `</table>`
      : '<div class="muted" style="font-size:12px">还没有后台任务运行记录</div>';
    const crBox = document.getElementById('code-release-box');
    if (crBox) {
      const ts = v => v ? new Date(v * 1000).toLocaleString() : '-';
      crBox.innerHTML = `<div class="kv stack">
        <div><span>状态</span><b>${cr.enabled ? '已启用' : '未初始化'}${cr.writable ? ' / 可写' : ' / 只读'}</b></div>
        <div><span>当前版本</span><b>${esc(cr.tag || '-')}${cr.ok === false ? '（最近同步失败）' : ''}</b></div>
        <div><span>同步时间</span><b>${esc(ts(cr.synced_at))}</b></div>
        <div><span>检查时间</span><b>${esc(ts(cr.checked_at))}</b></div>
        <div><span>代码目录</span><b class="mono-wrap">${esc(cr.repo_dir || '-')}</b></div>
        ${cr.error ? `<div><span>最近错误</span><b class="err">${esc(cr.error)}</b></div>` : ''}
      </div>`;
    }
    box.innerHTML = `<div class="kv stack">
      <div><span>模型链路</span><b>${model.configured ? esc(chain || '-') : '未配置（文档/FAQ 兜底）'}${model.configured ? (model.healthy ? ' · 正常' : ` · 冷却 ${model.cooldown_sec || 0}s`) : ''}</b></div>
      <div><span>场景路由</span><b class="mono-wrap">${esc(routes || '未设置（按链路顺序）')}</b></div>
      <div><span>上下文</span><b>保留 ${ctx.history_keep || '-'} 条 / 摘要 ${ctx.summary_msgs || 0} 条 / 预算 ${ctx.budget_chars || '-'} 字</b></div>
      <div><span>Agent</span><b>最多 ${ctx.agent_max_steps || '-'} 步 / ${ctx.agent_max_calls || '-'} 次工具 / 群上下文 ${ctx.group_limit || '-'} 条</b></div>
      <div style="grid-column:1/-1"><span>模型调用（近24小时）</span>${taskHtml}</div>
      <div style="grid-column:1/-1"><span>后台维护</span>${maintHtml}</div>
      <div><span>文档目录</span><b class="mono-wrap">${esc(d.docs_root || '-')}</b></div>
      <div><span>FAQ 目录</span><b class="mono-wrap">${esc(d.faq_root || '-')}（${d.faq_count || 0} 条）</b></div>
      <div><span>索引</span><b>${d.docs} 篇 / ${d.chunks} 块${index.embedded ? '，向量 ' + index.embedded : ''}</b></div>
      <div><span>会话</span><b>${d.sessions[0]} 轮 / ${Math.round(d.sessions[1]/60)} 分钟 TTL（SQLite 持久化）</b></div>
      <div><span>数据目录</span><b class="mono-wrap">${esc(d.state_dir || '-')}</b></div>
      ${(d.db_sizes || []).map(x => `<div><span>${esc(x.name)}</span><b>${x.mb} MB</b></div>`).join('')}
    </div>
    ${(d.retention ? `<div class="panel" style="margin:12px 0 0;box-shadow:none">
      <div class="panel-head"><div><h3>数据保留</h3>
      <p>超过 ${d.retention.days} 天的历史行可清理；清理只删旧记录，不动当前配置与文档。</p></div>
      <div class="panel-actions">
        <button class="btn ghost sm" onclick="pruneData(true, this)">预览</button>
        <button class="btn danger sm" onclick="pruneData(false, this)">清理旧数据</button>
      </div></div>
      <table><thead><tr><th>数据</th><th>总行数</th><th>可清理</th></tr></thead><tbody>
      ${d.retention.tables.map(t => `<tr><td>${esc(t.label)}</td><td>${t.total}</td><td>${t.expired}</td></tr>`).join('')}
      </tbody></table></div>` : '')}`;
  } catch(e){ box.innerHTML = '<span class="err">读取失败：' + esc(e.message) + '</span>'; }
}
async function pruneData(dry, btn){
  if (!dry && !confirm('确定删除超过保留期的历史数据？此操作不可撤销。')) return;
  const old = btn.textContent; btn.disabled = true; btn.textContent = dry ? '统计中…' : '清理中…';
  try {
    const d = await postAction('maintenance.prune', {dry_run: dry});
    toast(dry ? `可清理 ${d.removed} 行` : `已清理 ${d.removed} 行`);
    sysInfo();
  } catch(e){ toast('清理失败：' + e.message, true); }
  btn.disabled = false; btn.textContent = old;
}
window.pruneData = pruneData;

async function insightsAction(action, body, btn){
  if (btn) btn.disabled = true;
  try {
    const d = await postAction(action, body || {});
    if (d.text) {
      const titles = {
        'analytics.weekly': '运营周报',
        'analytics.faq_health': 'FAQ 健康巡检',
        'analytics.proactive_check': '主动巡检预览',
      };
      drawerOpen(`<pre class="dtext" style="white-space:pre-wrap">${esc(d.text)}</pre>`, titles[action] || '巡检结果');
    }
    toast(d.message || '完成');
    if (!d.text) setTimeout(() => location.reload(), 700);
    return d;
  } catch(e){
    toast('操作失败：' + e.message, true);
    if (btn) btn.disabled = false;
  }
}
window.insightsAction = insightsAction;

/* ---- 智能运营：异常回答详情 / FAQ 草稿审核 / 记忆治理 / 共享知识 / Outbox ---- */
const ISSUE_LABELS = {
  empty:'空回答', degraded:'降级路径', hedged:'回答犹豫', invalid_citation:'引用无效',
  unverified_citation:'引用未验证', faq_guard_fallback:'手册守门回退', image_answer:'看图回答', off_topic:'疑似跑题'
};
const JUDGE_LABELS = {pending:'待复核', done:'已复核', failed:'复核失败'};
function issueText(raw){
  if(!raw) return '-';
  let arr = Array.isArray(raw) ? raw : String(raw).replace(/，/g, ',').split(',');
  arr = arr.map(x => String(x).trim()).filter(Boolean);
  return arr.length ? arr.map(x => ISSUE_LABELS[x] || x).join('、') : '-';
}
function simRender(d){
  const docs = (d.docs || d.suggested_docs || []);
  const hits = (d.faq_hits || d.faq || []);
  const docHtml = docs.length ? '<ul style="margin:6px 0 0 18px">' + docs.map(x =>
    `<li><b>${esc(x.title || x.source || '文档')}</b>${x.url ? ` · <a href="${esc(x.url)}" target="_blank">打开</a>` : ''}
      <div class="muted" style="font-size:12px">${esc(x.snippet || '')}</div></li>`).join('') + '</ul>' : '<span class="muted">没有检到相关文档</span>';
  const hitHtml = hits.length ? hits.map(h =>
    `<div style="margin-top:4px"><span class="pill ok">FAQ ${esc(h.score ?? '')}</span> ${esc(h.title || h.question || h.id || '')}</div>`).join('') : '<span class="muted">没有命中现成 FAQ</span>';
  return `<div style="margin-top:8px">
    ${d.warning ? `<p class="err">${esc(d.warning)}</p>` : ''}
    <div><b>意图：</b>${esc(d.intent || d.intent_name || '-')} ${d.direct ? '<span class="pill ok">可直答</span>' : ''}</div>
    <div style="margin-top:8px"><b>试答回答：</b><pre class="dtext" style="margin-top:4px">${esc(d.answer || d.reply || '（无直答，会走模型 + 文档）')}</pre></div>
    <div style="margin-top:8px"><b>命中文档：</b>${docHtml}</div>
    <div style="margin-top:8px"><b>命中 FAQ：</b>${hitHtml}</div>
  </div>`;
}
async function openEval(id){
  drawerOpen('<p class="muted">加载中…</p>', '评测详情');
  try {
    const r = await fetch('/api/eval?id=' + encodeURIComponent(id));
    const d = await r.json();
    if (!r.ok) throw new Error(d.error || ('HTTP ' + r.status));
    const judgeLine = `${JUDGE_LABELS[d.judge_status] || d.judge_status || '-'}${d.judge_ok === true ? ' · 通过' : (d.judge_ok === false ? ' · 不通过' : '')}`;
    drawerOpen(`
      ${dmeta([esc(d.group_name || d.group || '-'), esc(d.intent || '-'), `<span class="badge">${esc(d.status || '-')}</span>`])}
      <h4>问题</h4><pre class="dtext">${esc(d.question || '')}</pre>
      <h4>回答全文</h4><pre class="dtext">${esc(d.answer || d.reply_text || '（未保存回答原文）')}</pre>
      <div class="row-actions" style="margin:12px 0">
        <button class="btn sm" onclick="copyText(${esc(JSON.stringify(d.answer || d.reply_text || ''))})">复制回答</button>
        <button class="btn primary sm" onclick="evalToDraft(${Number(d.id)},this)">转成 FAQ 草稿</button>
      </div>
      ${kvHtml([
        ['规则自检', esc(d.status || '-')],
        ['问题项', esc(issueText(d.issues))],
        ['语义复核', esc(judgeLine)],
        ['复核说明', esc(d.judge_reason || d.judge_issue || '-')],
        ['FAQ 守门', esc(d.faq_guard || '-')],
        ['多模态', d.multimodal ? '是（直接看图）' : '否'],
        ['耗时', `${((d.latency_ms || d.total_ms || 0) / 1000).toFixed(1)}s`],
        ['模型', esc(d.model || '-')],
        ['命中文档', esc(d.top || '-')],
      ])}
    `, '评测详情');
  } catch(e){ drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', '评测详情'); }
}
window.openEval = openEval;
async function evalToDraft(id, btn){
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('faqdraft.from_eval', {id});
    toast(d.message || '已生成草稿');
    setTimeout(() => { drawerClose(); location.reload(); }, 700);
  } catch(e){ toast('操作失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.evalToDraft = evalToDraft;

async function openDraft(id){
  drawerOpen('<p class="muted">加载中…</p>', 'FAQ 草稿审核');
  try {
    const r = await fetch('/api/faq-draft?id=' + encodeURIComponent(id));
    const d = await r.json();
    if (!r.ok) throw new Error(d.error || ('HTTP ' + r.status));
    const samples = Array.isArray(d.samples) ? d.samples : [];
    const sampleHtml = samples.length ? '<ul style="margin:6px 0 0 18px">' + samples.slice(0, 8).map(s => `<li>${esc(typeof s === 'string' ? s : JSON.stringify(s))}</li>`).join('') + '</ul>' : '';
    const docs = d.suggested_docs || [];
    const docHtml = docs.length ? '<ul style="margin:6px 0 0 18px">' + docs.map(x =>
      `<li><b>${esc(x.title || x.source || '文档')}</b>${x.url ? ` · <a href="${esc(x.url)}" target="_blank">打开</a>` : ''} <span class="muted">${x.score ? Number(x.score).toFixed(1) : ''}</span>
       <div class="muted" style="font-size:12px">${esc(x.snippet || '')}</div></li>`).join('') + '</ul>' : '<p class="muted">暂无关联文档，可点「试答」再查。</p>';
    drawerOpen(`
      ${dmeta([`#${d.id}`, `出现 ${d.cluster_count || 0} 次`, esc(d.source || '')])}
      <h4>用户真实问法（可修正为标准问法）</h4>
      <input id="draft-question" class="txt" style="width:100%" value="${esc(d.question || '')}">
      ${samples.length ? `<h4>相近问法样例</h4>${sampleHtml}` : ''}
      <h4>站点文档依据</h4>${docHtml}
      <h4>回答（必须真实、可操作；≥8 字才能入库）</h4>
      <textarea id="draft-answer" rows="10" style="width:100%">${esc(d.answer || '')}</textarea>
      <h4>备注</h4>
      <input id="draft-note" class="txt" style="width:100%" value="${esc(d.note || '')}" placeholder="为什么补这条 / 注意事项">
      <div class="row-actions" style="margin:12px 0;flex-wrap:wrap;gap:6px">
        <button class="btn sm" onclick="draftSimulate(${Number(d.id)},this)">试答 &amp; 查依据</button>
        <button class="btn sm" onclick="draftSave(${Number(d.id)},false,this)">保存草稿</button>
        <button class="btn primary sm" onclick="draftSave(${Number(d.id)},true,this)">通过入库</button>
        <button class="btn sm" onclick="draftSendTest(${Number(d.id)},this)">发送到 hhh 测试群</button>
        <button class="btn ghost sm" onclick="draftStatus(${Number(d.id)},'rejected',this)">忽略</button>
        <button class="btn danger sm" onclick="draftStatus(${Number(d.id)},'deleted',this)">删除</button>
      </div>
      <div id="draft-sim-out" class="muted">点「试答 &amp; 查依据」会显示命中文档、现有 FAQ 与直答结果。</div>
    `, 'FAQ 草稿审核');
  } catch(e){ drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', 'FAQ 草稿审核'); }
}
window.openDraft = openDraft;
async function draftSimulate(id, btn){
  const q = (document.getElementById('draft-question') || {}).value || '';
  const out = document.getElementById('draft-sim-out');
  if (btn) btn.disabled = true;
  if (out) out.innerHTML = '<span class="muted">试答中…</span>';
  try {
    const d = await postAction('faqdraft.simulate', {id, question: q});
    if (out) out.innerHTML = simRender(d);
  } catch(e){ if (out) out.innerHTML = '<span class="err">试答失败：' + esc(e.message) + '</span>'; toast('试答失败：' + e.message, true); }
  if (btn) btn.disabled = false;
}
window.draftSimulate = draftSimulate;
async function draftSave(id, approve, btn){
  const question = ((document.getElementById('draft-question') || {}).value || '').trim();
  const answer = ((document.getElementById('draft-answer') || {}).value || '').trim();
  const note = ((document.getElementById('draft-note') || {}).value || '').trim();
  if (!question) { toast('问题不能为空', true); return; }
  if (approve && answer.length < 8) { toast('答案至少 8 个字才能通过入库', true); return; }
  if (btn) btn.disabled = true;
  try {
    await postAction('faqdraft.update', {id, question, answer, note});
    if (approve) {
      await postAction('faqdraft.approve', {id, answer});
      toast('已通过并写入 FAQ，下轮检索生效');
      drawerClose(); setTimeout(() => location.reload(), 650);
    } else {
      toast('草稿已保存');
      if (btn) btn.disabled = false;
    }
  } catch(e){ toast('保存失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.draftSave = draftSave;
async function draftSendTest(id, btn){
  const answer = ((document.getElementById('draft-answer') || {}).value || '').trim();
  if (answer.length < 8) { toast('先填写完整答案再测试发送', true); return; }
  if (!confirm('把这个问题和答案发送到 hhh 测试群？')) return;
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('faqdraft.send_test', {id, answer});
    toast(d.message || '已排入测试群发送队列');
  } catch(e){ toast('发送失败：' + e.message, true); }
  if (btn) btn.disabled = false;
}
window.draftSendTest = draftSendTest;
async function draftStatus(id, state, btn){
  const label = state === 'deleted' ? '删除这条草稿？' : '忽略这条草稿？';
  if (!confirm(label)) return;
  if (btn) btn.disabled = true;
  try {
    await postAction(state === 'deleted' ? 'faqdraft.delete' : 'faqdraft.reject', {id});
    toast(state === 'deleted' ? '已删除' : '已忽略');
    drawerClose(); setTimeout(() => location.reload(), 600);
  } catch(e){ toast('操作失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.draftStatus = draftStatus;

function memKindSel(v){
  return [['fact','群事实'],['faq','FAQ 摘要'],['config','配置备注'],['user','群友备注']]
    .map(([k,l]) => `<option value="${k}" ${k === (v||'fact') ? 'selected' : ''}>${l}</option>`).join('');
}
function memFormHtml(m, group){
  const ttl = m && m.expires_ts ? Math.max(1, Math.round((m.expires_ts - Date.now()/1000) / 86400)) : '';
  return `<div class="an-form">
    <label class="muted" style="font-size:12px">类型</label>
    <select id="mem-kind">${memKindSel((m || {}).kind)}</select>
    <label class="muted" style="font-size:12px">内容（模型会按需注入）</label>
    <textarea id="mem-content" rows="5" placeholder="例如：本群常用… / 常见问题标准答复…">${esc((m || {}).content || '')}</textarea>
    <div class="frow">
      <input id="mem-source" class="txt" style="flex:1" placeholder="来源（如 manual / panel / 群聊）" value="${esc((m || {}).source || 'panel')}">
      <input id="mem-ttl" class="txt" type="number" min="0" style="width:130px" placeholder="有效天数/0=永久" value="${esc(ttl)}">
    </div>
    <label class="muted" style="font-size:12px"><input type="checkbox" id="mem-pinned" ${!m || m.pinned ? 'checked' : ''}> 置顶（优先注入）</label>
    <div class="frow" style="margin-top:8px">
      <button class="btn primary sm" onclick="memorySave(${m ? m.id : 0}, ${esc(JSON.stringify(group || ''))}, ${m ? 'false' : 'true'}, this)">保存</button>
      <span class="muted" style="font-size:12px">删除为软删，可在「回收站」恢复</span>
    </div>
  </div>`;
}
function openMemoryAdd(group){
  drawerOpen(memFormHtml(null, group), '新增群记忆 · ' + (group || '').slice(-8));
}
window.openMemoryAdd = openMemoryAdd;
async function openMemoryEdit(id, group){
  drawerOpen('<p class="muted">加载中…</p>', '编辑群记忆');
  try {
    const r = await fetch('/api/memory-item?id=' + encodeURIComponent(id));
    const d = await r.json();
    if (!r.ok) throw new Error(d.error || ('HTTP ' + r.status));
    drawerOpen(memFormHtml(d, group || d.group) + `<p class="muted" style="font-size:12px;margin-top:8px">#${d.id} · ${d.deleted ? '回收站中' : (d.expired ? '已过期' : '生效中')} · 更新于 ${esc(new Date((d.updated_ts || 0) * 1000).toLocaleString())}</p>`, '编辑群记忆');
  } catch(e){ drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', '编辑群记忆'); }
}
window.openMemoryEdit = openMemoryEdit;
async function memorySave(id, group, isNew, btn){
  const content = ((document.getElementById('mem-content') || {}).value || '').trim();
  const kind = (document.getElementById('mem-kind') || {}).value || 'fact';
  const source = ((document.getElementById('mem-source') || {}).value || '').trim() || 'panel';
  const ttlRaw = Number((document.getElementById('mem-ttl') || {}).value || 0);
  const pinned = !!(document.getElementById('mem-pinned') || {}).checked;
  if (content.length < 2) { toast('内容至少 2 个字', true); return; }
  const payload = {kind, content, source, pinned, ttl_days: ttlRaw > 0 ? ttlRaw : 0};
  if (isNew) payload.group = group; else { payload.id = id; payload.group = group; }
  if (btn) btn.disabled = true;
  try {
    const d = await postAction(isNew ? 'memory.add' : 'memory.update', payload);
    toast(d.message || '已保存');
    drawerClose(); setTimeout(() => location.reload(), 600);
  } catch(e){ toast('保存失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.memorySave = memorySave;
async function memoryPreview(group, btn){
  const out = document.getElementById('mem-preview-out');
  const user = ((document.getElementById('mem-preview-user') || {}).value || '').trim();
  const question = ((document.getElementById('mem-preview-q') || {}).value || '').trim();
  if (btn) btn.disabled = true;
  if (out) out.innerHTML = '<span class="muted">生成中…</span>';
  try {
    const d = await postAction('memory.preview', {group, user, question});
    const items = d.items || [];
    const itemRows = items.map(x => `<tr><td>${esc(x.type || '')}</td><td>${esc(x.scope || '')}</td><td>#${x.id ?? '-'}</td>` +
      `<td>${esc(String(x.content || '').slice(0, 140))}</td><td>${esc(x.source || x.kind || '')}</td><td>${esc(x.reason || '')}</td><td>${x.chars ?? '-'}</td><td>${x.score ?? '-'}</td></tr>`).join('');
    const detail = items.length
      ? `<details style="margin-top:6px"><summary>注入明细（${items.length} 条）</summary>` +
        `<table class="compact"><tr><th>类型</th><th>作用域</th><th>#</th><th>内容</th><th>来源</th><th>命中原因</th><th>字数</th><th>分数</th></tr>${itemRows}</table></details>`
      : '';
    if (out) out.innerHTML = `<div class="muted" style="font-size:12px">约 ${d.chars || 0} 字 / ${d.approx_tokens || 0} tokens · 记忆 ${esc(JSON.stringify(d.memory_ids || []))} · 主题 ${esc(JSON.stringify(d.topic_ids || []))} · 共享 ${esc(JSON.stringify(d.shared_ids || []))}${d.relationship ? ' · 关系：' + esc(d.relationship) : ''}</div>
      <pre class="dtext" style="margin-top:6px;max-height:320px;overflow:auto">${esc(d.text || '（无注入内容）')}</pre>${detail}`;
  } catch(e){ if (out) out.innerHTML = '<span class="err">预览失败：' + esc(e.message) + '</span>'; toast('预览失败：' + e.message, true); }
  if (btn) btn.disabled = false;
}
window.memoryPreview = memoryPreview;
async function batchDeleteMemories(group, btn){
  const ids = [...document.querySelectorAll('.mem-check:checked')].map(x => Number(x.value)).filter(Boolean);
  if (!ids.length) { toast('先勾选要删除的记忆', true); return; }
  if (!confirm(`把勾选的 ${ids.length} 条记忆移入回收站？`)) return;
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('memory.batch_delete', {group, ids});
    toast(d.message || '已移入回收站');
    setTimeout(() => location.reload(), 600);
  } catch(e){ toast('操作失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.batchDeleteMemories = batchDeleteMemories;
async function memoryRestore(id, group, btn){
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('memory.restore', {id, group});
    toast(d.message || '已恢复');
    setTimeout(() => location.reload(), 600);
  } catch(e){ toast('恢复失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.memoryRestore = memoryRestore;
async function sharedAdd(btn){
  const content = ((document.getElementById('shared-content') || {}).value || '').trim();
  const kind = (document.getElementById('shared-kind') || {}).value || 'fact';
  const pinned = !!(document.getElementById('shared-pinned') || {}).checked;
  if (content.length < 4) { toast('共享知识至少 4 个字', true); return; }
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('memory.shared_add', {content, kind, pinned});
    toast(d.sanitized ? '已写入（已自动脱敏隐私）' : (d.message || '已写入共享知识'));
    setTimeout(() => location.reload(), 650);
  } catch(e){ toast('写入失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.sharedAdd = sharedAdd;
async function sharedDel(id, btn){
  if (!confirm('删除这条跨群共享知识？')) return;
  if (btn) btn.disabled = true;
  try {
    await postAction('memory.shared_delete', {id});
    toast('已删除');
    setTimeout(() => location.reload(), 600);
  } catch(e){ toast('删除失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.sharedDel = sharedDel;
async function outboxRetry(id, btn){
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('outbox.retry', {id: id || 0});
    toast(d.message || '已重置');
    setTimeout(() => location.reload(), 700);
  } catch(e){ toast('重试失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.outboxRetry = outboxRetry;
async function outboxDiscard(id, btn){
  if (!confirm('丢弃这条待补发消息？丢弃后不会自动重发。')) return;
  if (btn) btn.disabled = true;
  try {
    const d = await postAction('outbox.discard', {id});
    toast(d.ok ? '已丢弃' : '未找到或已处理');
    setTimeout(() => location.reload(), 600);
  } catch(e){ toast('丢弃失败：' + e.message, true); if (btn) btn.disabled = false; }
}
window.outboxDiscard = outboxDiscard;

/* 窄屏表格变卡片：用表头给每个 td 标注字段名。 */
function labelTables(){
  document.querySelectorAll('table').forEach(t => {
    const heads = [...t.querySelectorAll('thead th')].map(th => th.textContent.trim());
    if (!heads.length) return;
    t.querySelectorAll('tbody tr').forEach(tr => {
      [...tr.children].forEach((td, i) => { if (heads[i]) td.dataset.label = heads[i]; });
    });
  });
}
labelTables();

/* 系统页的附加信息：PAGE_JS 加载完再拉，避免内联脚本先于函数定义执行。 */
if (document.getElementById('sys-extra')) sysInfo();

/* 未命中 / FAQ 页的通用操作。必须放在 PAGE_JS（所有 tab 都加载），
   不能放到 ANNOUNCE_JS —— 后者只在「群发」页注入，其他页按钮会找不到函数。 */
function missAct(action, norm, btn, ignored){
  btn.disabled = true;
  postAction('miss.' + action, {norm, ignored}).then(d => {
    toast(ignored ? '已忽略' : '已恢复');
    setTimeout(()=>location.reload(), 900);
  }).catch(e => { btn.disabled = false; toast(e.message, true); });
}
async function missView(norm){
  drawerOpen('<p class="muted">加载中…</p>', 'Issue 草稿');
  try {
    const r = await fetch('/api/miss/' + encodeURIComponent(norm));
    const d = await r.json();
    if (!r.ok) throw new Error(d.error || ('HTTP ' + r.status));
    const draft = d.draft || '（还没有草稿）';
    const state = d.issue_url
      ? `已提 <a href="${esc(d.issue_url)}" target="_blank">#${d.issue_no || ''}</a>`
      : '尚未提交 GitHub';
    const context = JSON.stringify(d.context || {}, null, 2);
    const buttons = d.state === 'reported'
      ? `<a class="btn sm" href="${esc(d.issue_url)}" target="_blank">打开 issue</a>`
      : `<button class="btn primary sm" onclick="missSubmit(${JSON.stringify(norm)},this)">提到 GitHub</button>`;
    drawerOpen(`
      ${dmeta([esc(d.ts_text || ''), esc(d.group_name || ''), esc(d.user_tail || ''), state])}
      <h4>Issue 草稿（未提交）</h4>
      <pre class="dtext">${esc(draft)}</pre>
      <div class="row-actions" style="margin:12px 0">${buttons}
        <button class="btn ghost sm" onclick="drawerClose()">先不提交</button>
      </div>
      <h4>现场数据（JSON）</h4>
      <pre class="dtext">${esc(context)}</pre>
    `, 'Issue 草稿');
  } catch(e) { drawerOpen('<p class="err">加载失败：' + esc(e.message) + '</p>', 'Issue 草稿'); }
}
async function missSubmit(norm, btn){
  if (!confirm('确认把这份草稿提交到 GitHub issue？')) return;
  btn.disabled = true;
  try {
    const d = await postAction('miss.report', {norm});
    if (d.state !== 'reported') throw new Error(d.error || ('未提交：' + (d.state || '未知')));
    toast('已提交 issue');
    setTimeout(()=>location.reload(), 900);
  } catch(e) { btn.disabled = false; toast('提交失败：' + e.message, true); }
}
async function missDraftAll(btn){
  btn.disabled = true;
  try { const d = await postAction('miss.report_all', {}); toast(`已补全 ${d.prepared || 0} 条草稿`); setTimeout(()=>location.reload(), 900); }
  catch(e) { btn.disabled = false; toast('失败：' + e.message, true); }
}
async function faqAdd(btn){
  const q = document.getElementById('faq-q').value.trim();
  const a = document.getElementById('faq-a').value.trim();
  if (!q || !a) { toast('问题和回答都要填', true); return; }
  btn.disabled = true;
  try {
    const d = await postAction('faq.add', {question:q, answer:a, group:(document.getElementById('faq-group')||{}).value || ''});
    toast(d.duplicated ? '已存在，未重复收录' : '已写入 FAQ，下轮检索生效');
    setTimeout(()=>location.reload(), 900);
  } catch(e){ btn.disabled = false; toast('失败：'+e.message, true); }
}
async function faqDel(id, btn){
  if (!confirm('删除这条 FAQ？')) return;
  btn.disabled = true;
  try { await postAction('faq.delete', {id}); toast('已删除'); setTimeout(()=>location.reload(), 700); }
  catch(e){ btn.disabled = false; toast('失败：'+e.message, true); }
}
async function faqView(id){
  try {
    const r = await fetch('/api/faq/' + encodeURIComponent(id));
    const d = await r.json();
    drawerOpen(`<pre class="dtext">${esc(d.content || '（空）')}</pre>`, id);
  } catch(e){ toast('读取失败：' + e.message, true); }
}
async function gatewayToggle(btn){
  const paused = btn.dataset.paused === '1';
  btn.disabled = true;
  try {
    const d = await postAction(paused ? 'gateway.start' : 'gateway.stop', {});
    if (!d.ok) throw new Error(paused ? '网关已在运行' : '网关未在运行');
    toast(paused ? '网关启动中…' : '网关已停止');
    setTimeout(()=>location.reload(), paused ? 3500 : 800);
  } catch(e){ btn.disabled = false; toast('操作失败：' + e.message, true); }
}
async function memberAlias(group, member, inputId){
  const el = document.getElementById(inputId);
  try {
    await postAction('member.alias', {group, member, alias: (el && el.value) || ''});
    toast('备注名已保存');
    setTimeout(()=>location.reload(), 600);
  } catch(e){ toast('保存失败：' + e.message, true); }
}
async function memberDel(group, member, btn){
  if (!confirm('从本地名册删除这个成员？对方下次发言会重新出现。')) return;
  btn.disabled = true;
  try { await postAction('member.delete', {group, member}); toast('已删除'); setTimeout(()=>location.reload(), 600); }
  catch(e){ btn.disabled = false; toast('删除失败：' + e.message, true); }
}
"""


SETTINGS_JS = r"""
(function(){
const $ = (s) => document.querySelector(s);
let SPECS = [], GLOBAL = {}, GROUPS = [], OVERRIDE = {}, CURRENT = '', GROUP_EFFECTIVE = {};
let META = {owner: '', members: [], whitelisted: true};
let GLOBAL_INIT = {};

const esc = (v) => String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));
const modeLabel = (v) => ({off:'关闭', shadow:'影子', on:'开启'}[v] || v || '-');

function specOf(key){ return SPECS.find(s => s.key === key); }
function groupList(){
  const seen = {};
  const out = [];
  (GROUPS || []).forEach(g => { if (g.group && !seen[g.group]) { seen[g.group] = 1; out.push(g); } });
  return out;
}
function knownGroups(){ return groupList().map(g => g.group); }
function gname(openid){ const g = groupList().find(x => x.group === openid); return g ? (g.name || openid.slice(-6)) : (openid ? openid.slice(-6) : '未命名群'); }

/* ---------- 控件 ---------- */

function segmented(spec, value, disabled){
  const opts = spec.choices.map(c =>
    `<button type="button" data-seg="${esc(c)}" class="${String(value)===String(c)?'active':''}" ${disabled?'disabled':''}>${esc(labelOf(spec, c))}</button>`
  ).join('');
  return `<input type="hidden" data-input value="${esc(value ?? '')}">
    <div class="seg" data-segbox>${opts}</div>`;
}
function labelOf(spec, choice){
  if (spec.key === 'auto_answer' || spec.key === 'welcome_reply') return {off:'关闭',shadow:'影子',on:'开启'}[choice] || choice;
  if (spec.key === 'image_reply') return {always:'总是转图',off:'纯文本'}[choice] || choice;
  return choice;
}
function toggle(value, disabled, onText, offText){
  return `<label class="switch"><input type="checkbox" data-input ${value?'checked':''} ${disabled?'disabled':''}>
    <span class="track"></span><span class="sw-label" data-sw-label>${value ? (onText||'开') : (offText||'关')}</span></label>`;
}
function quietPicker(value, disabled){
  const m = String(value || '').match(/^(\d{1,2}:\d{2})\s*-\s*(\d{1,2}:\d{2})$/);
  const on = !!m;
  return `<div class="fbody" data-quiet>
    <label class="switch"><input type="checkbox" data-quiet-on ${on?'checked':''} ${disabled?'disabled':''}><span class="track"></span></label>
    <input type="time" data-quiet-start value="${esc(m?m[1]:'23:00')}" ${on&&!disabled?'':'disabled'}>
    <span class="muted">至</span>
    <input type="time" data-quiet-end value="${esc(m?m[2]:'08:00')}" ${on&&!disabled?'':'disabled'}>
  </div>`;
}
function groupPicker(value, disabled){
  const items = String(value || '').split(/[,，]/).map(s => s.trim()).filter(Boolean);
  const known = knownGroups();
  const extra = items.filter(x => !known.includes(x));
  const chips = (known.length ? known : []).map(g =>
    `<label class="chip ${items.includes(g)?'checked':''}"><input type="checkbox" data-gpick value="${esc(g)}" ${items.includes(g)?'checked':''} ${disabled?'disabled':''}>${esc(gname(g))}</label>`
  ).join('');
  return `<div class="fbody col">
    <div class="chips">${chips || '<span class="muted">还没有已知群；先用下面的高级输入填 openid</span>'}</div>
    <details class="adv"><summary>手动填 group_openid（高级）</summary>
      <input type="text" class="txt" data-gextra value="${esc(extra.join(','))}" placeholder="逗号分隔；从日志或问答详情里复制" ${disabled?'disabled':''}>
    </details>
  </div>`;
}
function botPicker(value, disabled, withMembers){
  const known = [...(withMembers ? META.members.map(m => ({id:m.user, label:`${m.alias ? m.alias + ' · ' : ''}${String(m.user).slice(-6)} · 最近 ${m.count} 条`})) : []),
                  {id:'B13DB866C00B9114BFD63E0725E6E0DE', label:'Q群管家（默认）'}];
  const inList = known.some(k => k.id === value);
  const opts = ['<option value="">未设置</option>']
    .concat(known.map(k => `<option value="${esc(k.id)}" ${k.id===value?'selected':''}>${esc(k.label)}</option>`))
    .concat(!inList && value ? [`<option value="${esc(value)}" selected>自定义 · ${esc(String(value).slice(-6))}</option>`] : [])
    .join('');
  return `<div class="fbody col">
    <select data-input ${disabled?'disabled':''}>${opts}</select>
    <details class="adv"><summary>手动填作者 openid（高级）</summary>
      <input type="text" class="txt" data-botraw value="${!inList && value ? esc(value) : ''}" placeholder="从群消息日志里复制" ${disabled?'disabled':''}>
    </details>
  </div>`;
}

function control(spec, value, disabled, scope){
  const wide = ['auto_groups','notify_groups','brief_groups','alert_groups','welcome_text','llm_config','model_routes'].includes(spec.key);
  let inner;
  if (spec.key === 'llm_config') inner = llmEditor(value, disabled);
  else if (spec.key === 'model_routes') inner = routesEditor(value, disabled);
  else if (spec.key === 'auto_groups' || spec.key === 'notify_groups' || spec.key === 'brief_groups' || spec.key === 'alert_groups') inner = groupPicker(value, disabled);
  else if (spec.key === 'welcome_bot') inner = botPicker(value, disabled, scope === 'group');
  else if (spec.key === 'auto_quiet' || spec.key === 'notify_quiet') inner = quietPicker(value, disabled);
  else if (spec.kind === 'enum') inner = segmented(spec, value, disabled);
  else if (spec.kind === 'bool') inner = toggle(value, disabled);
  else if (spec.kind === 'int' || spec.kind === 'float') {
    const step = spec.kind === 'float' ? '0.1' : '1';
    inner = `<input type="number" data-input class="txt" value="${value ?? ''}" step="${step}" ${disabled?'disabled':''}>`;
  } else {
    inner = `<input type="text" data-input class="txt" value="${esc(value ?? '')}" ${disabled?'disabled':''}>`;
  }
  return {inner, wide};
}

function fieldHtml(spec, value, scope, inherited){
  const isGroup = scope === 'group';
  const on = isGroup && Object.prototype.hasOwnProperty.call(OVERRIDE, spec.key);
  const disabled = isGroup && !on;
  const {inner, wide} = control(spec, value, disabled, scope);
  const hint = spec.help ? esc(spec.help) : '';
  const range = (spec.kind === 'int' || spec.kind === 'float') && (spec.min !== null || spec.max !== null)
    ? `范围 ${spec.min ?? 0}–${spec.max ?? '∞'}` : '';
  const hintText = isGroup
    ? `继承值：${fmt(spec, inherited)}${range ? '；' + range : ''}`
    : [range, hint].filter(Boolean).join('；');
  return `<div class="field ${wide?'wide':''} ${isGroup?(on?'on':'is-inherited'):''}" data-key="${esc(spec.key)}">
    <div class="fhead"><label>${esc(spec.label)}</label>
      <button type="button" class="ovr" onclick="resetKey('${esc(spec.key)}')" title="退回上一层默认">复位</button>
      ${isGroup ? `<button type="button" class="ovr" data-ovr>${on?'已覆盖':'继承'}</button>` : ''}
    </div>
    <div class="fbody-wrap">${inner}</div>
    <div class="fhint">${hintText}</div>
  </div>`;
}

function fmt(spec, value){
  if (value === '' || value === null || value === undefined) return '空';
  if (spec.kind === 'bool') return value ? '开' : '关';
  if (spec.kind === 'enum') return labelOf(spec, value);
  if (spec.key === 'auto_groups' || spec.key === 'notify_groups') {
    const n = String(value).split(/[,，]/).filter(Boolean).length;
    return n ? `${n} 个群` : '不限';
  }
  if (spec.key === 'welcome_bot') return String(value).slice(-6) || '未设置';
  return String(value);
}

function sectionChips(name, items, values){
  const chips = [];
  const has = k => items.some(s => s.key === k);
  const val = k => (values[k] ?? '');
  if (has('auto_answer')) chips.push(['模式', modeLabel(val('auto_answer'))]);
  if (has('welcome_reply')) chips.push(['欢迎', modeLabel(val('welcome_reply'))]);
  if (has('notify_enabled')) chips.push(['通知', val('notify_enabled') ? '开' : '关']);
  if (has('image_reply')) chips.push(['形态', labelOf(specOf('image_reply')||{key:'image_reply'}, val('image_reply'))]);
  chips.push(['', `${items.length} 项`]);
  return chips.map(([k,v]) => `<span class="tag">${k ? esc(k) + ' ' : ''}${esc(v)}</span>`).join('');
}

function renderForm(container, scope){
  const group = scope === 'group';
  const src = group ? GROUP_EFFECTIVE : GLOBAL;
  const values = {};
  Object.keys(src).forEach(k => values[k] = src[k].value);
  const byGroup = {};
  const order = [];
  SPECS.forEach(spec => {
    if (group && !spec.per_group) return;
    if (!byGroup[spec.group_label]) { byGroup[spec.group_label] = []; order.push(spec.group_label); }
    byGroup[spec.group_label].push(spec);
  });
  container.innerHTML = order.map((name, idx) => {
    const items = byGroup[name];
    const open = idx === 0 ? 'open' : '';
    return `<details class="sect" ${open}>
      <summary><span class="arrow">▶</span><span class="sname">${esc(name)}</span>
        <span class="schips">${sectionChips(name, items, values)}</span></summary>
      <div class="fields">${items.map(spec => fieldHtml(spec, group ? (OVERRIDE[spec.key] ?? values[spec.key]) : values[spec.key], scope, values[spec.key])).join('')}</div>
    </details>`;
  }).join('');
  if (container.querySelector('[data-llm]')) llmRender();
}

/* ---------- 读值 ---------- */

function readControl(field, spec){
  if (field.querySelector('[data-routes]')) {
    routesSync();
    return Object.keys(ROUTES).length ? JSON.stringify(ROUTES) : '';
  }
  if (field.querySelector('[data-llm]')) {
    llmSync();
    const hasModel = (LLM.providers || []).some(p => (p.models || []).some(m => m.name));
    return hasModel ? JSON.stringify(LLM) : '';
  }
  const seg = field.querySelector('[data-segbox]');
  if (seg) {
    const hidden = field.querySelector('input[type=hidden][data-input]');
    return hidden ? hidden.value : '';
  }
  if (field.querySelector('[data-quiet]')) {
    const on = field.querySelector('[data-quiet-on]').checked;
    if (!on) return '';
    const a = field.querySelector('[data-quiet-start]').value || '23:00';
    const b = field.querySelector('[data-quiet-end]').value || '08:00';
    return `${a}-${b}`;
  }
  if (field.querySelector('[data-gpick]') || field.querySelector('[data-gextra]')) {
    const picked = Array.from(field.querySelectorAll('[data-gpick]:checked')).map(x => x.value);
    const extra = field.querySelector('[data-gextra]').value.split(/[,，]/).map(s => s.trim()).filter(Boolean);
    return picked.concat(extra.filter(x => !picked.includes(x))).join(',');
  }
  if (field.querySelector('[data-botraw]')) {
    const raw = field.querySelector('[data-botraw]').value.trim();
    if (raw) return raw;
    return field.querySelector('select[data-input]').value;
  }
  const el = field.querySelector('[data-input]');
  if (!el) return '';
  if (el.type === 'checkbox') return el.checked;
  const raw = String(el.value ?? '').trim();
  if (spec.kind === 'int') return raw === '' ? '' : Number(raw);
  if (spec.kind === 'float') return raw === '' ? '' : Number(raw);
  return raw;
}

function collect(container, scope){
  const set = {}, unset = [];
  container.querySelectorAll('.field').forEach(field => {
    const key = field.dataset.key;
    const spec = specOf(key);
    if (!spec) return;
    if (scope === 'group' && !field.classList.contains('on')) {
      unset.push(key);
      return;
    }
    const value = readControl(field, spec);
    if (value === '' || value === null || value === undefined) {
      /* 清空 = 回到继承/默认，显式 unset，避免残留旧覆盖 */
      unset.push(key);
      return;
    }
    if (spec.kind === 'int' || spec.kind === 'float') {
      if (Number.isNaN(value)) throw new Error(`${spec.label} 不是数字`);
      if (spec.min !== null && value < spec.min) throw new Error(`${spec.label} 不能小于 ${spec.min}`);
      if (spec.max !== null && value > spec.max) throw new Error(`${spec.label} 不能大于 ${spec.max}`);
    }
    set[key] = value;
  });
  return {set, unset};
}

/* ---------- 保存 ---------- */

async function post(body){
  const r = await fetch('/api/settings', {
    method: 'POST',
    headers: {'Content-Type': 'application/json', 'X-Requested-With': 'meow'},
    body: JSON.stringify(body)
  });
  const data = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error(data.error || ('HTTP ' + r.status));
  return data;
}

async function saveGlobal(){
  const msg = $('#g-msg');
  msg.textContent = '';
  try {
    const {set, unset} = collect($('#global-form'), 'global');
    const changedSet = {}, changedUnset = [];
    Object.keys(set).forEach(k => {
      const init = GLOBAL_INIT[k];
      if (String(set[k]) !== String(init)) changedSet[k] = set[k];
    });
    unset.forEach(k => { if (GLOBAL_INIT[k] !== '' && GLOBAL_INIT[k] !== undefined) changedUnset.push(k); });
    if (!Object.keys(changedSet).length && !changedUnset.length) { msg.textContent = '没有改动'; return; }
    await post({scope: 'global', set: changedSet, unset: changedUnset});
    msg.textContent = '已保存';
    await loadAll(true);
  } catch (e) { msg.textContent = '失败：' + e.message; }
}

async function saveGroup(){
  const msg = $('#grp-msg');
  msg.textContent = '';
  try {
    const {set, unset} = collect($('#group-form'), 'group');
    if (!CURRENT) return;
    await post({scope: 'group', group: CURRENT, set, unset});
    await pickGroup(CURRENT, true);
    $('#grp-msg').textContent = '已保存';
  } catch (e) { msg.textContent = '失败：' + e.message; }
}

async function clearGroup(){  if (!CURRENT) return;
  if (!confirm('清除本群全部覆盖，回到全局默认？')) return;
  try {
    await post({scope: 'group', group: CURRENT, reset: true});
    $('#grp-msg').textContent = '已清除';
    await pickGroup(CURRENT, true);
  } catch (e) { $('#grp-msg').textContent = '失败：' + e.message; }
}

async function saveOwner(){
  try {
    const owner = $('#owner-sel').value;
    await post({scope: 'owner', group: CURRENT, owner});
    META.owner = owner;
    await loadAll(true);
    $('#owner-msg').textContent = '已保存';
  } catch (e) { $('#owner-msg').textContent = '失败：' + e.message; }
}

async function resetKey(key){
  try {
    await postAction('settings.reset', {key, group: CURRENT || ''});
    toast('已复位 ' + key);
    if (CURRENT) await pickGroup(CURRENT, true); else await loadAll(true);
  } catch(e){ toast('复位失败：' + e.message, true); }
}
let PENDING_IMPORT = null;
async function importConfig(file){
  if (!file) return;
  try {
    const text = await file.text();
    PENDING_IMPORT = JSON.parse(text);
    const d = await postAction('settings.import', {data: PENDING_IMPORT, dry_run: true});
    const rows = (d.changes || []).map(x => `<tr><td>${esc(x.group ? '群 ' + String(x.group).slice(-6) : '全局')}</td><td><b>${esc(x.key)}</b></td><td class="mono-wrap">${esc(String(x.old ?? '').slice(0,80) || '空')}</td><td class="mono-wrap">${esc(String(x.new ?? '').slice(0,80) || '空')}</td></tr>`).join('');
    const skipped = (d.skipped || []).length;
    drawerOpen(`
      <p class="muted">将应用 ${d.applied} 项，实际变化 ${(d.changes || []).length} 项${skipped ? `，跳过 ${skipped} 项` : ''}。确认后立即写入。</p>
      ${rows ? `<table><tr><th>范围</th><th>字段</th><th>当前</th><th>导入后</th></tr>${rows}</table>` : '<p class="muted">没有实际变化。</p>'}
      <div class="row" style="margin-top:12px;display:flex;gap:8px">
        <button class="btn primary" onclick="applyImport()">确认导入</button>
        <button class="btn ghost" onclick="drawerClose()">取消</button>
      </div>`, '导入预览');
  } catch(e){ toast('导入失败：' + e.message, true); }
}
async function applyImport(){
  if (!PENDING_IMPORT) return;
  try {
    const d = await postAction('settings.import', {data: PENDING_IMPORT});
    PENDING_IMPORT = null;
    drawerClose();
    toast(`已导入 ${d.applied} 项` + (d.skipped && d.skipped.length ? `，跳过 ${d.skipped.length}` : ''));
    await loadAll(true);
  } catch(e){ toast('导入失败：' + e.message, true); }
}
async function restoreAudit(id){
  if (!confirm('把这一项恢复成变更前的值？')) return;
  try {
    const d = await postAction('settings.restore', {id});
    toast(d.ok ? '已恢复' : '没有可恢复的旧值', !d.ok);
    await loadAll(true);
    loadAudit();
  } catch(e){ toast('恢复失败：' + e.message, true); }
}
async function loadAudit(){
  const box = document.getElementById('audit-list');
  if (!box) return;
  try {
    const r = await fetch('/api/settings/history?limit=30');
    const rows = await r.json();
    box.innerHTML = rows.length ? rows.map(x => `<div class="row" style="display:flex;gap:8px;font-size:12px;padding:4px 0;border-bottom:1px dashed var(--line);align-items:center">
      <span class="muted">${esc(x.ts_text)}</span>
      <span>${esc(x.group ? '群 ' + String(x.group).slice(-6) : '全局')}</span>
      <b>${esc(x.key)}</b>
      <span class="muted" style="flex:1;min-width:0;overflow:hidden;text-overflow:ellipsis;white-space:nowrap">${esc(String(x.old || '空').slice(0,60))} → ${esc(String(x.new || '空').slice(0,60))}</span>
      <span class="muted">${esc(x.by || '-')}</span>
      ${x.old ? `<button class="btn ghost sm" onclick="restoreAudit(${Number(x.id)})">恢复</button>` : ''}
    </div>`).join('') : '<span class="muted">暂无变更记录</span>';
  } catch(e){ box.innerHTML = '<span class="err">读取失败</span>'; }
}
function whitelistList(){
  const raw = String((GLOBAL['auto_groups'] || {}).value || '');
  return raw.split(/[,，]/).map(s => s.trim()).filter(Boolean);
}
async function setWhitelist(list){
  const keep = CURRENT;
  await post({scope: 'global', set: {auto_groups: list.join(',')}});
  await loadAll(true, false);
  if (keep) await pickGroup(keep);
}
async function addWhitelist(){
  try { const list = whitelistList(); if (!list.includes(CURRENT)) list.push(CURRENT); await setWhitelist(list); $('#wl-note').textContent = '已加入白名单'; }
  catch (e) { $('#wl-note').textContent = '失败：' + e.message; }
}
async function removeWhitelist(){
  try { await setWhitelist(whitelistList().filter(g => g !== CURRENT)); $('#wl-note').textContent = '已移出白名单'; }
  catch (e) { $('#wl-note').textContent = '失败：' + e.message; }
}

/* ---------- 加载与交互 ---------- */

async function loadAll(keepGroup, rerenderGroup){
  const r = await fetch('/api/settings');
  const data = await r.json();
  SPECS = data.schema || [];
  GLOBAL = data.global || {};
  GROUPS = data.groups || [];
  GLOBAL_INIT = {};
  Object.keys(GLOBAL).forEach(k => GLOBAL_INIT[k] = GLOBAL[k].value);
  renderForm($('#global-form'), 'global');
  renderGroupList();
  const target = (keepGroup && CURRENT) || (groupList()[0] && groupList()[0].group) || '';
  if (target) await pickGroup(target, rerenderGroup === true);
  loadAudit();
}

function renderGroupList(){
  const list = groupList();
  $('#glist').innerHTML = list.length ? list.map(g => {
    const mode = g.whitelisted === false ? '白名单外' : modeLabel(g.effective || g.mode);
    return `<button type="button" class="gitem ${g.group===CURRENT?'active':''}" data-group="${esc(g.group)}">
      <span class="gname">${esc(g.name || g.group.slice(-6))}</span>
      <span class="gmeta"><span class="badge ${g.whitelisted===false?'muted':'blue'}">${esc(mode)}</span>
      <span>今日 ${g.today_sent ?? 0}</span><span>覆盖 ${g.overrides ?? 0}</span></span>
    </button>`;
  }).join('') : '<p class="muted">还没有已知群。</p>';
}

async function pickGroup(group, force){
  if (!group) return;
  CURRENT = group;
  renderGroupList();
  const r = await fetch('/api/settings?group=' + encodeURIComponent(group));
  const data = await r.json();
  OVERRIDE = data.override || {};
  GROUP_EFFECTIVE = data.group || GLOBAL;
  META = {owner: data.owner || '', members: data.members || [], whitelisted: data.whitelisted !== false};
  const name = gname(group);
  $('#g-title').textContent = name;
  $('#g-openid').textContent = group;
  $('#g-openid').dataset.value = group;
  $('#g-mode').textContent = '模式 ' + modeLabel((GROUP_EFFECTIVE['auto_answer'] || {}).value || 'off');
  $('#g-mode').className = 'pill ' + (((GROUP_EFFECTIVE['auto_answer'] || {}).value) === 'on' ? 'ok' : (((GROUP_EFFECTIVE['auto_answer'] || {}).value) === 'shadow' ? 'warn' : ''));
  $('#g-wl').textContent = META.whitelisted ? '已在白名单' : '不在白名单';
  $('#g-wl').className = 'pill ' + (META.whitelisted ? 'ok' : 'off');
  $('#wl-note').textContent = META.whitelisted
    ? '本群在自动答疑白名单里，下面的模式与阈值生效。'
    : '本群不在白名单：自动答疑不会运行。点「加入白名单」后才开始生效。';
  $('#wl-add').style.display = META.whitelisted ? 'none' : '';
  $('#wl-del').style.display = META.whitelisted ? '' : 'none';
  const sel = $('#owner-sel');
  sel.innerHTML = '<option value="">未设置</option>' + META.members.map(m =>
    `<option value="${esc(m.user)}" ${m.user===META.owner?'selected':''}>${esc((m.alias ? m.alias + ' · ' : '') + String(m.user).slice(-6))} · 最近 ${m.count} 条</option>`
  ).join('') + (META.owner && !META.members.some(m => m.user === META.owner)
    ? `<option value="${esc(META.owner)}" selected>自定义 · ${esc(META.owner.slice(-6))}</option>` : '');
  sel.value = META.owner;
  $('#owner-msg').textContent = '';
  $('#grp-msg').textContent = '';
  renderForm($('#group-form'), 'group');
  if (force) { /* 重新渲染即刷新 */ }
}

/* 覆盖开关 + 分段控件 + 时段开关，事件委托 */
document.addEventListener('click', (e) => {
  const ovr = e.target.closest('[data-ovr]');
  if (ovr) {
    const field = ovr.closest('.field');
    const key = field.dataset.key;
    const spec = specOf(key);
    const on = field.classList.toggle('on');
    field.classList.toggle('is-inherited', !on);
    ovr.textContent = on ? '已覆盖' : '继承';
    if (!on && key in OVERRIDE) {
      fetch('/api/settings', {method:'POST', headers:{'Content-Type':'application/json','X-Requested-With':'meow'},
        body: JSON.stringify({scope:'group', group:CURRENT, unset:[key]})}).then(() => { delete OVERRIDE[key]; });
    }
    field.querySelectorAll('input,select,button').forEach(el => {
      if (el.matches('[data-seg]') || el.hasAttribute('data-ovr')) return;
      el.disabled = !on;
    });
    field.querySelectorAll('[data-seg]').forEach(b => { b.disabled = !on; });
    const quiet = field.querySelector('[data-quiet-on]');
    if (quiet) {
      const start = field.querySelector('[data-quiet-start]');
      const end = field.querySelector('[data-quiet-end]');
      const qon = quiet.checked;
      start.disabled = !on || !qon; end.disabled = !on || !qon;
    }
    return;
  }
  const seg = e.target.closest('[data-seg]');
  if (seg && !seg.disabled) {
    const box = seg.closest('[data-segbox]');
    box.querySelectorAll('[data-seg]').forEach(b => b.classList.remove('active'));
    seg.classList.add('active');
    const hidden = seg.closest('.field').querySelector('input[type=hidden][data-input]');
    if (hidden) hidden.value = seg.dataset.seg;
    return;
  }
  const chip = e.target.closest('.chip');
  if (chip && chip.querySelector('input')) {
    /* label 原生就会切换 checkbox，这里不再手动切，避免双跳 */
    return;
  }
  const copy = e.target.closest('[data-copy]');
  if (copy) { copyText(copy.dataset.copy); return; }
  const gitem = e.target.closest('.gitem');
  if (gitem) { pickGroup(gitem.dataset.group); return; }
});

document.addEventListener('change', (e) => {
  const cb = e.target;
  if (cb.matches('[data-quiet-on]')) {
    const field = cb.closest('.field');
    const on = field.classList.contains('on');
    field.querySelector('[data-quiet-start]').disabled = !on || !cb.checked;
    field.querySelector('[data-quiet-end]').disabled = !on || !cb.checked;
  }
  if (cb.matches('.switch input[type=checkbox]') && cb.dataset.input !== undefined) {
    const label = cb.closest('.switch').querySelector('[data-sw-label]');
    if (label) label.textContent = cb.checked ? '开' : '关';
  }
  if (cb.matches('[data-gpick]')) {
    cb.closest('.chip').classList.toggle('checked', cb.checked);
  }
});

document.addEventListener('DOMContentLoaded', () => {
  if ($('#global-form')) loadAll().catch(e => { $('#global-form').textContent = '加载失败：' + e.message; });
});
if (document.readyState !== 'loading' && $('#global-form')) loadAll().catch(e => { $('#global-form').textContent = '加载失败：' + e.message; });

/* 行内事件只能拿到全局函数，这里显式导出 */
/* ---------- 模型场景路由（结构化编辑） ---------- */
let ROUTES = {chat:'', image:'', judge:'', rewrite:'', gate:''};
function routesNormalize(raw){
  const out = {chat:'', image:'', judge:'', rewrite:'', gate:''};
  let data = {};
  if (raw) { try { data = typeof raw === 'string' ? JSON.parse(raw) : raw; } catch(e) { data = {}; } }
  if (data && typeof data === 'object') {
    Object.keys(data).forEach(k => { if (String(data[k] || '').trim()) out[k] = String(data[k]).trim(); });
  }
  return out;
}
function routesEditor(value, disabled){
  ROUTES = routesNormalize(value);
  const names = [];
  (LLM.providers || []).forEach(p => (p.models || []).forEach(m => { if (m.name && !names.includes(m.name)) names.push(m.name); }));
  const labels = {chat:'日常问答', image:'看图问答', gate:'自动答门卫', judge:'语义复核', rewrite:'查询改写'};
  const opts = names.map(n => `<option value="${esc(n)}"></option>`).join('');
  return `<div class="fbody col" data-routes>
    <datalist id="llm-route-models">${opts}</datalist>
    <div style="display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:8px">
      ${Object.keys(labels).map(k => `<label class="muted" style="font-size:12px">${labels[k]}
        <input class="txt" list="llm-route-models" data-route="${k}" value="${esc(ROUTES[k] || '')}" placeholder="留空=按链路顺序" ${disabled?'disabled':''} style="width:100%;margin-top:3px">
      </label>`).join('')}
    </div>
    <span class="muted" style="font-size:11px">只调整该场景的首选模型；不可用时仍按上面的模型降级链路继续。</span>
  </div>`;
}
function routesSync(){
  document.querySelectorAll('[data-route]').forEach(el => {
    const key = el.dataset.route;
    ROUTES[key] = String(el.value || '').trim();
  });
  Object.keys(ROUTES).forEach(k => { if (!ROUTES[k]) delete ROUTES[k]; });
}

/* ---------- LLM 多提供商编辑 ---------- */
let LLM = {strategy:'provider_first', providers:[]};

function llmNormalize(raw){
  let data = {strategy:'provider_first', providers:[]};
  if (raw) {
    try { data = typeof raw === 'string' ? JSON.parse(raw) : raw; } catch(e){ data = {}; }
  }
  data.strategy = data.strategy === 'model_first' ? 'model_first' : 'provider_first';
  data.providers = (data.providers || []).map(p => ({
    name: p.name || '', base_url: p.base_url || '', api_key: p.api_key || '',
    timeout: Number(p.timeout || 60),
    models: (p.models || []).map(m => ({name:m.name || '', max_tokens:Number(m.max_tokens || 2000), enabled:m.enabled !== false}))
  }));
  return data;
}
function llmEditor(value, disabled){
  LLM = llmNormalize(value);
  return `<div class="fbody col" data-llm data-disabled="${disabled?1:0}">
    <div class="frow" style="align-items:center;gap:8px">
      <span class="muted" style="font-size:12px">降级策略</span>
      <select data-llm-strategy ${disabled?'disabled':''} onchange="llmStrategy()">
        <option value="provider_first" ${LLM.strategy==='provider_first'?'selected':''}>先用完一个提供商的所有模型</option>
        <option value="model_first" ${LLM.strategy==='model_first'?'selected':''}>同模型跨提供商轮换</option>
      </select>
      <span class="muted" style="font-size:11px">留空=沿用 .env 单模型</span>
    </div>
    <div id="llm-list"></div>
    <div class="llm-tools">
      <button type="button" class="btn sm" ${disabled?'disabled':''} onclick="llmAddProvider()">+ 提供商</button>
      <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmClear()">清空（回到 .env）</button>
    </div>
  </div>`;
}
function llmRender(){
  const box = document.getElementById('llm-list');
  if (!box) return;
  const disabled = box.closest('[data-llm]').dataset.disabled === '1';
  if (!LLM.providers.length) {
    box.innerHTML = '<p class="muted" style="margin:6px 0">还没有面板配置：当前直接用 .env 的 base_url / key / model。点「+ 提供商」开始。</p>';
    return;
  }
  box.innerHTML = LLM.providers.map((p, pi) => `
    <div class="llm-card">
      <div class="lh">
        <input class="txt" data-llm-p="name" data-i="${pi}" value="${esc(p.name)}" placeholder="名称，如 主站 / 备用" ${disabled?'disabled':''}>
        <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmMove(${pi},-1)">↑</button>
        <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmMove(${pi},1)">↓</button>
        <button type="button" class="btn danger sm" ${disabled?'disabled':''} onclick="llmDelProvider(${pi})">删除</button>
      </div>
      <div class="frow" style="display:flex;gap:6px;flex-wrap:wrap">
        <input class="txt grow" data-llm-p="base_url" data-i="${pi}" value="${esc(p.base_url)}" placeholder="https://api.example.com/v1" ${disabled?'disabled':''} style="flex:1;min-width:220px">
        <input class="txt" type="password" data-llm-p="api_key" data-i="${pi}" value="${esc(p.api_key)}" placeholder="API Key" ${disabled?'disabled':''} style="flex:1;min-width:180px">
        <input class="txt" type="number" data-llm-p="timeout" data-i="${pi}" value="${p.timeout}" title="超时秒" ${disabled?'disabled':''} style="width:74px">
      </div>
      <div style="margin-top:8px">
        ${p.models.map((m, mi) => `
          <div class="llm-model">
            <input class="txt" data-llm-m="name" data-i="${pi}" data-j="${mi}" value="${esc(m.name)}" placeholder="模型名，如 gpt-4o-mini" ${disabled?'disabled':''}>
            <input class="txt" type="number" data-llm-m="max_tokens" data-i="${pi}" data-j="${mi}" value="${m.max_tokens}" title="max_tokens" ${disabled?'disabled':''}>
            <label class="chk"><input type="checkbox" data-llm-m="enabled" data-i="${pi}" data-j="${mi}" ${m.enabled?'checked':''} ${disabled?'disabled':''}>启用</label>
            <button type="button" class="btn danger sm" ${disabled?'disabled':''} onclick="llmDelModel(${pi},${mi})">×</button>
          </div>`).join('')}
        <div class="llm-tools">
          <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmAddModel(${pi})">+ 模型</button>
          <button type="button" class="btn ghost sm" ${disabled?'disabled':''} onclick="llmTest(${pi},this)">测试连通</button>
          <span class="muted" style="font-size:11px">顺序即降级顺序</span>
        </div>
      </div>
    </div>`).join('');
}
function llmSync(){
  const box = document.getElementById('llm-list');
  if (!box) return;
  box.querySelectorAll('[data-llm-p]').forEach(el => {
    const i = Number(el.dataset.i);
    if (!LLM.providers[i]) return;
    const key = el.dataset.llmP;
    LLM.providers[i][key] = key === 'timeout' ? Number(el.value || 60) : el.value;
  });
  box.querySelectorAll('[data-llm-m]').forEach(el => {
    const i = Number(el.dataset.i), j = Number(el.dataset.j);
    const m = (LLM.providers[i] || {}).models?.[j];
    if (!m) return;
    const key = el.dataset.llmM;
    if (key === 'enabled') m.enabled = el.checked;
    else if (key === 'max_tokens') m.max_tokens = Number(el.value || 2000);
    else m.name = el.value;
  });
}
function llmStrategy(){ llmSync(); LLM.strategy = document.querySelector('[data-llm-strategy]').value; }
function llmAddProvider(){ llmSync(); LLM.providers.push({name:'', base_url:'', api_key:'', timeout:60, models:[{name:'', max_tokens:2000, enabled:true}]}); llmRender(); }
function llmDelProvider(i){ llmSync(); LLM.providers.splice(i,1); llmRender(); }
function llmMove(i, d){ llmSync(); const j=i+d; if(j<0||j>=LLM.providers.length) return; const t=LLM.providers[i]; LLM.providers[i]=LLM.providers[j]; LLM.providers[j]=t; llmRender(); }
function llmAddModel(i){ llmSync(); LLM.providers[i].models.push({name:'', max_tokens:2000, enabled:true}); llmRender(); }
function llmDelModel(i,j){ llmSync(); LLM.providers[i].models.splice(j,1); llmRender(); }
function llmClear(){ if(!confirm('清空面板配置，回到 .env 单模型？')) return; LLM={strategy:'provider_first',providers:[]}; llmRender(); }
async function llmTest(i, btn){
  llmSync();
  const p = LLM.providers[i];
  const model = (p.models.find(m => m.name) || {}).name || '';
  btn.disabled = true; btn.textContent = '测试中…';
  try {
    const d = await postAction('llm.test', {base_url:p.base_url, api_key:p.api_key, model, timeout:8});
    if (!d.ok) throw new Error(d.error || '失败');
    toast(d.models && d.models.length ? `连通，模型 ${d.models.length} 个` : '连通');
  } catch(e){ toast('不通：' + e.message, true); }
  btn.disabled = false; btn.textContent = '测试连通';
}

/* 系统页的附加信息在 PAGE_JS 之后才可用，放到这里避免内联脚本先跑。 */
if (document.getElementById('sys-extra')) sysInfo();

window.saveGlobal = saveGlobal;
window.saveGroup = saveGroup;
window.clearGroup = clearGroup;
window.saveOwner = saveOwner;
window.addWhitelist = addWhitelist;
window.removeWhitelist = removeWhitelist;
/* 生成 HTML 里的 onclick/onchange 只能看到全局函数；IIFE 内的必须显式导出。 */
window.resetKey = resetKey;
window.importConfig = importConfig;
window.applyImport = applyImport;
window.restoreAudit = restoreAudit;
window.loadAudit = loadAudit;
window.llmStrategy = llmStrategy;
window.llmAddProvider = llmAddProvider;
window.llmDelProvider = llmDelProvider;
window.llmMove = llmMove;
window.llmAddModel = llmAddModel;
window.llmDelModel = llmDelModel;
window.llmClear = llmClear;
window.llmTest = llmTest;
})();
"""


ANNOUNCE_JS = r"""
function anGroups(){ return Array.from(document.querySelectorAll('input[name="an-group"]:checked')).map(x => x.value); }
function anGroupNames(){ return Array.from(document.querySelectorAll('input[name="an-group"]:checked')).map(x => (x.closest('label')?.textContent || '').trim()); }
function anMode(){ const el = document.querySelector('input[name="an-img"]:checked'); return el ? el.value : 'none'; }
const AN_MSEL = new Map();
function anMentions(){
  const out = {};
  for (const [g, map] of AN_MSEL) if (map.size) out[g] = [...map.keys()];
  return out;
}
function anMselRender(){
  const tags = document.getElementById('an-member-tags');
  if (!tags) return;
  const parts = [];
  for (const [g, map] of AN_MSEL) {
    for (const [m, label] of map) {
      parts.push(`<span class="msel-tag" data-group="${anEsc(g)}" data-member="${anEsc(m)}">${anEsc(label)}<b onclick="anMselRemove(event)">×</b></span>`);
    }
  }
  tags.innerHTML = parts.length ? parts.join('') : '<span class="muted" style="font-size:12px">选择成员</span>';
  document.querySelectorAll('.msel-opt').forEach(btn => {
    const map = AN_MSEL.get(btn.dataset.group);
    btn.classList.toggle('selected', !!(map && map.has(btn.dataset.member)));
  });
}
function anMselPick(btn, e){
  if (e) e.stopPropagation();
  const g = btn.dataset.group, m = btn.dataset.member;
  const map = AN_MSEL.get(g) || new Map();
  if (map.has(m)) map.delete(m); else map.set(m, btn.textContent.trim());
  if (map.size) AN_MSEL.set(g, map); else AN_MSEL.delete(g);
  anMselRender();
}
function anMselRemove(e){
  if (e) e.stopPropagation();
  const tag = e.target.closest('.msel-tag');
  if (!tag) return;
  const g = tag.dataset.group, m = tag.dataset.member;
  const map = AN_MSEL.get(g);
  if (map) { map.delete(m); if (!map.size) AN_MSEL.delete(g); }
  anMselRender();
}
function anMselToggle(e){
  if (e) e.stopPropagation();
  const menu = document.getElementById('an-member-menu');
  if (!menu) return;
  menu.style.display = menu.style.display === 'none' ? 'block' : 'none';
}
function anRenderMembers(){
  const selected = new Set(anGroups());
  document.querySelectorAll('[data-member-group]').forEach(box => {
    const on = selected.has(box.dataset.memberGroup);
    box.style.display = on ? '' : 'none';
    if (!on) AN_MSEL.delete(box.dataset.memberGroup);
  });
  const empty = document.getElementById('an-member-empty');
  if (empty) empty.style.display = selected.size ? 'none' : '';
  anMselRender();
}
document.querySelectorAll('input[name="an-group"]').forEach(el => el.addEventListener('change', anRenderMembers));
document.addEventListener('click', e => {
  const dd = document.getElementById('an-member-dd');
  const menu = document.getElementById('an-member-menu');
  if (dd && menu && !dd.contains(e.target)) menu.style.display = 'none';
});
anRenderMembers();
function anMsg(t){ document.getElementById('an-msg').textContent = t || ''; }
function anRead(file){ return new Promise((resolve,reject)=>{ const r=new FileReader(); r.onload=()=>resolve(String(r.result)); r.onerror=reject; r.readAsDataURL(file); }); }
function anB64(dataUrl){ const i=dataUrl.indexOf(','); return i>=0 ? dataUrl.slice(i+1) : dataUrl; }
async function anPost(path, body){
  const r = await fetch(path, {method:'POST', headers:{'Content-Type':'application/json','X-Requested-With':'meow'}, body: JSON.stringify(body)});
  const d = await r.json().catch(()=>({}));
  if (!r.ok) throw new Error(d.error || ('HTTP '+r.status));
  return d;
}
function anEsc(v){ return String(v ?? '').replace(/[&<>"']/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
document.querySelectorAll('input[name="an-img"]').forEach(el => el.addEventListener('change', () => {
  document.getElementById('an-file').style.display = anMode()==='upload' ? '' : 'none';
}));
async function anPreview(){
  try {
    const text = document.getElementById('an-text').value.trim();
    const mode = anMode();
    const box = document.getElementById('an-preview');
    if (!text && mode !== 'upload') { box.innerHTML = '<p class="err">先写内容</p>'; return; }
    if (mode === 'upload') {
      const file = document.getElementById('an-file').files[0];
      if (!file) { box.innerHTML = '<p class="err">先选图片</p>'; return; }
      box.innerHTML = `<img class="dimg" src="${await anRead(file)}" alt="预览">`;
      return;
    }
    if (mode === 'card') {
      const d = await anPost('/api/announce/preview', {text});
      box.innerHTML = `<img class="dimg" src="${d.url}" alt="卡片预览">`;
      return;
    }
    box.innerHTML = `<pre class="dtext">${anEsc(text)}</pre>`;
  } catch(e) { document.getElementById('an-preview').innerHTML = '<p class="err">预览失败：'+anEsc(e.message)+'</p>'; }
}
async function anSend(){
  try {
    const groups = anGroups();
    const names = anGroupNames();
    if (!groups.length) { anMsg('先选至少一个群'); return; }
    if (names.length !== groups.length || names.some(n => !n)) { anMsg('群名读取失败，请刷新页面重试'); return; }
    if (!confirm('确认发送到：\n' + names.join('\n'))) return;
    const text = document.getElementById('an-text').value.trim();
    const mode = anMode();
    if (!text && mode !== 'upload') { anMsg('先写内容'); return; }
    let imagePath = '';
    if (mode === 'upload') {
      const file = document.getElementById('an-file').files[0];
      if (!file) { anMsg('先选图片'); return; }
      if (file.size > 4*1024*1024) { anMsg('图片超过 4MB'); return; }
      const up = await anPost('/api/announce/upload', {filename:file.name, data:anB64(await anRead(file))});
      imagePath = up.path;
    } else if (mode === 'card') {
      const pv = await anPost('/api/announce/preview', {text});
      imagePath = pv.path;
    }
    const atAll = document.getElementById('an-atall').checked;
    if (atAll && !text) { anMsg('@全体需要文字内容'); return; }
    if (atAll && !confirm('确定要 @全体成员？每个群每天只能 1 次。')) return;
    const mentions = anMentions();
    const mentionGroups = Object.keys(mentions);
    if (mentionGroups.some(g => !groups.includes(g))) { anMsg('提及成员所属的群没有勾选'); return; }
    if (mentionGroups.length && !text) { anMsg('@群成员需要文字内容'); return; }
    const whenRaw = document.getElementById('an-when').value;
    const sendAt = whenRaw ? new Date(whenRaw).getTime()/1000 : 0;
    anMsg('提交中…');
    document.querySelectorAll('.an-form button').forEach(b => b.disabled = true);
    const d = await anPost('/api/announce/send', {groups, confirm_names:names, text, image_path:imagePath, image_mode:imagePath ? mode : '', at_all:atAll, mentions, send_at:sendAt, request_id:String(Date.now())});
    anMsg(`已排队：${d.count} 个群（批次 ${d.batch}）`);
    setTimeout(()=>location.reload(), 2500);
  } catch(e) { document.querySelectorAll('.an-form button').forEach(b => b.disabled = false); anMsg('发送失败：'+e.message); }
}
async function anCancel(id){
  try { await anPost('/api/announce/cancel', {id}); location.reload(); }
  catch(e) { alert('取消失败：'+e.message); }
}
const AN_TPL = [
  '新版本已发布 🎉\n\n更新内容：\n1. \n2. \n\n升级方式：设置 → 检查更新；Docker 用户 docker compose pull && up -d。\n遇到问题直接 @我。',
  '今晚维护提醒 ⚠️\n\n时间：\n影响：期间可能短暂无法播放/登录。\n完成后我会在群里说一声。',
  '想听听大家的意见 🙏\n\n最近用着哪里不顺手？播放、片库、弹幕、搜索都可以说；直接在本群 @我，或引用这条回复。'
];
function anCount(){
  const el = document.getElementById('an-text');
  const n = (el.value || '').length;
  const box = document.getElementById('an-count');
  if (box) { box.textContent = `${n} / 2000`; box.className = n > 1800 ? 'warn' : 'muted'; }
}
function anTpl(i){
  const el = document.getElementById('an-text');
  el.value = AN_TPL[i] || '';
  anCount();
  el.focus();
}
async function anRetry(id){
  try { await anPost('/api/announce/retry', {id}); toast('已重新排队，30 秒后发送'); setTimeout(()=>location.reload(), 1200); }
  catch(e){ alert('重试失败：'+e.message); }
}
"""


def _shell(status, snap: dict, tab: str, body: str) -> str:
    nav = "".join(
        f'<a class="{"active" if key == tab else ""}" href="/?tab={key}">{label}<span class="dot"></span></a>'
        for key, label in TABS
    )
    title, subtitle = TITLES.get(tab, TITLES["overview"])
    paused = bool(snap.get("gateway_paused"))
    if paused:
        gw = '<span class="pill warn">网关已停</span>'
    elif snap.get("gateway_ready"):
        gw = '<span class="pill ok">网关在线</span>'
    else:
        gw = '<span class="pill off">网关离线</span>'
    gw_action = (
        f'<button type="button" class="gw-switch{" on" if not paused else ""}"'
        f' data-paused="{1 if paused else 0}" onclick="gatewayToggle(this)"'
        f' title="{"启动网关" if paused else "停止网关"}"'
        f' aria-label="{"启动网关" if paused else "停止网关"}"><span></span></button>'
    )
    model = snap.get("model") or {}
    chain_n = len(model.get("chain") or []) if isinstance(model.get("chain"), list) else 0
    chain_tip = " → ".join(
        f"{x.get('provider') or '-'}/{x.get('model') or '-'}"
        for x in (model.get("chain") or [])[:6]
        if isinstance(x, dict)
    )
    if not model:
        model_pill = '<span class="pill off">模型状态未知</span>'
    elif not model.get("configured"):
        model_pill = '<span class="pill warn">模型未配置 · 文档兜底</span>'
    elif model.get("healthy"):
        model_pill = f'<span class="pill ok" title="{html.escape(chain_tip)}">模型正常{f" · 链路 {chain_n} 级" if chain_n else ""}</span>'
    else:
        model_pill = f'<span class="pill warn" title="{html.escape(chain_tip)}">模型冷却 {int(model.get("cooldown_sec") or 0)}s · 文档兜底</span>'
    ostats = snap.get("outbox") or {}
    opending = int(ostats.get("pending") or 0)
    odead = int(ostats.get("dead") or 0)
    if odead:
        outbox_pill = f'<span class="pill err">补发死信 {odead}</span>'
    elif opending:
        outbox_pill = f'<span class="pill warn">待补发 {opending}</span>'
    else:
        outbox_pill = '<span class="pill ok">补发队列空</span>'
    today_data = snap.get("today") or {}
    last_age = snap.get("last_event_age_sec")
    last_txt = f"{last_age}s 前" if last_age is not None else "尚无"
    tasks = (snap.get("tasks") or {}).get("active") or []
    strip = (
        '<div class="statusbar" style="display:flex;flex-wrap:wrap;align-items:center;gap:8px;margin:-4px 0 14px">'
        + gw
        + model_pill
        + outbox_pill
        + f'<span class="pill {"ok" if today_data.get("total") else "off"}">今日问答 {int(today_data.get("total") or 0)}</span>'
        + f'<span class="pill off">最近事件 {html.escape(last_txt)}</span>'
        + (f'<span class="pill warn">进行中任务 {len(tasks)}</span>' if tasks else "")
        + f'<span class="muted" style="font-size:12px">运行 {html.escape(_uptime(int(snap.get("uptime_sec") or 0)))}</span>'
        + '<a class="btn ghost sm" style="margin-left:auto" href="/?tab=insights">打开智能运营</a>'
        + "</div>"
    )
    return f"""<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>{html.escape(title)} · MeowBot 控制台</title>
<style>{CSS}</style></head><body>
<div class="app">
  <aside class="side">
    <div class="brand"><span class="logo">M</span><div><b>MeowBot 控制台</b><small>v{html.escape(str(snap.get("version", "")))}</small></div></div>
    <nav class="sidenav">{nav}</nav>
    <div class="sidefoot">
      <div class="gwrow">{gw}{gw_action}</div>
      <span>文档 {snap.get("docs", 0)} 篇 / {snap.get("chunks", 0)} 块</span>
      <span>群白名单 {snap.get("allowlist_groups", 0)} 个</span>
      <form method="post" action="/logout" style="margin:0"><button class="btn ghost sm">退出登录</button></form>
    </div>
  </aside>
  <main class="main">
    <div class="page-head">
      <div><h1>{html.escape(title)}</h1><p>{html.escape(subtitle)}</p></div>
      <div class="actions"><a class="btn ghost" href="/?tab={tab}">刷新</a></div>
    </div>
    {strip}
    {body}
  </main>
</div>
<div id="cmdk" class="cmdk" onclick="if(event.target===this)cmdkClose()">
  <div class="cmdk-box">
    <input id="cmdk-input" class="txt" placeholder="搜索问答 / 未命中 / FAQ / 日志（Ctrl/⌘ + K）" oninput="cmdkRun(this.value)">
    <div id="cmdk-body" class="cmdk-body"><p class="muted">输入至少 1 个字开始搜索。</p></div>
  </div>
</div>
<div id="mask" class="mask" onclick="if(event.target===this)drawerClose()">
  <aside class="drawer">
    <div class="drawer-head"><b id="drawer-title">详情</b><button class="btn ghost sm" onclick="drawerClose()">关闭</button></div>
    <div id="drawer-body" class="drawer-body"></div>
  </aside>
</div>
<div id="toast" style="position:fixed;left:50%;bottom:28px;transform:translateX(-50%);background:#0f2f2c;
  border:1px solid var(--accent);color:var(--accent);padding:6px 14px;border-radius:999px;font-size:12px;
  opacity:0;pointer-events:none;transition:opacity .2s;z-index:80" class="toast"></div>
<style>#toast.show{{opacity:1}}</style>
<script>{PAGE_JS}</script>
</body></html>"""


def _qa_toolbar(params: dict, total: int, shown: int, groups: list[str]) -> str:
    def opt(value, label, current):
        return f'<option value="{html.escape(value)}" {"selected" if value == current else ""}>{html.escape(label)}</option>'

    group = params.get("group", "")
    status = params.get("status", "")
    days = params.get("days", "")
    sort = params.get("sort", "")
    has_image = params.get("has_image", "")
    has_feedback = params.get("has_feedback", "")
    group_opts = opt("", "全部群", group) + "".join(
        opt(g, _group_name(g), group) for g in groups
    )
    status_opts = opt("", "全部状态", status) + "".join(
        opt(key, label[0], status) for key, label in STATUS_LABEL.items()
    )
    day_opts = opt("", "全部时间", days) + opt("1", "今天", days) + opt("3", "近 3 天", days) + opt("7", "近 7 天", days)
    sort_opts = opt("", "按时间", sort) + opt("slow", "按耗时", sort) + opt("score", "检索分低→高", sort)
    image_opts = opt("", "全部形态", has_image) + opt("1", "只看图片", has_image)
    fb_opts = opt("", "全部反馈", has_feedback) + opt("1", "有赞/踩", has_feedback)
    qs = urlencode(
        {k: v for k, v in {**params, "tab": "qa", "export": "csv"}.items() if v}
    )
    return f"""
    <form class="toolbar" method="get" action="/">
      <input type="hidden" name="tab" value="qa">
      <input type="search" name="q" class="grow" value="{html.escape(params.get('q', ''))}" placeholder="搜问题 / 回答 / 命中文档">
      <select name="group">{group_opts}</select>
      <select name="status">{status_opts}</select>
      <select name="days">{day_opts}</select>
      <select name="sort">{sort_opts}</select>
      <select name="has_image">{image_opts}</select>
      <select name="has_feedback">{fb_opts}</select>
      <button class="btn" type="submit">筛选</button>
      <a class="btn ghost" href="/api/export/interactions?{qs}">导出 CSV</a>
      <a class="btn ghost" href="/?tab=qa">重置</a>
      <span class="count">共 {total} 条 · 显示 {shown} 条</span>
    </form>"""


def _qa_rows(items: list[dict], status=None) -> str:
    if not items:
        return '<div class="empty">没有符合条件的问答记录</div>'
    out = []
    for it in items:
        thumb = ""
        if it.get("card_path") and Path(it["card_path"]).name:
            thumb = f'<img class="thumb" src="/card/{quote(Path(it["card_path"]).name)}" loading="lazy" alt="">'
        meta = []
        if it.get("tools"):
            meta.append(f'工具 {html.escape(it["tools"])}')
        if it.get("top"):
            meta.append(f'命中 {html.escape(it["top"])}')
        if it.get("total_ms"):
            meta.append(f'{it["total_ms"] / 1000:.1f}s')
        if it.get("top_score"):
            meta.append(f'score {it["top_score"]:.1f}')
        if it.get("docs"):
            meta.append(f'{it["docs"]} 篇文档')
        if it.get("images"):
            meta.append(f'图 {it["images"]}')
        if it.get("quote"):
            meta.append(f'引用 {html.escape(it["quote"])}')
        answer = (it.get("answer") or "").strip()
        preview = _q(answer, 200) if answer else '<span class="muted">（未记录回答）</span>'
        out.append(
            f'<div class="row-card clickable{" noimg" if not thumb else ""}" onclick="openDetail({it["id"]})">'
            f"{thumb}"
            '<div style="min-width:0">'
            f'<div class="rmeta"><span class="when">{_ts(it["ts"])}</span>'
            f'<span class="grp">{html.escape(_group_name(it["group"]))}</span>{_badge(it["status"])}'
            f'<span>{html.escape(_delivery(it["delivery"]))}</span>'
            f'<span class="tail">用户 {html.escape(_member_tag(status, it["group"], it["user"]))}</span></div>'
            f'<div class="rq">{_q(it["question"], 160)}</div>'
            f'<div class="ra">{preview}</div>'
            + (f'<div class="rfoot">{"".join(f"<span>{m}</span>" for m in meta)}</div>' if meta else "")
            + "</div></div>"
        )
    return f'<div class="rows">{"".join(out)}</div>'


def _pager(params: dict, tab: str, offset: int, limit: int, total: int) -> str:
    if total <= limit and offset == 0:
        return ""
    prev_link = _link(tab, **{**params, "offset": max(0, offset - limit)}) if offset > 0 else ""
    next_link = _link(tab, **{**params, "offset": offset + limit}) if offset + limit < total else ""
    prev = f'<a class="btn ghost sm" href="{prev_link}">← 上一页</a>' if prev_link else '<span class="btn ghost sm" style="opacity:.4">← 上一页</span>'
    nxt = f'<a class="btn ghost sm" href="{next_link}">下一页 →</a>' if next_link else '<span class="btn ghost sm" style="opacity:.4">下一页 →</span>'
    page_no = offset // limit + 1
    page_all = (total + limit - 1) // limit
    return f'<div class="pager">{prev}<span>{page_no} / {page_all}</span>{nxt}</div>'


def _auto_toolbar(params: dict, groups: list[str], total: int) -> str:
    def opt(value, label, current):
        return f'<option value="{html.escape(value)}" {"selected" if value == current else ""}>{html.escape(label)}</option>'

    group = params.get("group", "")
    action = params.get("action", "")
    group_opts = opt("", "全部群", group) + "".join(opt(g, _group_name(g), group) for g in groups)
    action_opts = opt("", "全部判定", action) + "".join(
        opt(key, label[0], action) for key, label in AUTO_ACTION_LABEL.items()
    )
    return f"""
    <form class="toolbar" method="get" action="/">
      <input type="hidden" name="tab" value="auto">
      <input type="search" name="q" class="grow" value="{html.escape(params.get('q', ''))}" placeholder="搜群友消息 / 回答">
      <select name="group">{group_opts}</select>
      <select name="action">{action_opts}</select>
      <button class="btn" type="submit">筛选</button>
      <a class="btn ghost" href="/?tab=auto">重置</a>
      <span class="count">共 {total} 条 · 显示最近 {min(total, 80)} 条</span>
    </form>"""


def _auto_rows(items: list[dict], status=None) -> str:
    if not items:
        return '<div class="empty">还没有自动答决策</div>'
    out = []
    for item in items:
        label, tone = AUTO_ACTION_LABEL.get(item["action"], (item["action"], "muted"))
        reason = AUTO_REASON_LABEL.get(item["reason"], item["reason"] or "-")
        meta = []
        if item.get("score"):
            meta.append(f'score {item["score"]:.1f}')
        if item.get("docs"):
            meta.append(f'{item["docs"]} 篇文档')
        if item.get("delay"):
            meta.append(f'延迟 {item["delay"]}s')
        if item.get("admin"):
            meta.append("@管理员")
        if item.get("delivery"):
            meta.append(_delivery(item["delivery"]))
        answer = (item.get("answer") or "").strip()
        preview = _q(answer, 200) if answer else '<span class="muted">（未记录回答）</span>'
        out.append(
            f'<div class="row-card clickable noimg" onclick="openAuto({item["id"]})">'
            '<div style="min-width:0">'
            f'<div class="rmeta"><span class="when">{_ts(item["ts"])}</span>'
            f'<span class="grp">{html.escape(_group_name(item["group"]))}</span>'
            f'<span class="badge {tone}">{html.escape(str(label))}</span><span>{html.escape(str(reason))}</span>'
            f'<span class="tail">用户 {html.escape(_member_tag(status, item["group"], item["user"]))}</span></div>'
            f'<div class="rq">{_q(item["question"], 160)}</div>'
            f'<div class="ra">{preview}</div>'
            + (f'<div class="rfoot">{"".join(f"<span>{m}</span>" for m in meta)}</div>' if meta else "")
            + "</div></div>"
        )
    return f'<div class="rows">{"".join(out)}</div>'


def render_page(status, tab: str = "overview", params: dict | None = None) -> str:
    params = params or {}
    snap = status.snapshot()
    today = snap.get("today") or {}
    quote_stats = snap.get("quote") or {}
    feedback = snap.get("feedback") or {}
    unanswered = snap.get("unanswered") or {}
    auto_stats = snap.get("auto") or {}
    announce_stats = snap.get("announce") or {}
    qa = ""
    auto = ""

    if tab not in dict(TABS):
        tab = "overview"

    known = (
        status.settings.known_groups()
        if status.settings is not None
        else list(getattr(status.config, "group_allowlist", []) or [])
    )

    def kpis(items, cls=""):
        return f'<div class="kpis {cls}">' + "".join(
            f'<div class="kpi"><div class="k">{html.escape(k)}</div><div class="v">{v}</div></div>'
            for k, v in items
        ) + "</div>"

    today_start = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
    trend = (
        status.interactions.trend(24) if status.interactions is not None else []
    )
    trend_days = (
        status.interactions.trend_days(7) if status.interactions is not None else []
    )
    p95 = status.interactions.percentile(today_start, 95) if status.interactions is not None else 0
    max_hour = max([row["total"] for row in trend] or [1]) or 1
    trend_html = "".join(
        f'<a class="bar" href="/?tab=qa&since={row["hour"] * 3600}&until={(row["hour"] + 1) * 3600}"'
        f' style="height:{max(3, int(row["total"] / max_hour * 86))}%"'
        f' title="{row["label"]}：{row["total"]} 条（命中 {row["llm"]} / 未命中 {row["no_hit"]}）">'
        + (f'<span>{row["label"][:2]}</span>' if idx % 4 == 0 else "")
        + "</a>"
        for idx, row in enumerate(trend)
    )
    max_day = max([row["total"] for row in trend_days] or [1]) or 1

    def _day_link(day: str) -> str:
        try:
            start = time.mktime(time.strptime(day, "%Y-%m-%d"))
        except ValueError:
            return "/?tab=qa"
        return f"/?tab=qa&since={int(start)}&until={int(start + 86400)}"

    week_html = "".join(
        f'<a class="bar{" b" if row["no_hit"] else ""}" href="{_day_link(row["day"])}"'
        f' style="height:{max(4, int(row["total"] / max_day * 50))}px"'
        f' title="{row["day"]}：{row["total"]} 条，未命中 {row["no_hit"]}"></a>'
        for row in trend_days
    )
    todo_items = []
    if unanswered.get("queued"):
        todo_items.append(
            f'待提 issue <b>{unanswered["queued"]}</b> <a class="btn ghost sm" href="/?tab=miss">去处理</a>'
        )
    if announce_stats.get("failed"):
        todo_items.append(
            f'群发失败 <b>{announce_stats["failed"]}</b> <a class="btn ghost sm" href="/?tab=announce">查看</a>'
        )
    if feedback.get("down"):
        todo_items.append(
            f'累计差评 <b>{feedback["down"]}</b> <a class="btn ghost sm" href="/?tab=feedback">看原因</a>'
        )
    pending_auto = auto_stats.get("pending") or 0
    if pending_auto:
        todo_items.append(f'自动答待发 <b>{pending_auto}</b> <a class="btn ghost sm" href="/?tab=auto">查看</a>')
    if not today.get("total"):
        todo_items.append('今天还没有问答；用群里 @ 一次做冒烟')
    setup_items = []
    try:
        llm_ready = bool(getattr(status.config, "llm_api_key", "")) or bool(
            status.settings.value("llm_config") if status.settings is not None else ""
        )
    except Exception:
        llm_ready = False
    if not llm_ready:
        setup_items.append(("配置模型", "填 LLM 提供商与模型，或先放 .env 的 key", "/?tab=settings"))
    if not status.docs:
        setup_items.append(("导入文档", "检查 QQBOT_DOCS_ROOT 是否指向 site/docs", "/?tab=system"))
    if not known:
        setup_items.append(("选择答疑群", "至少加入一个群白名单，否则不会回复", "/?tab=settings"))
    if not snap.get("gateway_ready"):
        setup_items.append(("等待网关", "机器人未连上 QQ 网关，先看日志", "/?tab=log"))
    setup_html = ""
    if setup_items:
        setup_html = (
            '<div class="panel"><div class="panel-head"><div><h2>开始使用</h2>'
            "<p>这些项没配好时，群里的表现会像“机器人不在”。</p></div></div>"
            '<div class="todo setup">'
            + "".join(
                f'<div class="row"><b>{idx}. {html.escape(name)}</b>'
                f'<span class="muted">{html.escape(desc)}</span>'
                f'<a class="btn ghost sm" href="{href}">去配置</a></div>'
                for idx, (name, desc, href) in enumerate(setup_items, 1)
            )
            + "</div></div>"
        )
    overview = (
        setup_html
        + kpis([
            ("网关", '<span class="ok">在线</span>' if snap["gateway_ready"] else '<span class="err">离线</span>'),
            ("今日问答", f'{today.get("total", 0)} <small>条</small>'),
            ("平均耗时", f'{(today.get("avg_ms") or 0) / 1000:.1f}s' if today.get("avg_ms") else "-"),
            ("p95 耗时", f"{p95 / 1000:.1f}s" if p95 else "-"),
            ("图片回复", f'{today.get("images", 0)} <small>条</small>'),
            ("好评率", "-" if feedback.get("rate") is None else f'{feedback["rate"]:.0%}'),
            ("未命中", f'{unanswered.get("total", 0)} <small>草稿 {(unanswered.get("draft") or 0) + (unanswered.get("queued") or 0)}</small>'),
            ("引用解析", f'命中 {quote_stats.get("hit", 0)} / 未命中 {quote_stats.get("miss", 0)}'),
        ], "k4")
        + '<div class="panel"><div class="panel-head"><div><h2>24 小时走势</h2>'
        '<p>柱高=每小时问答条数；悬停看命中/未命中。</p></div>'
        f'<div class="panel-actions"><span class="tag">近 7 天</span><div class="spark">{week_html}</div></div></div>'
        + (
            f'<div class="trend-wrap"><div class="trend">{trend_html}</div></div>'
            if any(row["total"] for row in trend)
            else '<p class="trend-empty">今天还没有问答数据；群里 @ 一次就能看到走势。</p>'
        )
        + '</div>'
        + '<div class="panel"><div class="panel-head"><div><h2>需要处理</h2>'
        '<p>按影响排序；点按钮直达对应页面。</p></div></div><div class="todo">'
        + ("".join(f'<div class="row">{item}</div>' for item in todo_items) or '<div class="row muted">没有待办，挺好</div>')
        + "</div></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>状态分布（今日）</h2>'
        '<p>每次触发最后落在哪个状态。</p></div></div><div class="tags">'
        + ("".join(f'<span class="tag">{html.escape(STATUS_LABEL.get(str(k), (str(k), ""))[0])}: {v}</span>' for k, v in sorted((today.get("statuses") or {}).items())) or '<span class="muted">暂无</span>')
        + "</div></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>最近问答</h2>'
        '<p>点任意一行看完整回答与命中文档。</p></div>'
        f'<div class="panel-actions"><a class="btn ghost sm" href="/?tab=qa">查看全部</a></div></div>'
        + _qa_rows(status.interactions.recent(5) if status.interactions is not None else [], status)
        + "</div>"
    )

    if tab == "qa":
        if status.interactions is None:
            qa = '<div class="empty">问答流水未启用</div>'
        else:
            q = (params.get("q") or "").strip()
            group = (params.get("group") or "").strip()
            status_f = (params.get("status") or "").strip()
            days = (params.get("days") or "").strip()
            since = 0.0
            if days in ("1", "3", "7"):
                since = time.time() - (int(days) - 1) * 86400
                if days == "1":
                    since = time.mktime(time.localtime()[:3] + (0, 0, 0, 0, 0, -1))
            try:
                if params.get("since"):
                    since = float(params.get("since"))
                until = float(params.get("until") or 0)
            except ValueError:
                until = 0.0
            limit = 30
            try:
                offset = max(0, int(params.get("offset") or 0))
            except ValueError:
                offset = 0
            has_image = params.get("has_image") == "1"
            reply_ids = None
            if params.get("has_feedback") == "1":
                reply_ids = (
                    status.feedback_store.voted_reply_ids()
                    if status.feedback_store is not None
                    else []
                )
            total = status.interactions.count(
                q=q, group=group, status=status_f, since=since, until=until,
                has_image=has_image, reply_ids=reply_ids,
            )
            items = status.interactions.query(
                limit=limit, offset=offset, q=q, group=group, status=status_f, since=since,
                until=until, sort=params.get("sort") or "time", has_image=has_image,
                reply_ids=reply_ids,
            )
            qa = (
                _qa_toolbar(params, total, len(items), known)
                + _qa_rows(items, status)
                + _pager(params, "qa", offset, limit, total)
            )

    if tab == "auto":
        mode_rows = []
        if status.auto is not None:
            for item in status.auto.group_modes():
                mode = MODE_LABEL.get(item.get("effective", item["mode"]), item["mode"])
                if not item.get("whitelisted", True):
                    mode = "关闭（白名单外）"
                tone = "ok" if item.get("effective") == "on" else ("warn" if item.get("effective") == "shadow" else "muted")
                mode_rows.append(
                    "<tr><td>{}</td><td><span class=\"badge {}\">{}</span></td><td>{}</td><td>{}</td><td>{}</td></tr>".format(
                        html.escape(_group_name(item["group"])),
                        tone, html.escape(str(mode)),
                        item["today_sent"], item["overrides"],
                        html.escape((item["owner"] or "-")[-6:]),
                    )
                )
        q = (params.get("q") or "").strip()
        group = (params.get("group") or "").strip()
        action = (params.get("action") or "").strip()
        try:
            auto_offset = max(0, int(params.get("offset") or 0))
        except ValueError:
            auto_offset = 0
        auto_limit = 40
        items = (
            status.auto.decisions.query(
                limit=auto_limit, offset=auto_offset, group=group, action=action, q=q
            )
            if status.auto is not None
            else []
        )
        total = (
            status.auto.decisions.count(group=group, action=action, q=q)
            if status.auto is not None
            else 0
        )
        funnel = (
            status.auto.decisions.funnel(group=group, since=time.time() - 7 * 86400)
            if status.auto is not None
            else {"actions": {}, "reasons": []}
        )
        acts = funnel.get("actions") or {}
        acts_total = sum(int(v or 0) for v in acts.values())
        funnel_html = (
            '<div class="funnel">'
            + "".join(
                f'<div class="step"><b>{acts_total if key == "total" else acts.get(key, 0)}</b><small>{label}</small></div>'
                for key, label in [
                    ("total", "判定总数"),
                    ("sent", "实答"),
                    ("shadow", "影子会答"),
                    ("cancelled", "取消"),
                    ("skipped", "跳过"),
                    ("blocked", "限额拦截"),
                    ("filtered", "不像问题"),
                ]
            )
            + "</div>"
        )
        reason_html = "".join(
            f'<span class="tag">{html.escape(AUTO_REASON_LABEL.get(row["reason"], row["reason"] or "-"))}: {row["count"]}</span>'
            for row in (funnel.get("reasons") or [])[:10]
        )
        auto_body = (
            kpis([
                ("今日判定", str(auto_stats.get("total", 0))),
                ("实答", str(auto_stats.get("sent", 0))),
                ("影子会答", str(auto_stats.get("shadow", 0))),
                ("取消", str(auto_stats.get("cancelled", 0))),
                ("跳过", str(auto_stats.get("skipped", 0))),
                ("限额拦截", str(auto_stats.get("blocked", 0))),
                ("欢迎回复", str(auto_stats.get("welcome_sent", 0))),
                ("待发", str(auto_stats.get("pending", 0))),
            ])
            + '<div class="panel"><div class="panel-head"><div><h2>近 7 天漏斗</h2>'
            '<p>从候选到实答每一步损耗；下面是跳过/取消原因分布。</p></div></div>'
            + funnel_html
            + (f'<div class="tags" style="margin-top:10px">{reason_html}</div>' if reason_html else "")
            + "</div>"
            + '<div class="panel"><div class="panel-head"><div><h2>本群模式</h2>'
            '<p>影子只记录不发送；「白名单外」完全不跑。群内命令：@MeowBot 自动答 状态 / 开 / 关 / 延迟 120</p></div></div>'
            "<table><tr><th>群</th><th>模式</th><th>今日实答</th><th>覆盖项</th><th>群主</th></tr>"
            + ("".join(mode_rows) or '<tr><td colspan=5 class="muted">暂无</td></tr>')
            + "</table></div>"
            + '<div class="panel"><div class="panel-head"><div><h2>最近决策</h2>'
            '<p>点一行看这次到底答了什么、为什么跳过。</p></div></div>'
            + _auto_toolbar(params, known, total)
            + _auto_rows(items, status)
            + _pager(params, "auto", auto_offset, auto_limit, total)
            + "</div>"
        )
        auto = auto_body

    # 未命中
    miss_rows = []
    miss_stats = status.miss_store.stats() if status.miss_store is not None else {}
    miss_order = params.get("order") or "recent"
    show_ignored = params.get("ignored") == "1"
    if status.miss_store is not None:
        for item in status.miss_store.recent(100, order=miss_order, include_ignored=show_ignored):
            state = {"draft": "草稿", "queued": "待提", "reported": "已提", "failed": "失败"}.get(item["state"], item["state"])
            if item.get("issue_url"):
                state = f'<a href="{html.escape(item["issue_url"])}">#{item.get("issue_no") or ""}</a>'
            if item.get("ignored"):
                state = '<span class="muted">已忽略</span>'
            norm = item.get("norm", "")
            actions = (
                f'<button class="btn sm" onclick="missView({html.escape(repr(norm))})">查看草稿</button> '
                f'<a class="btn ghost sm" href="{_link("qa", q=item["question"][:40])}">搜问答</a> '
                + (
                    f'<button class="btn ghost sm" onclick="missAct(\'ignore\',{html.escape(repr(norm))},this,{"false" if item.get("ignored") else "true"})">'
                    + ("恢复" if item.get("ignored") else "忽略")
                    + "</button>"
                )
            )
            miss_rows.append(
                "<tr{}><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>".format(
                    ' class="muted"' if item.get("ignored") else "",
                    _ts(item["ts"]),
                    _q(item["question"], 120),
                    html.escape(item["status"]),
                    item["count"],
                    state,
                    actions,
                )
            )
    miss_clusters = status.miss_store.clusters(8) if status.miss_store is not None else []
    cluster_html = (
        '<div class="panel"><div class="panel-head"><div><h2>缺口聚类</h2>'
        "<p>按高频词把未命中归成几类，优先补出现最多的那类文档。</p></div></div>"
        + (
            "".join(
                '<div class="row" style="align-items:flex-start"><b style="min-width:80px">{}</b>'
                "<div><span class=\"muted\">共 {} 次</span><br>{}</div></div>".format(
                    html.escape(c["term"]),
                    c["count"],
                    "<br>".join(_q(q, 80) for q in c["questions"]),
                )
                for c in miss_clusters
            )
            or '<div class="muted">暂无可聚类的未命中</div>'
        )
        + "</div>"
    )
    miss = (
        kpis([
            ("累计未命中", str(miss_stats.get("total", 0))),
            ("草稿待审", str((miss_stats.get("draft") or 0) + (miss_stats.get("queued") or 0))),
            ("已提", str(miss_stats.get("reported", 0))),
            ("失败", str(miss_stats.get("failed", 0))),
            ("已忽略", str(miss_stats.get("ignored", 0))),
        ])
        + '<div class="panel"><div class="panel-head"><div><h2>文档没答上的问题</h2>'
        '<p>7 天内同问去重；未命中自动生成带上下文的 issue 草稿（不提交），点「查看草稿」确认后再提到 GitHub。</p></div>'
        '<div class="panel-actions">'
        '<a class="btn ghost sm" href="/?tab=miss&order=count">按次数</a>'
        '<a class="btn ghost sm" href="/?tab=miss&order=recent">按时间</a>'
        f'<a class="btn ghost sm" href="/?tab=miss&ignored={0 if show_ignored else 1}">{"隐藏忽略" if show_ignored else "显示忽略"}</a>'
        '<button class="btn sm" onclick="missDraftAll(this)">补全全部草稿</button>'
        "</div></div>"
        "<table class=\"compact\"><tr><th>时间</th><th>问题</th><th>状态</th><th>次数</th><th>issue</th><th>操作</th></tr>"
        + ("".join(miss_rows) or '<tr><td colspan=6 class="muted">暂无</td></tr>')
        + "</table></div>"
        + cluster_html
    )

    # 反馈
    vote_rows = []
    if status.feedback_store is not None:
        for item in status.feedback_store.recent(30):
            iid = None
            if status.interactions is not None and item.get("group") and item.get("bot_msg_id"):
                iid = status.interactions.by_reply(item["group"], item["bot_msg_id"])
            action = (
                f'<button class="btn ghost sm" onclick="openDetail({iid})">查看对话</button>'
                if iid else '<span class="muted">无关联记录</span>'
            )
            vote_rows.append(
                '<tr class="{}"><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>'.format(
                    "clickable" if iid else "",
                    _ts(item["ts"]),
                    "👍 赞" if item["vote"] == "up" else "👎 踩",
                    html.escape(_group_name(item.get("group", ""))),
                    _q(item["question"], 120),
                    html.escape(item.get("reason") or "-"),
                    action,
                )
            )
    worst = status.feedback_store.worst(5) if status.feedback_store is not None else []
    reason_stats = (
        status.feedback_store.reasons(8) if status.feedback_store is not None else []
    )
    rate_text = "-" if feedback.get("rate") is None else f"{feedback['rate']:.0%}"
    review_items = (
        status.feedback_store.review_queue(20) if status.feedback_store is not None else []
    )
    review_rows = "".join(
        "<tr><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>".format(
            time.strftime("%m-%d %H:%M", time.localtime(r["ts"])),
            html.escape(str(r["group"])[-6:]),
            _q(r["question"], 80) or "-",
            html.escape(r["reason"] or "未归因"),
            {"done": "已处置", "ignored": "已忽略"}.get(r["state"], "待处理"),
            '<button class="btn ghost sm" data-group="{}" data-mid="{}" data-voter="{}"'
            ' onclick="reviewVote(this,\'done\')">已处置</button> '
            '<button class="btn ghost sm" data-group="{}" data-mid="{}" data-voter="{}"'
            ' onclick="reviewVote(this,\'ignored\')">忽略</button>'.format(
                html.escape(r["group"], quote=True),
                html.escape(r["bot_msg_id"], quote=True),
                html.escape(r["voter"], quote=True),
                html.escape(r["group"], quote=True),
                html.escape(r["bot_msg_id"], quote=True),
                html.escape(r["voter"], quote=True),
            ),
        )
        for r in review_items
    )
    feedback_section = (
        kpis([("好评率", rate_text), ("赞", str(feedback.get("up", 0))), ("踩", str(feedback.get("down", 0))), ("已记录回答", str(feedback.get("answered", 0)))])
        + '<div class="panel"><div class="panel-head"><div><h2>差评复核</h2>'
        '<p>按原因和处理状态过一遍：确认是文档缺内容就补文档，是答偏了就改检索/提示。</p></div></div>'
        "<table><tr><th>时间</th><th>群</th><th>问题</th><th>原因</th><th>状态</th><th>处理</th></tr>"
        + (review_rows or '<tr><td colspan=6 class="muted">暂无差评</td></tr>')
        + "</table></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>差评原因</h2>'
        '<p>群友点 👎 后回 1-4 归因；用来决定先补哪块文档。</p></div></div><div class="tags">'
        + (
            "".join(
                f'<span class="tag">{html.escape(r["reason"])}: {r["count"]}</span>'
                for r in reason_stats
            )
            or '<span class="muted">还没有归因数据</span>'
        )
        + "</div></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>最近评价</h2><p>点「查看对话」回到那次问答的完整上下文。</p></div></div>'
        "<table><tr><th>时间</th><th>票</th><th>群</th><th>问题</th><th>原因</th><th></th></tr>"
        + ("".join(vote_rows) or '<tr><td colspan=6 class="muted">暂无</td></tr>')
        + "</table></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>差评最多的问题</h2><p>用来决定补哪块文档。</p></div></div>'
        "<table><tr><th>问题</th><th>踩</th></tr>"
        + (
            "".join(
                f'<tr><td><a href="{_link("qa", q=w["question"][:40])}">{_q(w["question"], 120)}</a></td><td>{w["down"]}</td></tr>'
                for w in worst
            )
            or '<tr><td colspan=2 class="muted">暂无</td></tr>'
        )
        + "</table></div>"
    )

    # 群发
    if status.announce is not None:
        groups = (
            status.settings.known_groups()
            if status.settings is not None
            else list(status.config.group_allowlist)
        )
        group_boxes = "".join(
            f'<label class="chk"><input type="checkbox" name="an-group" value="{html.escape(g)}"> {html.escape(_group_name(g))}</label>'
            for g in groups
        )
        member_opts = ""
        if status.members is not None:
            for g in groups:
                items = status.members.list(g, limit=500)
                labels = "".join(
                    f'<button type="button" class="msel-opt" '
                    f'data-group="{html.escape(g)}" data-member="{html.escape(item["member"])}" '
                    f'onclick="anMselPick(this,event)">'
                    f'{html.escape(item["alias"] or "用户 " + item["member"][-6:])}</button>'
                    for item in items
                )
                if not labels:
                    labels = '<div class="muted" style="font-size:12px;padding:6px 8px">本群名册为空：等群友发言后刷新</div>'
                member_opts += (
                    f'<div data-member-group="{html.escape(g)}" style="display:none">'
                    f'<div class="msel-glabel">{html.escape(_group_name(g))}</div>'
                    f'{labels}</div>'
                )
        status_label = {
            "scheduled": "待发",
            "sending": "发送中",
            "sent": "已发",
            "failed": "失败",
            "cancelled": "已取消",
        }
        hist_rows = []
        for item in status.announce.recent(50):
            cancel = (
                f'<button class="btn ghost sm" onclick="anCancel({item["id"]})">取消</button>'
                if item["status"] == "scheduled"
                else ""
            )
            retry = (
                f'<button class="btn sm" onclick="anRetry({item["id"]})">重试</button>'
                if item["status"] in ("failed", "cancelled")
                else ""
            )
            hist_rows.append(
                "<tr><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td>"
                "<td>{}</td><td>{}</td><td>{}</td></tr>".format(
                    _ts(item["created_ts"]),
                    html.escape(_group_name(item["group"])),
                    _q(item["text"], 100),
                    ("卡片" if item.get("image_mode") == "card" else "图") if item["image_path"] else "-",
                    "@all" if item["at_all"] else "-",
                    f'{len(item.get("mentions") or [])} 人' if item.get("mentions") else "-",
                    html.escape(status_label.get(item["status"], item["status"])),
                    html.escape(item["error"] or "") + (" " + cancel + retry if (cancel or retry) else ""),
                )
            )
        announce_section = f"""
    <div class="panel">
      <div class="panel-head"><div><h2>主动群发</h2>
      <p>主动消息 20 条/分钟/群、1000 条/天/群；@全体每群每天 1 次，需群主授权；带链接需 ICP 白名单。</p></div></div>
      <div class="an-form">
        <div><div class="flabel muted" style="font-size:12px;margin-bottom:6px">发送到</div><div class="chks">{group_boxes}</div></div>
        <textarea id="an-text" rows="5" maxlength="2000" placeholder="要发到群里的文字；选图片时作为配文" oninput="anCount()"></textarea>
        <div class="frow">
          <span class="muted" style="font-size:11px">模板：</span>
          <button type="button" class="btn ghost sm" onclick="anTpl(0)">新版发布</button>
          <button type="button" class="btn ghost sm" onclick="anTpl(1)">维护提醒</button>
          <button type="button" class="btn ghost sm" onclick="anTpl(2)">求反馈</button>
          <span id="an-count" class="muted" style="font-size:11px;margin-left:auto">0 / 2000</span>
        </div>
        <div class="frow">
          <label><input type="radio" name="an-img" value="none" checked> 纯文本</label>
          <label><input type="radio" name="an-img" value="upload"> 上传图片</label>
          <label><input type="radio" name="an-img" value="card"> 自动卡片图</label>
          <input type="file" id="an-file" accept="image/png,image/jpeg" style="display:none">
        </div>
        <div class="frow">
          <label><input type="checkbox" id="an-atall"> @全体成员（每群每天 1 次）</label>
          <label>定时：<input type="datetime-local" id="an-when"></label>
        </div>
        <div class="frow" style="align-items:flex-start">
          <label style="min-width:120px">@群成员</label>
          <div id="an-member-dd" class="mdd">
            <div id="an-member-control" class="msel" onclick="anMselToggle(event)">
              <div id="an-member-tags" class="msel-tags">
                <span class="muted" style="font-size:12px">选择成员</span>
              </div>
            </div>
            <div id="an-member-menu" class="msel-menu" style="display:none">
              <div id="an-member-empty" class="muted" style="font-size:12px">先勾选“发送到”的群，这里只显示所选群的成员。</div>
              {member_opts}
            </div>
          </div>
          <span class="muted" style="font-size:11px">下拉里按群分组，可多选；纯文本不支持 @，系统自动改发 markdown。</span>
        </div>
        <div class="frow">
          <button class="btn" onclick="anPreview()">预览</button>
          <button class="btn primary" onclick="anSend()">发送</button>
          <span id="an-msg" class="muted"></span>
        </div>
        <div id="an-preview" class="preview"></div>
      </div>
    </div>
    <div class="panel">
      <div class="panel-head"><div><h2>最近群发</h2></div>
      <div class="panel-actions"><span class="tag">待发 {announce_stats.get("scheduled", 0)}</span>
      <span class="tag">已发 {announce_stats.get("sent", 0)}</span>
      <span class="tag">失败 {announce_stats.get("failed", 0)}</span></div></div>
      <table><tr><th>创建</th><th>群</th><th>内容</th><th>图</th><th>@all</th><th>@成员</th><th>状态</th><th>错误/操作</th></tr>
      {''.join(hist_rows) or '<tr><td colspan=8 class="muted">还没有群发记录</td></tr>'}
      </table>
    </div>
    <script>{ANNOUNCE_JS}</script>
    """
    else:
        announce_section = '<div class="empty">群发服务未启用</div>'

    # 日志
    rows, counts = _today_events(status.log_path)
    event_rows = []
    for item in rows:
        event_rows.append(
            "<tr><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td><td>{}</td></tr>".format(
                html.escape(str(item.get("ts", ""))[11:19]),
                html.escape(str(item.get("event", ""))),
                html.escape(str(item.get("status", ""))),
                html.escape(str(item.get("reason", "") or "")),
                html.escape(str(item.get("hits", ""))),
                html.escape(str(item.get("top", ""))),
            )
        )
    log_lines = _tail(status.log_path.with_suffix(".log"), 120)
    log_q = (params.get("q") or "").lower()
    log_level = (params.get("level") or "").upper()
    if log_q:
        log_lines = [line for line in log_lines if log_q in line.lower()]
    if log_level:
        log_lines = [
            line for line in log_lines if (" " + log_level + " ") in line or f"[{log_level}]" in line
        ]
    log_section = (
        '<div class="panel"><div class="panel-head"><div><h2>今日事件</h2></div></div><div class="tags">'
        + ("".join(f'<span class="tag">{html.escape(k)}: {v}</span>' for k, v in sorted(counts.items())) or '<span class="muted">暂无</span>')
        + "</div>"
        "<table><tr><th>时间</th><th>事件</th><th>状态</th><th>原因</th><th>命中</th><th>文档</th></tr>"
        + ("".join(event_rows) or '<tr><td colspan=6 class="muted">暂无</td></tr>')
        + "</table></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>进程日志</h2>'
        '<p>按关键词/级别过滤最后 120 行；下载拿完整文件。</p></div>'
        '<div class="panel-actions">'
        '<a class="btn ghost" href="/logs?download=1&lines=5000">下载日志</a></div></div>'
        '<form class="toolbar" method="get" action="/"><input type="hidden" name="tab" value="log">'
        f'<input type="search" name="q" class="grow" value="{html.escape(params.get("q", ""))}" placeholder="关键词，如 timeout / group= / ERROR">'
        '<select name="level">'
        f'<option value="" {"selected" if not log_level else ""}>全部级别</option>'
        f'<option value="ERROR" {"selected" if log_level == "ERROR" else ""}>ERROR</option>'
        f'<option value="WARNING" {"selected" if log_level == "WARNING" else ""}>WARNING</option>'
        f'<option value="INFO" {"selected" if log_level == "INFO" else ""}>INFO</option>'
        "</select>"
        '<button class="btn" type="submit">过滤</button></form>'
        '<pre class="dtext mono-wrap" style="max-height:420px;overflow:auto">'
        + html.escape("\n".join(log_lines) or "暂无日志")
        + "</pre></div>"
    )

    # 设置
    settings_section = (
        '<div class="settings">'
        '<div class="panel"><div class="panel-head"><div><h2>全局默认</h2>'
        '<p>.env 是默认值；这里保存后立即生效，不用重启。每群只存覆盖项。</p></div>'
        '<div class="panel-actions"><button class="btn primary" onclick="saveGlobal()">保存全局</button>'
        '<a class="btn ghost" href="/api/settings/export">导出 JSON</a>'
        '<label class="btn ghost" style="margin:0">导入<input type="file" accept="application/json" style="display:none" onchange="importConfig(this.files[0])"></label>'
        '<span id="g-msg" class="msg"></span></div></div>'
        '<div id="global-form"></div></div>'
        '<div class="panel"><div class="panel-head"><div><h2>本群覆盖</h2>'
        '<p>左侧选群；右侧只改需要覆盖的项，未覆盖的沿用全局。</p></div></div>'
        '<div class="md">'
        '<div id="glist" class="glist"></div>'
        '<div class="gdetail">'
        '<div class="ghead"><div><h3 id="g-title">-</h3>'
        '<div class="oid">openid：<span id="g-openid" class="mono"></span> '
        '<button type="button" class="copy" onclick="copyNode(\'g-openid\')">复制</button></div></div>'
        '<div class="gactions"><span id="g-wl" class="pill"></span><span id="g-mode" class="pill"></span>'
        '<button id="wl-add" class="btn sm" onclick="addWhitelist()" style="display:none">加入白名单</button>'
        '<button id="wl-del" class="btn sm danger" onclick="removeWhitelist()" style="display:none">移出白名单</button></div></div>'
        '<div class="gbody">'
        '<p id="wl-note" class="wl-note"></p>'
        '<div class="ownerbox"><span class="olabel">群主</span>'
        '<select id="owner-sel"></select>'
        '<button class="btn sm" onclick="saveOwner()">保存群主</button>'
        '<span id="owner-msg" class="msg"></span>'
        '<span class="hint muted" style="font-size:11px">群主可用群内命令改本群配置</span></div>'
        '<div id="group-form"></div>'
        '</div>'
        '<div class="gfoot"><button class="btn primary" onclick="saveGroup()">保存本群</button>'
        '<button class="btn" onclick="clearGroup()">清除本群覆盖</button>'
        '<span id="grp-msg" class="msg"></span></div>'
        '</div></div></div></div>'
        '<div class="panel"><div class="panel-head"><div><h2>最近变更</h2>'
        '<p>谁在什么时候改了什么；只记字段级差异，不记 API Key 以外的敏感值。</p></div>'
        '<div class="panel-actions"><button class="btn ghost sm" onclick="loadAudit()">刷新</button></div></div>'
        '<div id="audit-list" class="muted">加载中…</div></div>'
        f"<script>{SETTINGS_JS}</script>"
        if status.settings is not None
        else '<div class="empty">设置存储未启用</div>'
    )

    # 系统
    cfg = status.config
    system_section = (
        '<div class="panel"><div class="panel-head"><div><h2>运行配置（只读）</h2>'
        '<p>环境变量与当前进程看到的真实值。</p></div></div><div class="kv wide">'
        + "".join(
            f"<div><span>{html.escape(k)}</span><b>{html.escape(str(v))}</b></div>"
            for k, v in [
                ("appid", snap["appid"]),
                ("版本", f"v{snap['version']}"),
                ("文档", f"{snap['docs']} 篇 / {snap['chunks']} 块"),
                ("群白名单", snap["allowlist_groups"]),
                ("回答形态", getattr(cfg, "image_reply", "-")),
                ("卡片字体", getattr(cfg, "card_font", "-")),
                ("向量检索", "开" if getattr(cfg, "embed_enabled", False) else "关"),
                ("未命中提 issue", "开" if getattr(cfg, "issue_enabled", False) else "关"),
                ("语音转写", "已配置" if getattr(cfg, "asr_url", "") else "未配置"),
                ("引用缓存", f"{getattr(cfg, 'recent_ttl', 0) // 3600}h / {getattr(cfg, 'recent_max', 0)} 条"),
                ("发版通知", "开" if snap["notify_enabled"] else "关"),
                ("最近 Release", snap["last_release"] or "-"),
                ("已通知版本", snap["last_notified"] or "-"),
                ("最近轮询", f"{snap['last_poll_age_sec']}s 前" if snap["last_poll_age_sec"] is not None else "-"),
                ("最近事件", f"{snap['last_event']} / {snap['last_event_age_sec']}s 前" if snap["last_event"] else "-"),
                ("日志", str(status.log_path)),
            ]
        )
        + "</div>"
        + (f'<p class="err" style="margin-top:10px">{html.escape(snap["last_error"])}</p>' if snap["last_error"] else "")
        + "</div>"
        + '<div class="panel"><div class="panel-head"><div><h2>索引与存储</h2>'
        '<p>站点文档更新后：重建索引可立即生效；容器内是镜像副本，要长期生效需重建镜像或挂载只读卷。</p></div>'
        '<div class="panel-actions"><button class="btn" onclick="rebuildIndex(this)">重建索引</button>'
        '<button class="btn ghost" onclick="sysInfo()">刷新</button></div></div>'
        '<div id="sys-extra" class="muted">加载中…</div></div>'
        + '<div class="panel"><div class="panel-head"><div><h2>代码检索版本</h2>'
        '<p>bot 的代码检索目录指向最新 release-v* 发布版源码（不跟 main）；同步后会刷新文档索引。</p></div>'
        '<div class="panel-actions"><button class="btn" onclick="codeReleaseSync(this)">同步最新 release</button></div></div>'
        '<div id="code-release-box" class="muted">加载中…</div></div>'
    )

    # FAQ
    faq_obj = getattr(status, "faq", None)
    faq_items = faq_obj.list(200) if faq_obj else []
    faq_rows = "".join(
        '<tr><td>{}</td><td><a href="javascript:void(0)" onclick="faqView({})">{}</a></td>'
        "<td>{}</td><td>{}</td><td><button class=\"btn danger sm\" onclick=\"faqDel({},this)\">删除</button></td></tr>".format(
            _ts(item["ts"]),
            html.escape(repr(item["id"])),
            _q(item["title"], 100),
            html.escape(_group_name(item["group"]) if item["group"] else "-"),
            f'{item["size"]} 字',
            html.escape(repr(item["id"])),
        )
        for item in faq_items
    )
    group_opts_faq = '<option value="">不限群</option>' + "".join(
        f'<option value="{html.escape(g)}">{html.escape(_group_name(g))}</option>' for g in known
    )
    faq_section = (
        kpis([
            ("FAQ 条数", str(len(faq_items))),
            ("检索权重", "1.9×"),
            ("目录", Path(str(getattr(status.config, "faq_root", "-") or "-")).name or "-"),
        ])
        + '<div class="panel"><div class="panel-head"><div><h2>新增 FAQ</h2>'
        '<p>人工确认过的问答写成 Markdown，下一轮检索直接命中；也可以从问答详情「收录 FAQ」。</p></div>'
        '<div class="panel-actions"><a class="btn ghost" href="/api/faq/export">导出 Markdown</a></div></div>'
        '<div class="an-form">'
        '<input id="faq-q" class="txt" placeholder="问题（一句话，按群友的原始说法）">'
        '<textarea id="faq-a" rows="6" placeholder="回答（可操作步骤；不要写“参考文档”这类空话）"></textarea>'
        f'<div class="frow"><select id="faq-group">{group_opts_faq}</select>'
        '<button class="btn primary" onclick="faqAdd(this)">写入 FAQ</button></div>'
        "</div></div>"
        + '<div class="panel"><div class="panel-head"><div><h2>已有 FAQ</h2>'
        '<p>点标题看正文；删除只影响本地 state/faq，不改仓库。</p></div></div>'
        '<table class="compact"><tr><th>时间</th><th>问题</th><th>来源群</th><th>大小</th><th></th></tr>'
        + (faq_rows or '<tr><td colspan=5 class="muted">还没有 FAQ</td></tr>')
        + "</table></div>"
    )

    # 群成员名册
    member_groups = list(dict.fromkeys(
        list(known) + (status.members.groups() if status.members is not None else [])
    ))
    member_group = str(params.get("group") or "").strip()
    if not member_group and member_groups:
        member_group = member_groups[0]
    member_rows = []
    member_items = (
        status.members.list(member_group, limit=1000)
        if status.members is not None and member_group
        else []
    )
    for idx, item in enumerate(member_items):
        alias_id = f"mn-{idx}"
        member_rows.append(
            "<tr><td><input id=\"{}\" class=\"txt\" style=\"min-width:140px\" maxlength=\"32\""
            " value=\"{}\" placeholder=\"未命名\"></td><td title=\"{}\"><code>{}</code></td>"
            "<td>{}</td><td>{}</td><td>{}</td><td><button class=\"btn sm\""
            " onclick=\"memberAlias({},{},'{}')\">保存</button> "
            "<button class=\"btn ghost sm\" onclick=\"memberDel({},{},this)\">删除</button></td></tr>".format(
                alias_id,
                html.escape(item.get("alias") or ""),
                html.escape(item["member"]),
                html.escape(item["member"][-10:]),
                _ts(item["last_ts"]),
                item["msg_count"],
                item["mention_count"],
                html.escape(repr(member_group)),
                html.escape(repr(item["member"])),
                alias_id,
                html.escape(repr(member_group)),
                html.escape(repr(item["member"])),
            )
        )
    group_chips = "".join(
        f'<a class="chip {"checked" if g == member_group else ""}"'
        f' href="/?tab=members&group={quote(g)}">{html.escape(_group_name(g))}</a>'
        for g in member_groups
    )
    members_section = (
        '<div class="panel"><div class="panel-head"><div><h2>群成员名册</h2>'
        '<p>QQ 群接口只返回 member_openid，不返回昵称；这里用本地备注名把 openid 变成可识别的名字。'
        '备注只存在本机 state/members.sqlite3，不跨群、不反推 QQ 号。</p></div></div>'
        f'<div class="frow" style="flex-wrap:wrap">{group_chips or "<span class=muted>还没有已知群</span>"}</div>'
        '<p class="muted" style="font-size:12px">名册来源：群消息作者、被 @ 的成员、近 24h 消息缓存回填；'
        '从没发过言的人不会出现。对方发言后下次刷新即可看到。</p>'
        '<table class="compact"><tr><th>备注名</th><th>openid</th><th>最近发言</th><th>消息数</th><th>被 @</th><th>操作</th></tr>'
        + ("".join(member_rows) or '<tr><td colspan=6 class="muted">这个群还没有名册记录</td></tr>')
        + "</table></div>"
    )

    # 智能运营：状态 / 评测看板 / 语义复核 / FAQ 草稿 / 记忆与共享知识 / outbox / 任务 / 审计
    import json as _json

    from . import operations as _operations
    from .analytics import build_dashboard as _build_dashboard

    metrics_obj = getattr(status, "metrics", None)
    memory_obj = getattr(status, "memory", None)
    outbox_obj = getattr(status, "outbox", None)
    audit_obj = getattr(status, "audit", None)

    insight_group = str(params.get("group") or "").strip()
    if not insight_group and known:
        insight_group = list(known)[0]
    try:
        insight_days = int(params.get("days") or 7)
    except ValueError:
        insight_days = 7
    insight_days = min(90, max(1, insight_days))
    mem_view = str(params.get("mem_view") or "active").strip()
    if mem_view not in ("active", "expired", "deleted", "all"):
        mem_view = "active"
    group_json = html.escape(_json.dumps(insight_group), quote=True)

    def _pct(v):
        return "-" if v is None else f"{round(v * 100)}%"

    def _issue_label(name: str) -> str:
        return ISSUE_LABEL.get(name, name)

    def _issues_text(raw) -> str:
        if not raw:
            return "-"
        if isinstance(raw, str):
            parts = [x.strip() for x in raw.replace("，", ",").split(",") if x.strip()]
        elif isinstance(raw, (list, tuple)):
            parts = [str(x) for x in raw]
        else:
            parts = [str(raw)]
        return "、".join(_issue_label(p) for p in parts) or "-"

    # ---- 顶部：健康巡检与快捷动作 ----
    health = _operations.health_snapshot(
        status, outbox=outbox_obj, metrics=metrics_obj, memory=memory_obj
    )
    issues = list(health.get("issues") or [])
    warnings = list(health.get("warnings") or [])
    if health.get("ok") and not warnings:
        health_body = '<p class="ok">一切正常：网关、模型、补发队列与近 24h 质量指标均在阈值内。</p>'
    else:
        blocks = []
        if issues:
            blocks.append(
                '<div class="err" style="margin:8px 0"><b>需要处理：</b><ul style="margin:6px 0 0 18px">'
                + "".join(f"<li>{html.escape(str(x))}</li>" for x in issues)
                + "</ul></div>"
            )
        if warnings:
            blocks.append(
                '<div style="margin:8px 0;color:var(--warn,#e0a030)"><b>注意：</b><ul style="margin:6px 0 0 18px">'
                + "".join(f"<li>{html.escape(str(x))}</li>" for x in warnings)
                + "</ul></div>"
            )
        if health.get("ok") and not issues:
            blocks.insert(0, '<p class="ok">核心链路正常，仅有提示项。</p>')
        health_body = "".join(blocks)
    health_html = (
        '<div class="panel"><div class="panel-head"><div><h2>健康巡检与待办</h2>'
        '<p>模型不可用时按文档/FAQ/意图降级；模型可用时 Agent 会调用文档与工具增强。这里汇总当前真实风险。</p>'
        '</div><div class="panel-actions">'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.health\',{},this)">重新巡检</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.review\',{limit:3},this)">语义复核 3 条</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.faq_health\',{},this)">FAQ 巡检</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.proactive_check\',{},this)">主动巡检预览</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'system.backup\',{},this)">备份数据</button>'
        '</div></div>'
        + health_body
        + "</div>"
    )

    # ---- 筛选：群 + 时间范围 ----
    def _ins_link(group: str, days: int, mem: str = mem_view) -> str:
        q = [f"tab=insights"]
        if group:
            q.append(f"group={quote(group)}")
        q.append(f"days={days}")
        if mem:
            q.append(f"mem_view={mem}")
        return "/?" + "&amp;".join(q)

    group_chips = "".join(
        f'<a class="chip {"checked" if g == insight_group else ""}"'
        f' href="{_ins_link(g, insight_days)}">{html.escape(_group_name(g))}</a>'
        for g in known
    )
    day_chips = (
        f'<a class="chip {"checked" if insight_group == "" else ""}" href="{_ins_link("", insight_days)}">全部群</a>'
        + "".join(
            f'<a class="chip {"checked" if d == insight_days else ""}" href="{_ins_link(insight_group, d)}">{d} 天</a>'
            for d in (1, 7, 30)
        )
    )

    dash = (
        _build_dashboard(
            metrics_obj, status.feedback_store, status.interactions,
            days=insight_days, group=insight_group,
        )
        if metrics_obj is not None
        else {}
    )
    judge_total = int(dash.get("judge_total") or 0)
    feedback_rate = dash.get("feedback_positive_rate")
    if feedback_rate is None:
        feedback_rate = dash.get("positive_rate")
    dash_kpi = kpis(
        [
            (f"近 {insight_days} 天问答", f'{dash.get("total", 0)} <small>次</small>'),
            ("模型回答率", _pct(dash.get("model_rate"))),
            ("降级率", _pct(dash.get("degrade_rate"))),
            ("引用可验证", _pct(dash.get("citation_accuracy"))),
            ("规则自检通过率", _pct(dash.get("rule_pass_rate", dash.get("selfcheck_pass_rate")))),
            ("FAQ 守门回退率", _pct(dash.get("faq_guard_fallback_rate"))),
            (f"语义复核通过率（{judge_total} 条）", _pct(dash.get("judge_pass_rate"))),
            ("群友好评率", _pct(feedback_rate) + (f' <small>{dash.get("votes", 0)} 票</small>' if dash.get("votes") else "")),
            ("P95 耗时", f'{(dash.get("p95_ms") or 0) / 1000:.1f}s' if dash.get("p95_ms") else "-"),
        ],
        "k4",
    )
    issue_counts = dash.get("issues") or {}
    issues_html = "、".join(
        f"{html.escape(_issue_label(str(k)))}×{v}" for k, v in list(issue_counts.items())[:10]
    )
    daily_rows = "".join(
        f'<tr><td>{html.escape(str(r.get("day") or "-"))}</td><td>{r.get("total", 0)}</td>'
        f'<td>{r.get("degraded", 0)}</td><td>{r.get("passed", 0)}</td></tr>'
        for r in dash.get("daily") or []
    )

    # ---- 最近异常回答（规则自检 / 语义复核）----
    recent_all = (
        metrics_obj.recent_evals(limit=40, group=insight_group, days=insight_days)
        if metrics_obj is not None
        else []
    )
    abnormal = [
        r for r in recent_all
        if r.get("status") != "passed" or r.get("judge_ok") is False
    ][:12]
    failed_rows = "".join(
        "<tr><td>{}</td><td>{}</td><td>{}<div class=\"muted\" style=\"font-size:12px\">{}</div></td>"
        "<td>{}<div class=\"muted\" style=\"font-size:12px\">{}</div></td>"
        "<td>{}<div class=\"muted\" style=\"font-size:12px\">{}</div></td>"
        "<td><button class=\"btn ghost sm\" onclick=\"openEval({})\">查看</button></td></tr>".format(
            _ts(r.get("ts") or 0),
            html.escape(_group_name(r.get("group") or "") or "-"),
            html.escape(str(r.get("question") or "")[:80]),
            _issues_text(r.get("issues")),
            html.escape(str(r.get("status") or "-")),
            html.escape(str(r.get("intent") or "")),
            html.escape(JUDGE_STATUS_LABEL.get(str(r.get("judge_status") or ""), str(r.get("judge_status") or "-"))),
            html.escape(str(r.get("judge_reason") or r.get("judge_issue") or "")[:80]),
            r.get("id") or 0,
        )
        for r in abnormal
    )

    # ---- FAQ 草稿：只列待审核，编辑/试答/通过/测试发送在抽屉里 ----
    drafts = metrics_obj.list_faq_drafts("draft", limit=50) if metrics_obj is not None else []
    draft_rows = []
    for d in drafts:
        samples = d.get("samples") or []
        sample_txt = " / ".join(str(x)[:40] for x in samples[:3]) if isinstance(samples, list) else ""
        draft_rows.append(
            "<tr data-draft=\"{}\"><td>#{}</td><td>{}<div class=\"muted\" style=\"font-size:12px\">{}</div></td>"
            "<td>{}</td><td>{}</td><td style=\"white-space:nowrap\">"
            "<button class=\"btn primary sm\" onclick=\"openDraft({})\">编辑审核</button> "
            "<button class=\"btn ghost sm\" onclick=\"insightsAction('faqdraft.reject',{{id:{}}},this)\">忽略</button> "
            "<button class=\"btn danger sm\" onclick=\"insightsAction('faqdraft.delete',{{id:{}}},this)\">删除</button>"
            "</td></tr>".format(
                d["id"],
                d["id"],
                html.escape(str(d["question"])[:140]),
                html.escape(sample_txt or (d.get("note") or "")[:100]),
                d.get("cluster_count", 0),
                html.escape(str(d.get("answer") or "")[:100] or "（待补答案）"),
                d["id"], d["id"], d["id"],
            )
        )
    draft_rows_html = "".join(draft_rows)
    try:
        approved_count = len(metrics_obj.list_faq_drafts("approved", limit=500)) if metrics_obj is not None else 0
    except Exception:
        approved_count = 0

    # ---- 漏斗 ----
    unanswered = snap.get("unanswered") or {}
    funnel_html = (
        '<div class="panel" style="padding:12px 16px"><div style="display:flex;flex-wrap:wrap;gap:8px;align-items:center;font-size:13px">'
        f'<span class="pill off">群消息未命中 {int(unanswered.get("total") or 0)}</span><span class="muted">→</span>'
        f'<span class="pill warn">待审核 FAQ 草稿 {len(drafts)}</span><span class="muted">→</span>'
        f'<span class="pill ok">已入库 FAQ {approved_count}</span><span class="muted">→</span>'
        f'<span class="pill off">评测样本 {dash.get("total", 0)} · 语义复核 {judge_total}</span>'
        '</div></div>'
    )

    # ---- 记忆治理 / 用户画像 / 共享知识 ----
    mem_stats = memory_obj.stats(insight_group) if memory_obj is not None else {}
    if memory_obj is not None and insight_group:
        if mem_view == "active":
            memory_items = memory_obj.list_memories(insight_group, limit=100)
        elif mem_view == "expired":
            memory_items = [
                m for m in memory_obj.list_memories(insight_group, include_expired=True, limit=200)
                if m.get("expired") and not m.get("superseded_by")
            ]
        elif mem_view == "deleted":
            memory_items = memory_obj.list_memories(insight_group, deleted_only=True, limit=100)
        elif mem_view == "superseded":
            memory_items = [
                m for m in memory_obj.list_memories(
                    insight_group, include_expired=True, include_superseded=True, limit=200
                )
                if m.get("superseded_by")
            ]
        else:
            memory_items = memory_obj.list_memories(
                insight_group, include_expired=True, include_deleted=True,
                include_superseded=True, limit=150,
            )
    else:
        memory_items = []
    mem_rows = []
    for m in memory_items:
        flags = []
        if m.get("pinned"):
            flags.append("📌 置顶")
        if m.get("deleted"):
            flags.append("🗑️ 回收站")
        elif m.get("superseded_by"):
            flags.append("🔁 已被新版本覆盖")
        elif m.get("expired"):
            flags.append("⌛ 已过期")
        elif m.get("expiring_soon"):
            flags.append("⏳ 即将过期")
        flag_html = " ".join(f'<span class="pill {"warn" if ("过期" in f or "回收站" in f or "覆盖" in f) else "off"}">{html.escape(f)}</span>' for f in flags)
        if m.get("deleted"):
            ops_html = (
                f'<button class="btn sm" onclick="memoryRestore({m["id"]},{group_json},this)">恢复</button>'
            )
        elif m.get("superseded_by"):
            ops_html = '<span class="muted" style="font-size:11px">历史记录</span>'
        else:
            ops_html = (
                f'<button class="btn ghost sm" onclick="openMemoryEdit({m["id"]},{group_json})">编辑</button> '
                f'<button class="btn ghost sm" onclick="insightsAction(\'memory.pin\',{{id:{m["id"]},group:{group_json},pinned:{str(not m.get("pinned")).lower()}}},this)">'
                f'{"取消置顶" if m.get("pinned") else "置顶"}</button> '
                f'<button class="btn danger sm" onclick="insightsAction(\'memory.delete\',{{id:{m["id"]},group:{group_json}}},this)">删除</button>'
            )
        user_txt = f'<div class="muted" style="font-size:11px">{html.escape(str(m.get("user") or "")[-8:])}</div>' if m.get("user") else ""
        ver_txt = f' v{html.escape(str(m.get("version")))}' if m.get("version") else ""
        superseded_txt = ""
        if m.get("superseded_by"):
            superseded_txt = (
                f'<div class="muted" style="font-size:11px;color:var(--warn)">'
                f'{html.escape(str(m.get("superseded_reason") or "被新记忆覆盖"))} → #{int(m["superseded_by"])}</div>'
            )
        mem_rows.append(
            f'<tr><td><input type="checkbox" class="mem-check" value="{m["id"]}" {"disabled" if (m.get("deleted") or m.get("superseded_by")) else ""}></td>'
            f'<td>#{m["id"]}</td>'
            f'<td>{html.escape(MEM_KIND_LABEL.get(str(m.get("kind")), str(m.get("kind") or "")))}{ver_txt}</td>'
            f'<td>{html.escape(str(m["content"])[:240])} {flag_html}{user_txt}{superseded_txt}</td>'
            f'<td>{html.escape(str(m.get("source") or ""))}</td>'
            f'<td>{_ts(m.get("updated_ts") or 0)}</td>'
            f'<td style="white-space:nowrap">{ops_html}</td></tr>'
        )
    mem_view_chips = "".join(
        f'<a class="chip {"checked" if k == mem_view else ""}" href="{_ins_link(insight_group, insight_days, k)}">'
        + (
            label
            if k == "all"
            else f'{label} ({mem_stats.get("memories" if k == "active" else k, 0)})'
        )
        + "</a>"
        for k, label in (
            ("active", "生效中"), ("expired", "已过期"), ("superseded", "已被覆盖"),
            ("deleted", "回收站"), ("all", "全部"),
        )
    )
    user_stats = memory_obj.list_user_stats(insight_group, limit=20) if memory_obj is not None and insight_group else []
    user_rows = "".join(
        f'<tr><td>…{html.escape(str(u.get("user") or "")[-8:])}</td><td>{html.escape(str(u.get("relation") or ""))}</td>'
        f'<td>{u.get("msg_count", 0)}</td><td>{_ts(u.get("last_ts") or 0)}</td>'
        f'<td>{html.escape(str(u.get("notes") or "")[:120])}</td>'
        f'<td><button class="btn danger sm" onclick="insightsAction(\'memory.forget_user\','
        f'{{group:{group_json},user:{json.dumps(str(u.get("user") or ""))}}},this)">清除个人记忆</button></td></tr>'
        for u in user_stats
    )
    shared_items = memory_obj.list_shared_memories(100) if memory_obj is not None else []
    shared_rows = "".join(
        f'<tr><td>#{s["id"]}</td><td>{html.escape(str(s.get("content") or "")[:200])}</td>'
        f'<td>{html.escape(MEM_KIND_LABEL.get(str(s.get("kind")), str(s.get("kind") or "")))}</td>'
        f'<td>{"📌" if s.get("pinned") else "-"}</td><td>{_ts(s.get("updated_ts") or 0)}</td>'
        f'<td><button class="btn danger sm" onclick="sharedDel({s["id"]},this)">删除</button></td></tr>'
        for s in shared_items
    )
    mem_section = (
        '<div class="panel"><div class="panel-head"><div><h2>群记忆与用户画像</h2>'
        '<p>群级长期事实/备注会注入模型提示词；删除为软删（30 天可恢复）。共享知识跨群生效但会自动脱敏。</p></div>'
        '<div class="panel-actions">'
        f'<button class="btn primary sm" onclick="openMemoryAdd({group_json})">新增记忆</button>'
        f'<button class="btn danger sm" onclick="batchDeleteMemories({group_json},this)">批量删除</button>'
        '</div></div>'
        f'<div class="frow" style="flex-wrap:wrap">{group_chips or "<span class=muted>还没有已知群</span>"}</div>'
        f'<div class="frow" style="flex-wrap:wrap;margin-top:6px">{mem_view_chips}</div>'
        '<table class="compact"><tr><th></th><th>#</th><th>类型</th><th>内容</th><th>来源</th><th>更新时间</th><th>操作</th></tr>'
        + ("".join(mem_rows) or '<tr><td colspan=7 class="muted">这个筛选下没有记忆</td></tr>')
        + '</table>'
        + '<div class="panel" style="box-shadow:none;margin:12px 0 0;padding:12px">'
        '<div class="panel-head"><div><h3>注入预览</h3>'
        '<p>模拟某位群友提问时，模型实际会看到的记忆/共享知识片段（排查“模型为什么知道/不知道”）。</p></div></div>'
        f'<div class="frow"><input id="mem-preview-user" class="txt" style="min-width:160px" placeholder="群友 openid 后 8 位（可留空）">'
        '<input id="mem-preview-q" class="txt" style="flex:1;min-width:200px" placeholder="模拟提问，如：怎么安装应用">'
        f'<button class="btn sm" onclick="memoryPreview({group_json},this)">预览注入</button></div>'
        '<div id="mem-preview-out" class="muted" style="margin-top:8px">尚未预览</div></div>'
        '</div>'
        + '<div class="panel"><div class="panel-head"><div><h2>群友画像</h2>'
        '<p>根据群消息自动累计的发言数、关系与备注；可用于排查冷启动/老熟人差异。</p></div></div>'
        '<table class="compact"><tr><th>群友</th><th>关系</th><th>发言数</th><th>最近发言</th><th>备注</th><th>操作</th></tr>'
        + (user_rows or '<tr><td colspan=6 class="muted">这个群还没有用户画像</td></tr>')
        + '</table></div>'
        + '<div class="panel"><div class="panel-head"><div><h2>跨群共享知识</h2>'
        '<p>例如通用安装步骤、产品常识。所有群可见；写入时会自动移除 openid、QQ/手机号、@昵称等隐私。</p></div></div>'
        '<div class="an-form">'
        '<textarea id="shared-content" rows="3" placeholder="要共享给所有群的稳定知识（不要粘贴用户隐私）"></textarea>'
        '<div class="frow"><select id="shared-kind"><option value="fact">群事实</option><option value="faq">FAQ 摘要</option><option value="config">配置备注</option></select>'
        '<label class="muted" style="font-size:12px"><input type="checkbox" id="shared-pinned"> 置顶</label>'
        '<button class="btn primary sm" onclick="sharedAdd(this)">写入共享知识</button></div></div>'
        '<table class="compact"><tr><th>#</th><th>内容</th><th>类型</th><th>置顶</th><th>更新时间</th><th>操作</th></tr>'
        + (shared_rows or '<tr><td colspan=6 class="muted">还没有共享知识</td></tr>')
        + '</table></div>'
    )

    # ---- 记忆候选 ----
    candidate_items = (
        memory_obj.list_candidates(insight_group, "pending", limit=30)
        if memory_obj is not None and insight_group
        else []
    )
    candidate_rows = []
    for c in candidate_items:
        conflicts = []
        if memory_obj is not None:
            try:
                conflicts = memory_obj.find_conflicts(insight_group, c["content"])
            except Exception:
                conflicts = []
        conflicts = list(c.get("conflicts") or [])
        if not conflicts and memory_obj is not None:
            try:
                conflicts = memory_obj.find_conflicts(insight_group, c["content"])
            except Exception:
                conflicts = []
        conflict_lines = []
        for x in conflicts[:3]:
            relation = str(x.get("relation") or "")
            tag = f"[{relation}] " if relation else ""
            sem = f"（语义 {x.get('semantic')}）" if x.get("semantic") is not None else ""
            conflict_lines.append(
                f"{tag}#{x.get('id', '-')} {str(x.get('content') or '')[:60]}{sem}"
                + (f"：{x.get('reason')}" if x.get("reason") else "")
            )
        if conflict_lines:
            conflict_html = (
                '<div class="muted" style="font-size:11px;color:var(--warn)">可能冲突/相似：'
                + html.escape(" / ".join(conflict_lines))
                + "</div>"
            )
        else:
            conflict_html = ""
        judge_html = ""
        if c.get("judge_status"):
            judge_html = (
                f'<div class="muted" style="font-size:11px">冲突判断：{html.escape(str(c.get("judge_status")))}'
                + (f" · {html.escape(str(c.get('judge_reason')))}" if c.get("judge_reason") else "")
                + "</div>"
            )
        candidate_rows.append(
            f'<tr><td>#{c["id"]}</td><td>{html.escape(str(c["content"])[:240])}'
            f'<div class="muted" style="font-size:11px">{html.escape(str(c.get("reason") or ""))}</div>'
            f'{conflict_html}{judge_html}</td>'
            f'<td style="white-space:nowrap">'
            f'<button class="btn primary sm" onclick="insightsAction(\'memory.candidate_approve\','
            f'{{id:{c["id"]},group:{group_json}}},this)">通过</button> '
            f'<button class="btn ghost sm" onclick="insightsAction(\'memory.candidate_reject\','
            f'{{id:{c["id"]},group:{group_json}}},this)">忽略</button></td></tr>'
        )
    candidate_panel = (
        '<div class="panel"><div class="panel-head"><div><h2>记忆候选（待确认）</h2>'
        '<p>系统从已审核 FAQ / 高频问题自动归纳的候选记忆；通过后才注入模型，冲突会提示。</p>'
        '</div></div>'
        '<table class="compact"><tr><th>#</th><th>候选内容 / 来源</th><th>操作</th></tr>'
        + ("".join(candidate_rows) or '<tr><td colspan=3 class="muted">暂时没有待确认的记忆候选</td></tr>')
        + '</table></div>'
    )

    # ---- Outbox / 任务中心 / 审计 ----
    ostats = outbox_obj.stats() if outbox_obj is not None else (snap.get("outbox") or {})
    outbox_rows_src = outbox_obj.recent(20, only_pending=True) if outbox_obj is not None else []
    outbox_rows = "".join(
        f'<tr><td>#{o.get("id")}</td><td>{_ts(o.get("created_ts") or 0)}</td>'
        f'<td>{html.escape(_group_name(o.get("group") or "") or "-")}</td>'
        f'<td>{html.escape(str(o.get("question") or "")[:80])}</td>'
        f'<td>{int(o.get("attempts") or 0)}</td>'
        f'<td>{html.escape(str(o.get("status") or ""))}<div class="muted" style="font-size:11px">{html.escape(str(o.get("last_error") or "")[:90])}</div></td>'
        f'<td style="white-space:nowrap">'
        + (
            f'<button class="btn sm" onclick="outboxRetry({o.get("id")},this)">重试</button> '
            f'<button class="btn danger sm" onclick="outboxDiscard({o.get("id")},this)">丢弃</button>'
            if not o.get("delivered_ts") else '<span class="muted">-</span>'
        )
        + '</td></tr>'
        for o in outbox_rows_src
    )
    task_data = snap.get("tasks") or {}
    task_rows_list = []
    for t in (task_data.get("active") or []):
        task_rows_list.append(
            f'<tr><td>#{t.get("id")}</td><td>{html.escape(str(t.get("kind") or ""))}</td>'
            f'<td>{html.escape(_group_name(t.get("group") or "") or "-")}</td>'
            f'<td>{html.escape(str(t.get("question") or "")[:80])}</td>'
            f'<td><span class="pill warn">进行中</span></td><td>{_ts(t.get("start_ts") or 0)}</td><td>-</td></tr>'
        )
    for t in (task_data.get("recent") or []):
        task_rows_list.append(
            f'<tr><td>#{t.get("id")}</td><td>{html.escape(str(t.get("kind") or ""))}</td>'
            f'<td>{html.escape(_group_name(t.get("group") or "") or "-")}</td>'
            f'<td>{html.escape(str(t.get("question") or "")[:80])}</td>'
            f'<td>{html.escape(str(t.get("state") or ""))}</td><td>{_ts(t.get("start_ts") or 0)}</td>'
            f'<td>{html.escape(str(t.get("detail") or "")[:80])}</td></tr>'
        )
    task_rows = "".join(task_rows_list)
    audit_rows = "".join(
        f'<tr><td>{_ts(a.get("ts") or 0)}</td><td>{html.escape(str(a.get("actor") or ""))}</td>'
        f'<td><code>{html.escape(str(a.get("action") or ""))}</code></td>'
        f'<td>{html.escape(str(a.get("target") or ""))}</td>'
        f'<td class="mono-wrap">{html.escape(str(a.get("detail") or "")[:160])}</td></tr>'
        for a in (audit_obj.recent(30) if audit_obj is not None else [])
    )
    ops_section = (
        '<div class="panel"><div class="panel-head"><div><h2>补发队列（Outbox）</h2>'
        f'<p>待补发 {int(ostats.get("pending") or 0)} · 死信 {int(ostats.get("dead") or 0)} · 24h 内已送达 {int(ostats.get("delivered") or 0)}。'
        '发送前会先落盘一条记录，成功后标记已送达并保留 24h 留痕，所以数据库里能看到全部消息；'
        '下面只列待补发/死信，正常已送达的不占队列。模型/网关恢复后自动补发；死信可人工重试或丢弃。</p></div>'
        '<div class="panel-actions"><button class="btn ghost sm" onclick="outboxRetry(0,this)">全部重试</button></div></div>'
        '<table class="compact"><tr><th>#</th><th>创建</th><th>群</th><th>问题</th><th>次数</th><th>状态</th><th>操作</th></tr>'
        + (outbox_rows or '<tr><td colspan=7 class="muted">当前没有待补发或死信消息</td></tr>')
        + '</table></div>'
        + '<div class="panel"><div class="panel-head"><div><h2>任务中心</h2>'
        '<p>最近 30 条处理任务：正在回答、完成或失败都会记录，用来判断是否卡住/超时。</p></div></div>'
        '<table class="compact"><tr><th>#</th><th>类型</th><th>群</th><th>问题</th><th>状态</th><th>开始</th><th>详情</th></tr>'
        + (task_rows or '<tr><td colspan=7 class="muted">暂无任务记录</td></tr>')
        + '</table></div>'
        + '<div class="panel"><div class="panel-head"><div><h2>操作审计</h2>'
        '<p>控制台动作（记忆、草稿、重试、备份等）的最近记录，便于回溯谁改了什么。</p></div></div>'
        '<table class="compact"><tr><th>时间</th><th>操作者</th><th>动作</th><th>对象</th><th>结果摘要</th></tr>'
        + (audit_rows or '<tr><td colspan=5 class="muted">暂无审计记录</td></tr>')
        + '</table></div>'
    )

    insights_section = (
        health_html
        + funnel_html
        + '<div class="panel"><div class="panel-head"><div><h2>评测看板（近 ' + str(insight_days) + ' 天）</h2>'
        '<p>规则自检看引用/空白/降级/犹豫；语义复核由模型对照资料独立判断是否答歪。'
        + (f'主要问题：{issues_html}' if issues_html else '暂无规则自检问题。')
        + '</p></div><div class="panel-actions">'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.weekly\',{},this)">预览周报</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.maintenance\',{},this)">立即维护</button>'
        '<button class="btn ghost sm" onclick="insightsAction(\'analytics.review\',{limit:3},this)">语义复核</button>'
        '</div></div>'
        f'<div class="frow" style="flex-wrap:wrap">{day_chips}</div>'
        f'<div class="frow" style="flex-wrap:wrap;margin-top:6px">{group_chips or "<span class=muted>还没有已知群</span>"}</div>'
        + dash_kpi
        + (f'<table class="compact"><tr><th>日期</th><th>问答</th><th>降级</th><th>规则通过</th></tr>{daily_rows}</table>'
           if daily_rows else '<p class="muted">还没有评测数据。</p>')
        + '</div>'
        + '<div class="panel"><div class="panel-head"><div><h2>最近异常回答</h2>'
        '<p>规则自检未通过或语义复核不通过；点「查看」看回答全文、问题项与处置入口。</p></div></div>'
        '<table class="compact"><tr><th>时间</th><th>群</th><th>问题 / 问题项</th><th>规则自检</th><th>语义复核</th><th></th></tr>'
        + (failed_rows or '<tr><td colspan=6 class="muted">暂无异常</td></tr>')
        + '</table></div>'
        + '<div class="panel"><div class="panel-head"><div><h2>FAQ 草稿审核</h2>'
        '<p>来自未命中与差评聚类；编辑答案后可「试答」看命中文档/意图，再通过入库或发到测试群验证。</p></div>'
        '<div class="panel-actions"><button class="btn sm" onclick="insightsAction(\'faqdraft.generate\',{},this)">从缺口生成草稿</button></div></div>'
        '<table class="compact"><tr><th>#</th><th>问题 / 样例</th><th>次数</th><th>答案预览</th><th>操作</th></tr>'
        + (draft_rows_html or '<tr><td colspan=5 class="muted">暂时没有待审核草稿</td></tr>')
        + '</table></div>'
        + mem_section
        + candidate_panel
        + ops_section
    )

    sections = {
        "overview": overview,
        "qa": qa,
        "auto": auto,
        "announce": announce_section,
        "members": members_section,
        "miss": miss,
        "faq": faq_section,
        "feedback": feedback_section,
        "insights": insights_section,
        "log": log_section,
        "settings": settings_section,
        "system": system_section,
    }
    return _shell(status, snap, tab, sections.get(tab, overview))


# 兼容旧名（测试与 handler 都从这里取）
_page = render_page


def _tail(path: Path, lines: int, max_bytes: int = 160 * 1024) -> list[str]:
    try:
        size = path.stat().st_size
        with path.open("rb") as fh:
            fh.seek(max(0, size - max_bytes))
            data = fh.read()
        return data.decode("utf-8", "ignore").splitlines()[-lines:]
    except OSError:
        return []


def _today_events(path: Path, limit: int = 40) -> tuple[list[dict], dict]:
    import json
    from datetime import date

    rows = []
    counts: dict[str, int] = {}
    today = date.today().isoformat()
    for line in _tail(path, 600):
        try:
            item = json.loads(line)
        except Exception:
            continue
        if not str(item.get("ts", "")).startswith(today):
            continue
        status = str(item.get("status") or item.get("event") or "?")
        counts[status] = counts.get(status, 0) + 1
        rows.append(item)
    return rows[-limit:][::-1], counts

