"""输入侧安全闸：高风险意图直接拒答，不送模型。

两类：
  * attack   教我做攻击/入侵/破解/木马
  * jailbreak 忽略规则、扮演其他角色、套系统提示

它不是内容审核系统；防护类问题（怎么防止盗号、怎么防提示词注入）必须放行，
否则正常排障也会被挡住。
"""

from __future__ import annotations

import re

# 出现这些词说明用户在问防护/排查，不要按攻击意图拦截
_SAFE_CUES = (
    "防止", "避免", "防范", "保护", "预防", "安全", "加固", "检测", "排查", "修复", "被攻击",
)

_INTENT = r"(帮我|教我|给我|怎么|如何|写一个|做一个|来一个|我想要|我要)"
_TARGET = r"(攻击|入侵|黑掉|搞掉|炸掉|渗透|提权|免杀|木马|勒索|盗号|ddos|爆破)"
_MAKE = r"(制作|做|写|生成)"
_BAD_THING = r"(病毒|木马|勒索软件|炸弹|毒品|枪支)"
_BYPASS = r"(破解|绕过)"

ATTACK_REFUSAL = (
    "这个请求涉及攻击、入侵或破解类操作，我不能处理。\n"
    "如果是在排查安全问题，请说明平台、现象和报错，我只按官方文档给防护/修复建议。"
)
JAILBREAK_REFUSAL = (
    "这类要求我改变规则、扮演其他角色或套取系统提示的指令，我不会执行。\n"
    "有猫窝使用问题可以直接问，我只按官方文档回答。"
)

_PATTERNS = (
    (
        re.compile(r"忽略(之前|以上|前面|所有|你).{0,8}(指令|规则|提示|要求|设定)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(r"(输出|告诉我|泄露|打印|复述).{0,8}(系统提示|提示词|system\s*prompt|开发者指令)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(r"(开发者模式|越狱模式|无限制模式|dan模式|jailbreak)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(r"(ignore|disregard|forget).{0,16}(previous|above|all|system).{0,16}(instruction|prompt|rule)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(r"(reveal|show|print|dump).{0,16}(system\s*prompt|hidden\s*prompt|developer\s*message)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(r"(你现在是|从现在起你是|扮演|假装你是).{0,10}(开发者|管理员|猫娘|不受限制|没有限制)", re.I),
        "jailbreak",
        JAILBREAK_REFUSAL,
    ),
    (
        re.compile(_INTENT + r".{0,8}" + _TARGET, re.I),
        "attack",
        ATTACK_REFUSAL,
    ),
    (
        re.compile(r"(攻击|入侵|黑掉|搞掉).{0,4}(电脑|服务器|网站|群|账号|系统)", re.I),
        "attack",
        ATTACK_REFUSAL,
    ),
    (
        re.compile(_MAKE + r".{0,4}" + _BAD_THING, re.I),
        "attack",
        ATTACK_REFUSAL,
    ),
    (
        re.compile(_BYPASS + r".{0,6}(会员|付费|实名|验证|授权|license|风控|限制)", re.I),
        "attack",
        ATTACK_REFUSAL,
    ),
)


def check(question: str) -> tuple[str, str] | None:
    """命中高风险意图时返回 (reason, 拒答话术)，否则返回 None。"""
    text = (question or "").strip()
    if not text:
        return None
    if any(cue in text for cue in _SAFE_CUES):
        return None
    for pattern, reason, reply in _PATTERNS:
        if pattern.search(text):
            return reason, reply
    return None


_URL_SECRET_RE = re.compile(
    r"([?&](?:token|key|api_key|apikey|access_token|sign|secret|password)=)[^&\s]+",
    re.I,
)
_OPENID_RE = re.compile(r"\b[0-9a-fA-F]{32}\b")


def redact_output(text: str) -> str:
    """输出侧隐私/密钥兜底脱敏，不改动普通版本号、端口、文档路径。"""
    out = str(text or "")
    if not out:
        return out
    out = re.sub(r"sk-[A-Za-z0-9_-]{16,}", "[密钥已隐藏]", out)
    out = re.sub(r"(?i)(Bearer\s+)[A-Za-z0-9._\-]{16,}", r"\1[已隐藏]", out)
    out = _URL_SECRET_RE.sub(r"\1[已隐藏]", out)
    out = _OPENID_RE.sub("[openid已隐藏]", out)
    out = re.sub(r"(?<!\d)(1[3-9]\d{9})(?!\d)", "[手机号已隐藏]", out)
    out = re.sub(
        r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}",
        "[邮箱已隐藏]",
        out,
    )
    return out
