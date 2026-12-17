import json
import logging
import re
import unicodedata
from datetime import date, timedelta
from decimal import Decimal
from typing import Any

from fastapi import APIRouter
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field

from agent import llm_provider


router = APIRouter(prefix="/agent")
LOG = logging.getLogger(__name__)


@router.get("/llm-status")
def llm_status():
    return llm_provider.status(llm_provider.Settings.load())


# ---------- 1. True ReAct Multi-Step Tool Calling Endpoints ----------

class ReactStepRequest(BaseModel):
    messages: list[dict[str, Any]] = Field(min_length=1)
    tools: list[dict[str, Any]] = Field(default_factory=list)
    allow_tools: bool = True


class ReactStreamRequest(BaseModel):
    messages: list[dict[str, Any]] = Field(min_length=1)
    fallback_text: str = ""


class MorningBriefRequest(BaseModel):
    field_name: str = ""
    summary: dict[str, Any] = Field(default_factory=dict)


def _sse(event: str, payload: dict[str, Any]) -> str:
    return f"event: {event}\ndata: {json.dumps(payload, ensure_ascii=False)}\n\n"


@router.post("/react-step")
def react_step(request: ReactStepRequest):
    """Single step of a real multi-turn ReAct tool-use loop."""
    config = llm_provider.Settings.load()
    active_tools = request.tools if request.allow_tools else []
    result = llm_provider.react_step(config, request.messages, tools=active_tools)
    if result is not None:
        return result
    return {
        "type": "fallback_local",
        "provider": "ollama",
        "model": config.local_model,
    }


@router.post("/react-stream")
def react_stream(request: ReactStreamRequest):
    """Stream final natural-language answer (DeepSeek -> Ollama -> fallback)."""
    config = llm_provider.Settings.load()

    def events():
        provider, model, chunks = llm_provider.resolve(config, request.messages)
        sent: list[str] = []
        if chunks is not None:
            try:
                for piece in chunks:
                    if piece:
                        sent.append(piece)
                        yield _sse("delta", {"text": piece})
            except llm_provider.STREAM_ERRORS as error:
                LOG.warning("ReAct stream interrupted on %s: %s", provider, type(error).__name__)
        if not sent:
            provider, model = "deterministic", "fallback"
            text = (request.fallback_text or "").strip() or "当前已读取地块实况，请结合现场天气和苗情确认下一步农事。"
            sent.append(text)
            yield _sse("delta", {"text": text})
        yield _sse("done", {
            "answer": "".join(sent).strip(),
            "provider": provider,
            "model": model,
        })

    return StreamingResponse(events(), media_type="text/event-stream")


@router.post("/morning-brief")
def morning_brief(request: MorningBriefRequest):
    """Generate a concise 2-3 sentence plain-language farmer morning briefing."""
    config = llm_provider.Settings.load()
    summary = request.summary or {}
    field = request.field_name or "当前地块"
    prompt = [
        {
            "role": "system",
            "content": (
                "你是接地气的花生田间农艺管家。请根据以下地块实时摘要，写一段 2～3 句话的「今日田间晨报」给种植户看。"
                "要求：1) 开头直接说结论（今日是否平稳、最需要留意什么）；2) 全程说大白话，禁止出现 ROI、L2、1+4、确定性引擎、模型、JSON 等工程术语；"
                "3) 总字数控制在 55～110 字，不要列标题或序号。"
            ),
        },
        {
            "role": "user",
            "content": f"地块：{field}\n今日实况摘要：{json.dumps(summary, ensure_ascii=False)}",
        },
    ]
    text = llm_provider.quick_complete(config, prompt, timeout=7.0, max_tokens=200)
    if text:
        return {"briefing": text, "provider": "openai_compat", "model": config.model}
    return {"briefing": _fallback_brief(field, summary), "provider": "deterministic", "model": "template"}


def _fallback_brief(field: str, summary: dict[str, Any]) -> str:
    moisture = summary.get("moistureLabel")
    fc = summary.get("moistureFc")
    spray = summary.get("sprayWindow")
    pests = summary.get("recentPestCount") or 0
    alerts = summary.get("activeAlertCount") or 0
    parts = []
    if alerts > 0:
        parts.append(f"今天「{field}」有 {alerts} 条待留意告警")
    elif pests > 0:
        parts.append(f"「{field}」近期有病虫害记录，建议抽空下地复看")
    else:
        parts.append(f"今天「{field}」整体农情平稳")
    if moisture and fc is not None:
        parts.append(f"土壤含水量约 {fc}% FC（{moisture}）")
    if spray:
        parts.append(f"喷药气象窗口：{spray}")
    return "，".join(parts) + "。"


# ---------- 2. Structured Parsers (Farm Events & Watchdog Rules) ----------

class IntentRequest(BaseModel):
    message: str = Field(min_length=1)
    field_name: str | None = None
    growth_stage: str | None = None


class EventRequest(BaseModel):
    message: str = Field(min_length=1, max_length=8000)
    field_name: str
    today_date: date
    area_mu: Decimal | None = None


PRODUCT = re.compile("吡唑醚菌酯|苯醚甲环唑|戊唑醇|嘧菌酯|噻虫嗪|阿维菌素|调环酸钙|多效唑|代森锰锌|螺螨酯|氯虫苯甲酰胺|噻呋酰胺")
EVENTS = {
    "DRAIN": r"清沟|清[了完理]*.{0,8}沟|沟.{0,4}清[了完]|排涝|疏通.{0,8}沟",
    "CLEARING": r"清棵|蹲苗",
    "GROWTH_CONTROL": r"控旺|调环酸钙|多效唑",
    "FOLIAR_CALCIUM": r"叶面补钙",
    "SPRAY": r"打药|打完|喷[洒施药了完]|施药|打了",
    "FERTILIZE": r"施[了完肥]|追肥|追钙|撒肥|上肥|施(?=\s*\d)",
    "IRRIGATE": r"滴灌|浇[了完水地]|灌溉|灌水|补水",
    "HARVEST": r"收获|采收|抢收|起收|收[了完]花生",
    "INSPECT": r"巡田|巡[了完]田|查苗",
    "SOW": r"播[了完种]|下种",
    "MULCH_WEED": r"覆膜|除草",
    "DRYING": r"晾晒|摊晒",
}
COST = re.compile(r"(?:花了?|共计|费用|花费|耗资|支出|用掉)\s*(\d+(?:\.\d{1,2})?)\s*(?:元|块)")
DOSE_UNITS = r"公斤|千克|毫升|立方米|桶|袋|瓶|包|斤|克|升|方|(?:kg|ml|g|l)(?![A-Za-z])"
DOSE = re.compile(rf"(?<![\d/-])(?:\d+(?:\.\d+)?(?:\s*[-/]\s*\d+(?:\.\d+)?)?|[一二两三四五六七八九十]+)\s*(?:{DOSE_UNITS})", re.I)
EXPLICIT_DATE = re.compile(
    r"(?<![\d/-])(?:(?:(?P<cn_year>\d{4})年)?(?P<cn_month>\d{1,2})月(?P<cn_day>\d{1,2})(?:日|号)?"
    r"|(?P<year>\d{4})(?P<sep>[-/])(?P<month>\d{2})(?P=sep)(?P<day>\d{2}))(?![\d/-])"
)
SHORT_DATE = re.compile(r"(?<![\d/.-])(\d{1,2})[-/](\d{1,2})(?![\d/.-])")
UNIT_AFTER = re.compile(rf"\s*(?:元|块|亩|{DOSE_UNITS})", re.I)
UNIT_BEFORE = re.compile(rf"(?:元|块|亩|{DOSE_UNITS})\s*$", re.I)


def explicit_date(text: str, year: int):
    for match in EXPLICIT_DATE.finditer(text):
        try:
            return date(
                int(match["cn_year"] or match["year"] or year),
                int(match["cn_month"] or match["month"]),
                int(match["cn_day"] or match["day"]),
            )
        except ValueError:
            continue
    for match in SHORT_DATE.finditer(text):
        if UNIT_BEFORE.search(text[:match.start()]) or UNIT_AFTER.match(text, match.end()):
            continue
        try:
            return date(year, int(match[1]), int(match[2]))
        except ValueError:
            continue
    return None


def farm_log(message: str, *, allow_shorthand: bool = False) -> bool:
    if re.search(r"吗|怎么|如何|是否|建议|能否|计划|准备|明天|还没|没[有打浇施喷]|不要|未施|未喷|未浇|[?？]", message):
        return False
    if re.search(r"记一下农事|记个账|农事快记|记录农事|帮我记", message) or COST.search(message):
        return True
    has_action = PRODUCT.search(message) or any(re.search(p, message) for p in EVENTS.values())
    return bool(has_action and (
        re.search(r"刚|已经|昨天|前天|了|完|顺便", message)
        or allow_shorthand and (DOSE.search(message) or EXPLICIT_DATE.search(message) or SHORT_DATE.search(message))
    ))


@router.post("/parse-events")
def parse_events(request: EventRequest):
    text = unicodedata.normalize("NFKC", request.message)
    events = []
    if not farm_log(text, allow_shorthand=True):
        return {"isFarmLog": False, "events": events}
    day = request.today_date
    for part in re.split(r"[,;。；、\n]|顺便|然后|接着|并且|[还又并](?=把|清|打|浇|施|喷)", text):
        part = part.strip()
        if not part:
            continue
        when = re.search("前天|昨天|今天|刚刚", part)
        if when:
            day = request.today_date - timedelta(days={"前天": 2, "昨天": 1}.get(when[0], 0))
        day = explicit_date(part, request.today_date.year) or day
        product = PRODUCT.search(part)
        kind = next((k for k, pattern in EVENTS.items() if re.search(pattern, part)), None)
        cost = COST.search(part)
        interval = re.search(r"(?:安全)?间隔期\s*(\d{1,3})\s*天", part)
        if product and not kind:
            kind = "SPRAY"
        if not kind:
            if interval and events and events[-1]["productName"]:
                events[-1]["safetyIntervalDays"] = int(interval[1])
            if cost and events and events[-1]["totalCostYuan"] is None:
                events[-1]["totalCostYuan"] = float(cost[1])
            continue
        dose = DOSE.search(part)
        events.append(dict(
            eventType=kind,
            eventDate=day.isoformat(),
            productName=product[0] if product else None,
            dosageText=dose[0] if dose else None,
            totalCostYuan=float(cost[1]) if cost else None,
            remark=COST.sub("", part).strip(),
            safetyIntervalDays=(int(interval[1]) if interval else 14) if product else None,
        ))
    return {"isFarmLog": bool(events), "events": events}


@router.post("/parse-watchdog")
def parse_watchdog(request: IntentRequest):
    text = unicodedata.normalize("NFKC", request.message)
    metrics = (
        ("moisture_fc", "墒情", r"墒情|含水量|土壤湿度|相对湿度|水分|FC"),
        ("rain_48h_mm", "48小时降雨", r"降雨|雨量|降水|下雨"),
        ("aflatoxin_score", "黄曲霉评分", r"黄曲霉"),
        ("soil_temp_c", "地温", r"地温|土壤温度|土温"),
    )
    operators = {
        "不低于": "gte", "不少于": "gte", "达到": "gte", "大于等于": "gte", ">=": "gte", "≥": "gte",
        "不超过": "lte", "不高于": "lte", "小于等于": "lte", "<=": "lte", "≤": "lte",
        "低于": "lt", "小于": "lt", "少于": "lt", "不足": "lt", "<": "lt",
        "高于": "gt", "超过": "gt", "大于": "gt", ">": "gt",
    }
    matches = list(re.finditer("(" + "|".join(operators) + r")\s*(-?\d+(?:\.\d+)?)", text))
    invalid = {"valid": False, "reason": "请明确一项监测指标、比较方向和数值阈值"}
    if len(matches) != 1 or re.search(r"不要(?:监控|提醒|起草)|不再(?:监控|提醒|起草)", text):
        return invalid
    match = matches[0]
    found = [(key, label) for key, label, pattern in metrics if re.search(pattern, text[:match.start()], re.I)]
    if len(found) != 1:
        return invalid
    metric, label = found[0]
    threshold = float(match[2])
    if (metric in ("moisture_fc", "aflatoxin_score") and threshold < 0
            or metric == "aflatoxin_score" and threshold > 100
            or metric == "rain_48h_mm" and (
                threshold < 0 or re.match(r"\s*%", text[match.end():])
                or re.search(r"(?<!\d)(?!48)\d+\s*小时", text[:match.start()])
            )):
        return invalid
    stage = re.search(r"苗期|花针期|结荚期|饱果期|收获期", text)
    dry = bool(re.search(r"没雨|无雨|不下雨|无降水|没有降雨|无降雨|不降雨", text))
    if dry and re.search(r"未来\s*(?!12\b)(?!12小时)\d+\s*小时[^,。;]*?(?:没雨|无雨|不下雨|无降水|没有降雨|无降雨|不降雨)", text):
        return invalid
    cooldown = re.search(r"冷却\s*(\d+)\s*小时", text)
    action, title = "FARM_EVENT_BATCH", "巡田复核"
    if "处方" in text:
        action, title = "PRESCRIPTION_DRAFT", "植保处方" if re.search("植保|病虫|喷药|施药", text) else "施肥处方"
    elif re.search("滴灌|浇水|灌溉|补水|灌水", text):
        action, title = "IRRIGATION_TASK", "补钙滴灌" if "补钙" in text else "滴灌补水"
    elif re.search("抢收|采收|起收", text):
        title = "择晴抢收"
    elif re.search("排涝|排水|清沟", text):
        title = "清沟排涝"
    return dict(
        valid=True,
        name=(label + match[0] + " · " + title)[:120],
        metric=metric,
        operator=operators[match[1]],
        threshold=threshold,
        growthStageFilter=stage[0] if stage else None,
        requireDryWeather12h=dry,
        proposedActionType=action,
        proposedActionLabel=title,
        cooldownHours=max(1, int(cooldown[1])) if cooldown else 24,
    )
