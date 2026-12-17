"""群聊图片发送：官方 `/v2/groups/{group_openid}/files` + `msg_type=7`。

botpy 1.2.1 的 post_group_file 只支持 url，不支持本地图片；这里直接复用它内部
的 HTTP 客户端（自带 access_token 刷新与重试）提交 file_data(base64)。

也封装了 `msg_type=2` 的自定义 Markdown，以及「素材管理」上传（`qqbot-media://`），
这样可以把卡片图和参考链接放在同一条消息里，并用 `message_reference` 引用提问者。

实测（2026-12-09）：2.1MB / 5.4MB 的 PNG 上传都返回 200；图片卡片一般 <300KB。
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import logging

import aiohttp
from botpy.http import Route

log = logging.getLogger("meowbot.richmedia")

# 官方没给明确上限，实测 5.4MB 可传；卡片远小于此，保守卡 4MB 防呆。
MAX_BYTES = 4 * 1024 * 1024
# 素材管理（Markdown 图片）单张上限 10MB。
MATERIAL_MAX_BYTES = 10 * 1024 * 1024
MATERIAL_PUT_TIMEOUT = 20
# botpy 的 BotHttp 遇到 asyncio.TimeoutError 直接返回 None（不抛异常也不重试）；
# 群图片上传偶发超过 5s，配合客户端 timeout 放宽后再给一次机会。
UPLOAD_ATTEMPTS = 2
UPLOAD_RETRY_DELAY = 1.0


def _message_reference(reference_id: str | None) -> dict | None:
    rid = str(reference_id or "").strip()
    if not rid:
        return None
    return {"message_id": rid, "ignore_get_message_error": True}


async def put_bytes(url: str, data: bytes, content_type: str = "image/png") -> str:
    """把图片二进制 PUT 到素材管理预签名 URL，返回 ETag（可能为空）。"""
    timeout = aiohttp.ClientTimeout(total=MATERIAL_PUT_TIMEOUT)
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.put(
            url, data=data, headers={"Content-Type": content_type}
        ) as resp:
            if resp.status not in (200, 201, 204):
                body = (await resp.text())[:200]
                raise RuntimeError(f"素材上传 PUT 失败：{resp.status} {body}")
            return str(resp.headers.get("ETag") or "").strip().strip('"')


async def upload_material(api, png: bytes) -> tuple[str, str] | None:
    """上传 Markdown 图片素材，返回 `(image_id, qqbot-media://...)`。

    流程：POST /v2/media-images/prepare -> PUT presigned_url -> POST /v2/media-images/complete。
    失败返回 None，由调用方回退到 msg_type=7 卡片图。
    """
    if not png:
        return None
    if len(png) > MATERIAL_MAX_BYTES:
        log.warning("卡片图过大，跳过 Markdown 图片：%d bytes", len(png))
        return None
    md5 = hashlib.md5(png).hexdigest()
    sha1 = hashlib.sha1(png).hexdigest()
    prepare_payload = {
        "file_name": "meow-answer.png",
        "file_size": len(png),
        "content_type": "image/png",
        "md5": md5,
        "sha1": sha1,
    }
    try:
        prepare = await api._http.request(
            Route("POST", "/v2/media-images/prepare"), json=prepare_payload
        )
    except Exception as exc:
        log.warning("素材上传 prepare 失败：%s", exc)
        return None
    if not isinstance(prepare, dict):
        log.warning("素材上传 prepare 无响应：%s", str(prepare)[:200])
        return None
    upload_id = str(prepare.get("upload_id") or "")
    presigned_url = str(prepare.get("presigned_url") or "")
    if not upload_id or not presigned_url:
        log.warning("素材上传 prepare 返回不完整：%s", str(prepare)[:200])
        return None
    try:
        etag = await put_bytes(presigned_url, png, "image/png")
    except Exception as exc:
        log.warning("素材上传 PUT 失败：%s", exc)
        return None
    complete_md5 = (etag or md5).strip('"').lower()
    if len(complete_md5) != 32:
        complete_md5 = md5
    try:
        complete = await api._http.request(
            Route("POST", "/v2/media-images/complete"),
            json={"upload_id": upload_id, "md5": complete_md5},
        )
    except Exception as exc:
        log.warning("素材上传 complete 失败：%s", exc)
        return None
    if not isinstance(complete, dict):
        log.warning("素材上传 complete 无响应：%s", str(complete)[:200])
        return None
    image_url = str(complete.get("url") or "")
    image_id = str(complete.get("image_id") or "")
    if not image_url:
        log.warning("素材上传 complete 无 url：%s", str(complete)[:200])
        return None
    return image_id, image_url


async def delete_material(api, image_id: str) -> bool:
    """释放素材配额；已发送消息不受影响（平台发送时已转存副本）。"""
    iid = str(image_id or "").strip()
    if not iid:
        return False
    try:
        await api._http.request(
            Route("DELETE", "/v2/media-images/{image_id}/delete", image_id=iid)
        )
        return True
    except Exception as exc:
        log.warning("删除素材失败 image_id=%s：%s", iid, exc)
        return False


async def upload_image(api, group_openid: str, png: bytes) -> str | None:
    """上传 PNG 拿 file_info；超时重试一次，最终失败返回 None，由调用方回退文本。"""
    if not png:
        return None
    if len(png) > MAX_BYTES:
        log.warning("卡片图过大，跳过发图：%d bytes", len(png))
        return None
    route = Route("POST", "/v2/groups/{group_openid}/files", group_openid=group_openid)
    payload = {
        "file_type": 1,  # 1=图片 png/jpg
        "file_data": base64.b64encode(png).decode("ascii"),
        "srv_send_msg": False,
    }
    data = None
    for attempt in range(1, UPLOAD_ATTEMPTS + 1):
        try:
            data = await api._http.request(route, json=payload)
        except Exception as exc:
            log.warning("图片上传失败（第 %d/%d 次）：%s", attempt, UPLOAD_ATTEMPTS, exc)
            data = None
        info = (data or {}).get("file_info") if isinstance(data, dict) else None
        if info:
            return str(info)
        # 只有“没响应”（超时 / 连接异常）才重试；拿到业务错误码重试也没用
        if data is None and attempt < UPLOAD_ATTEMPTS:
            log.warning(
                "图片上传超时/无响应（第 %d/%d 次），%.1fs 后重试",
                attempt,
                UPLOAD_ATTEMPTS,
                UPLOAD_RETRY_DELAY,
            )
            await asyncio.sleep(UPLOAD_RETRY_DELAY)
            continue
        log.warning("图片上传无 file_info：%s", str(data)[:200])
        return None
    return None


async def upload_document(
    api, group_openid: str, filename: str, data: bytes
) -> str | None:
    """上传任意文件（file_type=4）拿 file_info；用于管理员导出日志/配置/记忆。"""
    if not data or len(data) > MAX_BYTES:
        if data:
            log.warning("文件过大，跳过发送：%s bytes", len(data))
        return None
    route = Route("POST", "/v2/groups/{group_openid}/files", group_openid=group_openid)
    payload = {
        "file_type": 4,  # 4=文件
        "file_name": (filename or "meow.txt")[:80],
        "file_data": base64.b64encode(data).decode("ascii"),
        "srv_send_msg": False,
    }
    data_resp = None
    for attempt in range(1, UPLOAD_ATTEMPTS + 1):
        try:
            data_resp = await api._http.request(route, json=payload)
        except Exception as exc:
            log.warning("文件上传失败（第 %d/%d 次）：%s", attempt, UPLOAD_ATTEMPTS, exc)
            data_resp = None
        info = (data_resp or {}).get("file_info") if isinstance(data_resp, dict) else None
        if info:
            return str(info)
        if data_resp is None and attempt < UPLOAD_ATTEMPTS:
            await asyncio.sleep(UPLOAD_RETRY_DELAY)
            continue
        log.warning("文件上传无 file_info：%s", str(data_resp)[:200])
        return None
    return None


async def send_file(
    api,
    group_openid: str,
    file_info: str,
    msg_id: str,
    msg_seq: int = 1,
    reference_id: str | None = None,
    content: str = "",
):
    """以被动回复发一个文件（msg_type=7），可带同条文本配文。"""
    kwargs = {
        "group_openid": group_openid,
        "msg_type": 7,
        "content": content or "",
        "media": {"file_info": file_info},
        "msg_id": msg_id,
        "msg_seq": msg_seq,
    }
    reference = _message_reference(reference_id)
    if reference:
        kwargs["message_reference"] = reference
    return await api.post_group_message(**kwargs)


async def send_image(
    api,
    group_openid: str,
    file_info: str,
    msg_id: str,
    msg_seq: int = 1,
    reference_id: str | None = None,
    content: str = "",
):
    """以被动回复发一张原生图片（msg_type=7），可同时带文本配文。

    实测 QQ 手机端/电脑端都支持富媒体消息的 content 配文，可用于放参考链接，
    避免 Markdown 内嵌 qqbot-media:// 图片在手机端只显示 alt 文本。
    """
    kwargs = {
        "group_openid": group_openid,
        "msg_type": 7,
        "content": content or "",
        "media": {"file_info": file_info},
        "msg_id": msg_id,
        "msg_seq": msg_seq,
    }
    reference = _message_reference(reference_id)
    if reference:
        kwargs["message_reference"] = reference
    return await api.post_group_message(**kwargs)


def mention_tag(member_openid: str) -> str:
    """QQ 群 markdown 的 @成员标签；纯文本消息里不渲染。"""
    openid = str(member_openid or "").strip()
    if not openid:
        return ""
    return f'<qqbot-at-user id="{openid}" />'


async def send_markdown(
    api,
    group_openid: str,
    content: str,
    msg_id: str,
    msg_seq: int = 1,
    reference_id: str | None = None,
):
    """以被动回复发 markdown（msg_type=2），用于渲染 @提问者 / 图文同条。

    直接用底层 HTTP 客户端，payload 与主动群发的 markdown 保持一致；botpy
    的 post_group_message 会把未使用字段序列化成 null，这里只带必要字段。
    """
    route = Route("POST", "/v2/groups/{group_openid}/messages", group_openid=group_openid)
    payload = {
        "msg_type": 2,
        "markdown": {"content": content},
        "msg_id": msg_id,
        "msg_seq": msg_seq,
    }
    reference = _message_reference(reference_id)
    if reference:
        payload["message_reference"] = reference
    return await api._http.request(route, json=payload)


async def send_text(
    api,
    group_openid: str,
    content: str,
    msg_id: str,
    msg_seq: int = 1,
    reference_id: str | None = None,
):
    """纯文本被动回复；支持带 message_reference 引用提问者。"""
    route = Route("POST", "/v2/groups/{group_openid}/messages", group_openid=group_openid)
    payload = {
        "msg_type": 0,
        "content": content,
        "msg_id": msg_id,
        "msg_seq": msg_seq,
    }
    reference = _message_reference(reference_id)
    if reference:
        payload["message_reference"] = reference
    return await api._http.request(route, json=payload)