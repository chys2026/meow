"""固定事实直答：版本、群号、官网、下载页、许可。

这些答案和文档无关，变化频率低，直接命中比走检索+LLM 更快也更稳。
新增条目时注意顺序：先放“许可/收费”，再放“下载”，避免“开源怎么下载”
被下载条目抢走。
"""

from __future__ import annotations

import re
from dataclasses import dataclass


@dataclass(frozen=True)
class Facts:
    group_no: str
    site_base: str
    version: str

    @property
    def site(self) -> str:
        return self.site_base.rstrip("/") + "/"

    @property
    def downloads(self) -> str:
        return self.site + "reference/downloads.html"

    @property
    def changelog(self) -> str:
        return self.site + "reference/changelog.html"

    @property
    def faq(self) -> str:
        return self.site + "guide/faq.html"

    @property
    def source_hub(self) -> str:
        return "https://upchr.github.io/meow-sources-hub/vod"

    @property
    def license_page(self) -> str:
        return self.site + "reference/license.html"

    def answer(self, question: str) -> str | None:
        q = question.strip()
        patterns = (
            (
                r"你是什么模型|底层模型|用的什么(ai|模型)|什么大模型|模型是什么|模型是哪个",
                "我只按猫窝官方文档答疑，不讨论底层模型、供应商或实现细节。",
            ),
            (
                r"你是谁|你叫什么|你是哪个|介绍一下你|你是什么(?!模型)",
                "我是 MeowBot，猫窝 Meow 官方群答疑助手。只回答猫窝安装、播放、源包、片库、TV/PC 等使用问题。",
            ),
            (
                r"你能做什么|你会什么|怎么用你|你能干嘛|你有什么用",
                "在群里 @ 我，直接问猫窝的使用问题；我会按官方文档回答，并给出对应文档链接。",
            ),
            (
                r"^(你好|在吗|hello|hi)[!！。？? ]*$",
                "我在，直接问猫窝相关问题就行。",
            ),
            (
                r"^(谢谢|感谢|多谢)[!！。 ]*$",
                "不客气，有问题继续 @ 我。",
            ),
            (
                r"收费|免费|多少钱|价格|许可证|许可|license|gpl|mit|开源(?!了?(?:什么|哪些|啥)|项目|仓库)",
                f"猫窝 Meow 是开源免费项目，许可证 GPL-3.0-only，不收费。\n"
                f"许可证说明：{self.license_page}",
            ),
            (
                r"群号|qq群|交流群|加群|进群|群在哪|官方群",
                f"猫窝官方 QQ 群：{self.group_no}\n一键加群：https://qm.qq.com/q/jSIVeE6uAw",
            ),
            (
                r"^(?![\s\S]*(失败|报错|错误|无法|不能|打不开|卡住|卡顿|进度|一半|损坏|不上))"
                r"[\s\S]*(什么版本|最新版|最新版本|当前版本|版本号|更新到|更新了吗|怎么更新|如何更新)",
                f"当前文档对应版本：v{self.version}\n"
                f"更新说明：{self.changelog}\n"
                f"升级步骤：{self.site}guide/upgrade.html\n"
                f"下载页：{self.downloads}",
            ),
            (
                # 「离线缓存 / 下载整季 / 下载到本机」问的是片库缓存，不是去哪下载安装包；
                # 「下载失败/报错/打不开」是排障问题，不要用下载页固定答案抢答。
                r"^(?![\s\S]*(离线|缓存|整季|到本机|原文件|片库|失败|报错|错误|无法|不能|打不开|没速度|限速|卡住|卡顿|进度|损坏))[\s\S]*(下载|安装包|在哪下|哪里下|安装程序)",
                f"下载页：{self.downloads}\n"
                "按平台选一个包（Windows / macOS / 安卓 / iOS / TV / 飞牛 / Docker），"
                "同一平台不要重复装。",
            ),
            (
                r"^(?![\s\S]*(失败|报错|错误|无法|不能|打不开|读不了|读取失败|没结果|搜不到|连不上|没站点))"
                r"[\s\S]*(聚合源|meow-sources-hub|源订阅|订阅源|源服务地址|"
                r"(?:哪里|去哪|从哪|怎么)(?:获取|找|弄|找得到)?(?:源包|源地址|源))",
                f"现成聚合源（GitHub Pages）：{self.source_hub}\n"
                "它是多仓索引：LunaTV 69 / Park 85 / 肥猫单仓、多仓；"
                "读取后挑一个仓导入，同一时刻一个仓生效。\n"
                "Pages 打不开就用 raw：\n"
                "https://raw.githubusercontent.com/upchr/meow-sources-hub/main/docs/vod-raw\n"
                "要自己部署或固定版本，用 chrplus/meow-sources:2.2.3 镜像。",
            ),
            (
                r"代理怎么|怎么配代理|设置代理|代理地址|socks5|http代理|源站被墙|走代理",
                "设置 →「网络与加速」→ 代理，填 http://主机:端口 或 socks5://主机:端口，点「测试」。\n"
                "搜索、详情、解析、海报、jar、弹幕、缓存回源、LLM 都走它；网页播放器自动经后端中转，"
                "TV/iOS 原生播放器要勾「也走代理」。\n"
                "代理开启后安全 DNS 自动让位；代理失败不会悄悄直连。"
                "Docker 里 drpy/pyrt 仍需在 .env 配 HTTP_PROXY/HTTPS_PROXY/ALL_PROXY。\n"
                f"细节：{self.faq}",
            ),
            (
                r"官网|文档站|网址|官方地址|github|仓库|源码",
                f"官网与文档：{self.site}\n源码仓库：https://github.com/upchr/meow",
            ),
        )
        for pattern, answer in patterns:
            if re.search(pattern, q, re.I):
                return answer
        return None
