"""去客服腔、拟人节奏与回复润色。

原则：只处理“内部术语/机械客服话术”，不改动用户可见的事实、步骤和链接；
模型输出的正常技术名词（如缓存、代理、端口）保持原样。
"""

from __future__ import annotations

import random
import re

# 只替换明确暴露系统内部的短语；产品功能词（缓存/代理/源等）不能用宽泛规则误伤。
_INTERNAL_PATTERNS: tuple[tuple[re.Pattern[str], str], ...] = (
    (re.compile(r"(?:根据|基于)(?:系统提示|系统指令|检索结果|工具返回的结果|工具结果)[，,：:]?\s*"), ""),
    (re.compile(r"(?:本次)?(?:工具调用|检索过程|系统流程)(?:结果)?(?:显示|表明)?[，,：:]?\s*"), ""),
    (re.compile(r"模型(?:降级|不可用|超时|限流)(?:了|中)?[，,。]?\s*"), "我这边暂时没查全，"),
    (re.compile(r"(?:进入|触发)(?:了)?降级(?:模式|路径)?[，,。]?\s*"), ""),
    (re.compile(r"(?:LLM|大模型)(?:调用)?(?:失败|超时|异常)[，,。]?\s*"), "我这边刚才卡了一下，"),
    (re.compile(r"命中(?:了)?(?:缓存|知识库|文档片段)[，,。]?\s*"), ""),
    (re.compile(r"系统提示(?:词)?(?:里)?(?:说|要求|规定)[，,：:]?\s*"), ""),
)

_SOFT_PREFIXES = (
    "作为AI助手，",
    "作为人工智能助手，",
    "作为AI，",
    "作为 MeowBot 客服，",
    "作为客服，",
)

_CUSTOMER_SERVICE_PHRASES: tuple[tuple[str, str], ...] = (
    ("感谢您的提问，", ""),
    ("感谢您的咨询，", ""),
    ("非常抱歉给您带来不便，", "抱歉，"),
    ("请问还有什么可以帮您", "还有问题直接 @ 我"),
    ("如有疑问请随时联系", "有问题再 @ 我"),
    ("祝您生活愉快", ""),
)


def polish_reply(text: str, *, max_len: int | None = None) -> str:
    """去掉内部黑话和客服套话，保留事实、步骤、链接与「参考：」块。"""
    body = str(text or "")
    if not body:
        return ""
    # 参考块保持原样（系统生成、测试与用户都依赖「参考：」可点击链接）。
    marker = body.rfind("\n\n参考：")
    tail = ""
    if marker >= 0:
        body, tail = body[:marker], body[marker:]
    for pattern, repl in _INTERNAL_PATTERNS:
        body = pattern.sub(repl, body)
    for wrong in _SOFT_PREFIXES:
        body = body.replace(wrong, "")
    for old, new in _CUSTOMER_SERVICE_PHRASES:
        body = body.replace(old, new)
    body = re.sub(r"[ \t]{2,}", " ", body)
    body = re.sub(r"\n{3,}", "\n\n", body).strip()
    if max_len and len(body) > max_len:
        body = body[:max_len].rstrip() + "…"
    return body + tail


def human_delay_seconds(max_seconds: float, rng: random.Random | None = None) -> float:
    """短随机停顿，模拟真人看到消息后打字/思考的节奏；不用于自动答长延迟。"""
    cap = max(0.0, float(max_seconds or 0))
    if cap <= 0:
        return 0.0
    gen = rng or random
    # 大多数时候 0~cap 的轻度偏移，避免固定延迟显得机械。
    return round(gen.uniform(min(0.2, cap), cap), 2)


_SCRIPT_REQUEST_RE = re.compile(
    r"(?:写|给|生成|来|提供).{0,8}(?:脚本|命令|代码|powershell|bat|cmd)|"
    r"一键.{0,6}(?:卸载|清理|清除|安装|部署|启动)|"
    r"\.(?:ps1|bat|cmd)(?:\b|$)|批处理|卸载.{0,4}脚本|清除.{0,4}脚本",
    re.I,
)


def wants_script_reply(text: str) -> bool:
    """要求写脚本/命令的提问用可复制的纯文本回，不要渲染成卡片图。"""
    return bool(_SCRIPT_REQUEST_RE.search(text or ""))


def should_send_ack(elapsed_seconds: float, threshold: float) -> bool:
    if threshold <= 0:
        return False
    return elapsed_seconds >= threshold


def ack_text() -> str:
    return random.choice(
        ("我看一下，稍等。", "我查下，稍等一会儿。", "我看看，马上。")
    )


def natural_miss_note(times: int, *, has_admin: bool = True) -> str:
    """未命中提示：像群友说话，不暴露“待补清单/管理员会补文档”这类内部流程。"""
    if times >= 2:
        return "\n\n（这个问题最近被问到好几次，我先记下，回头补进文档。）"
    if has_admin:
        return "\n\n（这块资料我还没查到，先记下来了；着急的话群里 @ 管理员。）"
    return "\n\n（这块资料我还没查到，先记下来了。）"


def normalize_label(label: str) -> str:
    """群友称呼清洗：去掉 openid 样式/控制字符，长度合理。"""
    clean = re.sub(r"[\r\n\t<>@]+", " ", str(label or "")).strip()
    return clean[:24]