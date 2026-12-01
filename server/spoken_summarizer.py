from __future__ import annotations

import re
import subprocess
from datetime import datetime
from typing import Any

import psutil

from .antigravity_hub import AntigravityHub, ConversationItem
from .tts_engine import format_time_cn, pick_hourly_text

CN_NUM_MAP = {
    "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5,
    "六": 6, "七": 7, "八": 8, "九": 9, "十": 10,
}

AFFIRMATIVE_RE = re.compile(r"^(要|好|好的|行|可以|嗯|是|是的|听|听一下|播|播吧|播报|播报一下|伯伯|报报|说吧|说说|听汇报|详细汇报|请讲|好呀|来吧)$")
NEGATIVE_RE = re.compile(r"^(不要|不用|不用了|不需要|算了|忽略|暂缓|跳过|不听|一会再看|先不管|没事|没事了|没了|没啥|好了|行了|可以了|先这样|结束|取消|闭嘴|安静|停止)$")


def _strip_edge_punct(text: str) -> str:
    return re.sub(r"[\s,.;:!?，。！？；：、﹐﹒﹔﹕﹖﹗…~—\-]+", "", text or "")


def clean_for_speech(md_text: str, detailed: bool = False) -> str:
    """Transform rich markdown output into natural, scannable Jarvis spoken Chinese."""
    text = (md_text or "").strip()
    if not text:
        return "暂无可播报的文字回复。"

    # Strip fenced code blocks and horizontal rules
    text = re.sub(r"```[\s\S]*?```", "。", text)
    text = re.sub(r"`([^`]+)`", r"\1", text)
    # Strip markdown tables
    lines = []
    for line in text.splitlines():
        st = line.strip()
        if st.startswith("|") and st.endswith("|"):
            continue
        if re.match(r"^[-:| ]+$", st):
            continue
        if st.startswith(">"):
            st = st.lstrip("> ").strip()
        st = re.sub(r"^#{1,6}\s*", "", st)
        st = re.sub(r"^[-*+]\s+", "", st)
        st = re.sub(r"^\d+[.)]\s*", "第", st) if False else st
        lines.append(st)
    text = " ".join(l for l in lines if l)

    # [label](url) -> label; strip bare URLs / file URIs
    text = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", text)
    text = re.sub(r"(?:https?|file)://\S+", "", text)
    # Strip markdown bold/italic and noisy punctuation
    text = text.replace("**", "").replace("__", "").replace("###", "")
    text = re.sub(r"[✓✔●○★◆■□▶◣◢⚠️✅❌🔧🎉🛠️📌💡🚀👇👍]+", "", text)
    text = re.sub(r"\s+", " ", text).strip()
    text = re.sub(r"[。；; ]{2,}", "。", text)

    limit = 420 if detailed else 210
    if len(text) <= limit:
        return text

    # Trim gracefully at Chinese sentence end
    cut = text[:limit]
    for sep in ("。", "！", "？", "；", "，"):
        idx = cut.rfind(sep)
        if idx >= int(limit * 0.55):
            return cut[: idx + 1]
    return cut + "。"


def _short_title(item: ConversationItem) -> str:
    t = (item.title or item.conv_id[:8]).strip()
    t = re.sub(r"[`*_]", "", t)
    return t[:22]


def _extract_target(text: str, fleet: list[ConversationItem], focused_id: str) -> ConversationItem | None:
    m = re.search(r"(?:第\s*)?([0-9一二两三四五六七八九十]+)\s*(?:号|个|窗口)", text)
    if m:
        raw_n = m.group(1)
        idx = int(raw_n) if raw_n.isdigit() else CN_NUM_MAP.get(raw_n, 0)
        if 1 <= idx <= len(fleet):
            return fleet[idx - 1]

    # Fuzzy keyword overlap with titles or workspaces
    low = text.lower()
    best: tuple[int, ConversationItem] | None = None
    for item in fleet:
        name = (_short_title(item) + " " + (item.workspace_name or "")).lower()
        score = 0
        for ch in re.findall(r"[\u4e00-\u9fff]{2,}|[a-z0-9]{3,}", name):
            if ch in low:
                score += len(ch)
        if score > 0 and (best is None or score > best[0]):
            best = (score, item)
    if best:
        return best[1]

    if focused_id:
        for item in fleet:
            if item.conv_id == focused_id:
                return item
    return fleet[0] if fleet else None


def _strip_dispatch_prefix(text: str) -> str:
    s = re.sub(
        r"^(?:下一步|然后|紧接着|顺便|接下来)?(?:请|帮我|麻烦)?(?:告诉他|让他|叫他|转告他|对他说|发给他|给(?:第?[0-9一二两三四五六七八九十]+[号个]?)?(?:窗口|任务)?(?:说|发|发消息|下指令)?|继续)[:：，,\s]*",
        "",
        text.strip(),
    )
    return s.strip() or text.strip()


def _telemetry_line() -> str:
    cpu = psutil.cpu_percent(interval=0.1)
    ram = psutil.virtual_memory().percent
    gpu_info = ""
    try:
        out = subprocess.check_output(
            ["nvidia-smi", "--query-gpu=utilization.gpu,temperature.gpu,memory.used,memory.total", "--format=csv,noheader,nounits"],
            text=True,
            timeout=2,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        ).strip()
        parts = [p.strip() for p in out.splitlines()[0].split(",")]
        if len(parts) >= 4:
            gpu_info = f"四零六零钛显卡负载百分之{parts[0]}，温度{parts[1]}度，显存占用{parts[2]}兆。"
    except Exception:
        pass
    return f"先生，电脑处理器负载百分之{cpu:.0f}，内存占用百分之{ram:.0f}。{gpu_info}".strip()


async def route_voice_command(
    text: str,
    fleet: list[ConversationItem],
    focused_id: str,
    pending_alert_id: str,
    expect_next_step: bool,
    hub: AntigravityHub,
) -> dict[str, Any]:
    """Route recognized Mandarin speech into concrete All-Conversation Commander actions."""
    q = (text or "").strip()
    q_bare = _strip_edge_punct(q)
    if not q or not q_bare:
        return {
            "intent": "empty",
            "speech": "先生，刚才没有听清您的声音，请再说一次。",
            "focus_conv_id": focused_id,
            "auto_listen": False,
        }

    # Global dismiss / cancel guard (prevents "不要/不用/没事" from leaking into desktop windows)
    if NEGATIVE_RE.match(q_bare):
        return {
            "intent": "dismiss",
            "speech": "好的，先生。",
            "focus_conv_id": focused_id,
            "auto_listen": False,
            "clear_pending": True,
        }

    # 1. Confirm a proactive task completion alert
    if pending_alert_id:
        target = next((x for x in fleet if x.conv_id == pending_alert_id), None) or _extract_target(q, fleet, pending_alert_id)
        if AFFIRMATIVE_RE.match(q_bare) and target:
            raw_reply, _ = hub.read_latest_reply(target.conv_id)
            summary = clean_for_speech(raw_reply, detailed=False)
            return {
                "intent": "report",
                "speech": f"好的先生，这是『{_short_title(target)}』的汇报：{summary}。需要我向它下达下一步指令吗？",
                "focus_conv_id": target.conv_id,
                "focus_title": _short_title(target),
                "auto_listen": True,
                "clear_pending": True,
            }

    # 1.5 Explicit voice trigger to pull watch local memos to PC (never auto-synced)
    if any(k in q for k in ("备忘录", "备忘", "记事")) and any(
        k in q for k in ("同步", "发给", "传给", "推送", "转给", "发到", "交给电脑", "发电脑", "同步到")
    ):
        return {
            "intent": "request_watch_memo_sync",
            "speech": "正在读取手表本地待同步的备忘录。",
            "focus_conv_id": focused_id,
            "auto_listen": False,
        }

    # 2. Time / hourly quote
    if any(k in q for k in ("几点", "报时", "现在时间", "什么时间")):
        now = datetime.now()
        if now.minute == 0:
            speech = pick_hourly_text(now.hour)
        else:
            speech = f"先生，现在是{format_time_cn(now)}。{pick_hourly_text(now.hour)}"
        return {
            "intent": "time",
            "speech": speech,
            "focus_conv_id": focused_id,
            "auto_listen": False,
        }

    # 3. PC / RTX 4060 Ti telemetry
    if any(k in q for k in ("电脑状态", "显卡", "处理器", "硬件", "负载", "温度")):
        return {
            "intent": "telemetry",
            "speech": _telemetry_line(),
            "focus_conv_id": focused_id,
            "auto_listen": False,
        }

    # 4. Fleet status overview ("现在都有谁在干活")
    if any(k in q for k in ("谁在干活", "都有谁", "哪些窗口", "所有会话", "所有窗口", "会话状态", "工作进度", "汇总一下")):
        running = [(i + 1, it) for i, it in enumerate(fleet) if it.run_state == "running"]
        idle = [(i + 1, it) for i, it in enumerate(fleet) if it.run_state != "running"]
        if not fleet:
            speech = "先生，目前没有检索到活跃的 Antigravity 会话窗口。"
        else:
            parts = []
            if running:
                names = "，".join(f"{idx}号{_short_title(it)}" for idx, it in running[:4])
                parts.append(f"目前有{len(running)}个窗口正在执行任务：{names}")
            else:
                parts.append("目前所有窗口都已进入待命状态，没有正在跑的任务")
            if idle:
                recent = "，".join(f"{idx}号{_short_title(it)}" for idx, it in idle[:3])
                parts.append(f"最近空闲或已完工的有{recent}")
            parts.append("您想听哪一个的详细汇报，还是直接下达指令？")
            speech = "先生，" + "；".join(parts)
        return {
            "intent": "fleet",
            "speech": speech,
            "focus_conv_id": (running[0][1].conv_id if running else (idle[0][1].conv_id if idle else focused_id)),
            "auto_listen": True,
        }

    # 5. New conversation creation
    if any(k in q for k in ("新开窗口", "新建窗口", "新建任务", "新开一个", "开启新会话")):
        task_text = re.sub(r"^(?:帮我|请)?(?:新开窗口|新建窗口|新建任务|新开一个(?:窗口)?|开启新会话)[，：:\s]*", "", q).strip()
        if len(task_text) < 2:
            return {
                "intent": "ask_new_task",
                "speech": "好的先生，请告诉我新窗口要执行的任务内容。",
                "focus_conv_id": focused_id,
                "auto_listen": True,
            }
        ok, detail = await hub.new_conversation(task_text)
        if ok:
            return {
                "intent": "new_conv",
                "speech": "收到，先生。已经为您开启新的 Antigravity 会话并开始执行，完成后我会向您汇报。",
                "focus_conv_id": focused_id,
                "auto_listen": False,
            }
        return {
            "intent": "error",
            "speech": f"抱歉先生，新建窗口没有成功：{clean_for_speech(detail)}",
            "focus_conv_id": focused_id,
            "auto_listen": False,
        }

    # 6. Expand / listen to a specific conversation's report
    is_detailed = any(k in q for k in ("详细", "完整", "具体", "仔细"))
    if any(k in q for k in ("汇报", "播报", "念一下", "说完", "结果", "干完", "怎么样", "讲一下", "听一听")) and not any(
        k in q for k in ("下一步", "让他", "告诉他", "叫他", "继续")
    ):
        target = _extract_target(q, fleet, focused_id)
        if not target:
            return {
                "intent": "not_found",
                "speech": "先生，没有找到对应的会话窗口。",
                "focus_conv_id": focused_id,
                "auto_listen": False,
            }
        raw_reply, _ = hub.read_latest_reply(target.conv_id)
        summary = clean_for_speech(raw_reply, detailed=is_detailed)
        return {
            "intent": "report",
            "speech": f"『{_short_title(target)}』最新情况：{summary}。要继续让他怎么做，您直接说就行。",
            "focus_conv_id": target.conv_id,
            "focus_title": _short_title(target),
            "auto_listen": True,
        }

    # 7. Dispatch next instruction back to the focused or named conversation!
    dispatch_cue = any(k in q for k in ("下一步", "告诉他", "让她", "让他", "叫他", "发给", "跟他说", "对他说", "继续"))
    if dispatch_cue or expect_next_step or focused_id:
        target = _extract_target(q, fleet, focused_id)
        if target:
            prompt = _strip_dispatch_prefix(q)
            prompt_bare = _strip_edge_punct(prompt)
            if len(prompt_bare) <= 2 and not dispatch_cue:
                return {
                    "intent": "too_short",
                    "speech": "好的先生，如需下达下一步指令请直接说明具体内容。",
                    "focus_conv_id": focused_id,
                    "auto_listen": False,
                }
            ok, detail = await hub.send_message(target.conv_id, prompt)
            if ok:
                return {
                    "intent": "dispatch",
                    "speech": f"收到，先生。已向『{_short_title(target)}』下达下一步指令：{prompt[:45]}。完成后我会立刻播报提醒您。",
                    "focus_conv_id": target.conv_id,
                    "focus_title": _short_title(target),
                    "auto_listen": False,
                }
            return {
                "intent": "error",
                "speech": f"抱歉先生，向『{_short_title(target)}』派发指令失败：{clean_for_speech(detail)}",
                "focus_conv_id": target.conv_id,
                "auto_listen": False,
            }

    return {
        "intent": "unmatched",
        "speech": f"先生，我听到了“{q}”。您可以问我现在谁在干活，或者指定某个窗口下达下一步指令。",
        "focus_conv_id": focused_id,
        "auto_listen": False,
    }
