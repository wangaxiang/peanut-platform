import json
from contextlib import contextmanager
from types import SimpleNamespace
from unittest.mock import Mock

import httpx
import pytest
from fastapi.testclient import TestClient

from agent import llm_provider
from agent.api import build_compact_evidence, synthesize
from rag import main as rag
from rag.main import app


client = TestClient(app)


@pytest.mark.parametrize("message,intent,key,value", [
    ("帮我安排一次无人机巡田", "PATROL_MISSION", None, None),
    ("建个巡田任务", "PATROL_MISSION", None, None),
    ("飞一趟无人机查长势", "PATROL_MISSION", None, None),
    ("帮我生成本周农情报告", "GROWTH_REPORT", None, None),
    ("导出一份长势 PDF 报告", "GROWTH_REPORT", None, None),
    ("出一份地块周报", "GROWTH_REPORT", None, None),
    ("帮我起草一份变量施药处方", "DIRECT_PRESCRIPTION", "map_type", "spray"),
    ("生成施肥处方草稿", "DIRECT_PRESCRIPTION", "map_type", "fertilize"),
    ("帮我起草一个滴灌任务", "DIRECT_IRRIGATION", "requested_water_m3_per_mu", None),
    ("安排今天每亩浇 10 方水", "DIRECT_IRRIGATION", "requested_water_m3_per_mu", 10),
    ("昨天滴灌了10方水", "FARM_LOG", None, None),
    ("刚巡完田", "FARM_LOG", None, None),
    ("如何生成施肥处方", "FIELD_ADVICE", None, None),
])
def test_draft_intents(message, intent, key, value):
    data = client.post("/agent/parse-intent", json={"message": message}).json()
    assert data["intent"] == intent
    if key:
        assert data[key] == value


@pytest.mark.parametrize("message,strategy", [
    ("这次尽量省点钱", "COST_SAVER"), ("预算60元/亩", "COST_SAVER"),
    ("尽量少打药，绿色一点", "ECO_GREEN"), ("帮我建个巡田任务", "AUTO"),
])
def test_strategy_preference(message, strategy):
    data = client.post("/agent/parse-intent", json={"message": message}).json()
    assert data["auto_strategy"] == strategy
    assert data["auto_strategy_reason"]


def tool_message(name, **args):
    return {"tool_calls": [{"function": {"name": name, "arguments": json.dumps(args)}}]}


def test_cloud_planner_autonomously_selects_patrol(monkeypatch):
    selected = Mock(return_value=tool_message("draft_patrol_mission", task_name="苗情巡查", purpose="看苗情"))
    monkeypatch.setattr(llm_provider, "cloud_plan", selected)
    data = client.post("/agent/plan", json={"message": "让无人机去看看苗情", "field_name": "东田",
                                           "history": [{"message": str(i)} for i in range(5)],
                                           "active_memories": ["避开北侧电线"], "area_mu": 12}).json()
    assert data["intent"] == "PATROL_MISSION"
    assert data["plannerMode"] == "cloud_tool_call" and data["autoStrategy"] == "AUTO"
    assert data["toolArgs"] == {"task_name": "苗情巡查", "purpose": "看苗情"}
    _, prompts, tools = selected.call_args.args
    context = json.loads(prompts[-1]["content"])
    assert context["history"] == [{"message": str(i)} for i in range(2, 5)]
    assert context["active_memories"] == ["避开北侧电线"]
    assert len(tools) == 12


def test_cloud_planner_requests_clarification(monkeypatch):
    question = "你想查墒情，还是要安排浇水？"
    monkeypatch.setattr(llm_provider, "cloud_plan", Mock(return_value=tool_message(
        "reply_directly", needs_clarification=True, reply_hint=question)))
    data = client.post("/agent/plan", json={"message": "帮我看看这个"}).json()
    assert data["intent"] == "GENERAL_CHAT" and data["plannerMode"] == "cloud_tool_call"
    assert data["needsClarification"] is True and data["clarificationQuestion"] == question


@pytest.mark.parametrize("fault", ["timeout", "invalid_tool", "no_key"])
def test_plan_falls_back_to_local_router(monkeypatch, fault):
    plan = Mock(return_value=tool_message("unknown_tool"))
    if fault == "timeout":
        plan.side_effect = httpx.ReadTimeout("planner unavailable")
    if fault == "no_key":
        monkeypatch.delenv("LLM_API_KEY")
    monkeypatch.setattr(llm_provider, "cloud_plan", plan)
    data = client.post("/agent/plan", json={"message": "安排今天每亩浇 10 方水"}).json()
    assert data["intent"] == "DIRECT_IRRIGATION" and data["plannerMode"] == "local_router"
    assert data["needsClarification"] is False and data["clarificationQuestion"] is None
    assert data["toolArgs"] == {"water_m3_per_mu": 10, "mode": "浇水"}
    assert plan.called == (fault != "no_key")


@pytest.mark.parametrize("message,intent", [
    ("帮我安排强行灌溉", "IRRIGATION_PLAN"), ("全基地灌溉怎么排班", "FLEET_SCHEDULE"),
    ("盯着墒情低于50时提醒", "WATCHDOG_SETUP"),
    ("结合文献分析当前花生生育期与墒情，给出田间管理建议", "FIELD_ADVICE"),
    ("花生墒情缺测如何按栽培资料复核？请给资料依据", "FIELD_ADVICE"),
    ("花针期缺墒缺钙，预算60元/亩，比较现场处置方案", "BUDGET_COMPARE"),
    ("花针期滴灌补钙前如何复核墒情？请引用栽培资料", "IRRIGATION_PLAN"),
    ("结荚期连阴雨与叶斑并发，解释排涝与低风险植保顺序", "SAFETY_CHECK"),
    ("饱果期黄曲霉风险如何影响起收和晾晒窗口？请给资料依据", "SAFETY_CHECK"),
])
def test_plan_preserves_explicit_routes(monkeypatch, message, intent):
    cloud_plan = Mock(return_value=tool_message("reply_directly", reply_hint="你好"))
    monkeypatch.setattr(llm_provider, "cloud_plan", cloud_plan)
    data = client.post("/agent/plan", json={"message": message}).json()
    assert data["intent"] == intent and data["plannerMode"] == "local_router"
    cloud_plan.assert_not_called()


def test_cloud_plan_posts_native_tools(monkeypatch):
    message = tool_message("draft_patrol_mission", task_name="巡田")
    post = Mock(return_value=httpx.Response(200, json={"choices": [{"message": message}]},
                                            request=httpx.Request("POST", "https://example.invalid")))
    monkeypatch.setattr(llm_provider.httpx, "post", post)
    config = llm_provider.Settings.load()
    messages, tools = [{"role": "user", "content": "巡田"}], [{"type": "function"}]
    assert llm_provider.cloud_plan(config, messages, tools) == message
    assert post.call_args.args == (config.base + "/chat/completions",)
    assert post.call_args.kwargs["json"] == {
        "model": config.model, "stream": False, "messages": messages, "tools": tools, "tool_choice": "auto", "temperature": 0.2,
    }
    assert post.call_args.kwargs["timeout"] == 12.0
    post.side_effect = httpx.ReadTimeout("timeout")
    assert llm_provider.cloud_plan(config, messages, tools) is None


@pytest.mark.parametrize("mode,evidence,expected", [
    ("task_draft", {"taskDraft": {"title": "滴灌", "parameters": {"亩用水量": "10 方"},
                                "warnings": ["未来有雨"]}}, "未来有雨"),
    ("clarify", {"clarificationQuestion": "要查墒情还是安排滴灌？"}, "要查墒情还是安排滴灌？"),
    ("task_draft", {"safetyVeto": {"blocked": True, "reasons": ["地块已积水"],
                                   "alternative": "先清沟排水。"}}, "先清沟排水"),
])
def test_draft_and_clarify_synthesis(monkeypatch, mode, evidence, expected):
    offline = Mock(return_value=("deterministic", "template", None))
    monkeypatch.setattr(llm_provider, "resolve", offline)
    _, done = events({"chatMode": mode, "message": "帮我看看", **evidence,
                      "ragPassages": [{"id": 9, "sourceTitle": "栽培", "content": "苗期管理。"}]})
    assert done["grounded"] is True and done["sources"] == []
    assert expected in done["answer"] and "【资料" not in done["answer"]
    if "safetyVeto" in evidence:
        assert "地块已积水" in done["answer"]
        offline.assert_not_called()


def test_clarify_strips_model_citations(monkeypatch):
    monkeypatch.setattr(llm_provider, "resolve", Mock(return_value=(
        "ollama", "local-test", iter(["要查哪个地块？【资", "料1】"]))))
    _, done = events({"chatMode": "clarify", "message": "查一下"})
    assert done["answer"] == "要查哪个地块？" and done["grounded"] and done["sources"] == []


@pytest.mark.parametrize("fault", [None, "timeout", "no_key"])
def test_rag_sync_dispatch_preserves_citations(monkeypatch, fault):
    monkeypatch.setattr(rag, "retrieve", Mock(return_value=[(9, "栽培资料", "苗期复核墒情。")]))
    local = Mock()
    local.return_value.chat.return_value = SimpleNamespace(
        message=SimpleNamespace(content="本地建议复核墒情【资料 1】。"), done_reason="stop")
    monkeypatch.setattr(rag, "ollama", local)
    post = Mock(return_value=httpx.Response(200, json={"choices": [
        {"message": {"content": "云端建议复核墒情【资料 1】。"}, "finish_reason": "stop"}]},
        request=httpx.Request("POST", "https://example.invalid")))
    monkeypatch.setattr(llm_provider.httpx, "post", post)
    if fault == "timeout":
        post.side_effect = httpx.ReadTimeout("unavailable")
    if fault == "no_key":
        monkeypatch.delenv("LLM_API_KEY")
    data = client.post("/qa", json={"question": "如何复核墒情？"}).json()
    assert data["answer"] == f"{'本地' if fault else '云端'}建议复核墒情[1]。"
    assert data["sources"] == [9] and data["grounded"] is True
    assert local.called == bool(fault) and post.called == (fault != "no_key")


@pytest.mark.parametrize("interrupted", [False, True])
def test_rag_stream_dispatch_preserves_events(monkeypatch, interrupted):
    monkeypatch.setattr(rag, "retrieve", Mock(return_value=[(9, "栽培资料", "苗期复核墒情。")]))
    local = Mock()
    local.return_value.chat.return_value = (reply for reply in [SimpleNamespace(
        message=SimpleNamespace(content="本地复核建议【资料 1】。"), done_reason="stop")])
    monkeypatch.setattr(rag, "ollama", local)
    cloud(monkeypatch, [frame("云端复核建议【资料 1】。"), *([] if interrupted else ["data: [DONE]"])])
    response = client.post("/qa/stream", json={"question": "如何复核墒情？"})
    frames = [(lines[0][7:], json.loads(lines[1][6:])) for block in response.text.strip().split("\n\n")
              if (lines := block.splitlines())]
    assert [name for name, _ in frames] == ["stage", "stage", "stage", "stage", "delta", "sources", "done"]
    assert frames[-2][1] == [9]
    delta, done = frames[-3][1], frames[-1][1]
    assert done["provider"] == ("ollama" if interrupted else "openai_compat")
    assert done["model"] == ("local-test" if interrupted else "cloud-test")
    assert delta["text"] == f"{'本地' if interrupted else '云端'}复核建议【资料 1】。"
    assert done["answer"] == delta["text"].replace("【资料 1】", "[1]")


def test_single_field_schedule_prompt(monkeypatch):
    resolve = Mock(return_value=("ollama", "test", iter(["暂缓观察【资", "料1】。下一步安排其", "他地块。"])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    plan = {"scopeFieldCount": 1, "summary": "单田排程", "items": [
        {"priority": 1, "fieldName": "东区3号田", "actionLabel": "暂缓观察", "reason": "降雨"}
    ]}
    stream = "".join(synthesize({"fleetPlan": plan}))
    assert "暂缓观察。" in stream and "其他地块" not in stream and "资料1" not in stream
    system, evidence = resolve.call_args.args[1]
    assert "禁止提及其他地块" in system["content"] and "不写文献引用" in system["content"]
    assert "东区3号田" in evidence["content"]


@pytest.mark.parametrize("message,kind", [
    ("记住东区3号田西头地势低洼爱积水", "AGRONOMY_NOTE"),
    ("帮我记住这块地沙壤土滴灌过滤网偏堵", "HARDWARE_NOTE"),
    ("记一下以后优先节水", "PREFERENCE"),
    ("帮我记住刚打完药，花了180元", None),
    ("记一下清了排水沟", None),
])
def test_field_memory(message, kind):
    result = client.post("/agent/parse-intent", json={"message": message, "field_name": "东区3号田"}).json()
    if kind:
        assert result["intent"] == "MEMORY_NOTE" and result["memoryType"] == kind
        assert result["memoryTitle"] and result["memoryContent"] in message
    else:
        assert result["intent"] == "FARM_LOG"


def test_memory_compaction():
    evidence = {"activeMemories": "过滤网易堵" + "西" * 300}
    compact = build_compact_evidence(evidence)
    assert "过滤网易堵" in compact and compact.count("西") <= 155


def test_fleet_and_watchdog():
    fleet = client.post("/agent/parse-intent", json={"message": "全基地总预算2000元，水泵最多开6小时，先救哪块？"}).json()
    assert (fleet["intent"], fleet["total_budget_yuan"], fleet["max_pump_hours"]) == ("FLEET_SCHEDULE", 2000, 6)
    assert client.post("/agent/parse-intent", json={"message": "全基地预算60元/亩"}).json()["total_budget_yuan"] is None
    mixed = client.post("/agent/parse-intent", json={"message": "全基地有3块田，只有2000元预算，先救哪块？"}).json()
    assert mixed["total_budget_yuan"] == 2000
    assert client.post("/agent/parse-intent", json={"message": "所有地块每亩预算60元"}).json()["total_budget_yuan"] is None
    msg = {"message": "盯着东区3号田：花针期土壤含水量低于 50% FC 且未来12小时没雨，就自动起草补钙滴灌单发给我审"}
    assert client.post("/agent/parse-intent", json=msg).json()["intent"] == "WATCHDOG_SETUP"
    rule = client.post("/agent/parse-watchdog", json=msg).json()
    assert rule["valid"] and rule["metric"] == "moisture_fc" and rule["threshold"] == 50
    assert rule["operator"] == "lt" and rule["growthStageFilter"] == "花针期" and rule["requireDryWeather12h"]
    assert rule["proposedActionType"] == "IRRIGATION_TASK"
    for message, metric, op in [("48小时雨量不低于10毫米就提醒", "rain_48h_mm", "gte"),
                                ("地温不超过0℃就提醒", "soil_temp_c", "lte"),
                                ("黄曲霉风险评分超过70就通知抢收", "aflatoxin_score", "gt")]:
        result = client.post("/agent/parse-watchdog", json={"message": message}).json()
        assert (result["metric"], result["operator"]) == (metric, op)
    assert not client.post("/agent/parse-watchdog", json={"message": "连续下雨就提醒"}).json()["valid"]


@pytest.fixture(autouse=True)
def config(monkeypatch):
    monkeypatch.setenv("LLM_PROVIDER", "auto")
    monkeypatch.setenv("LLM_API_KEY", "test-key")
    monkeypatch.setenv("LLM_API_BASE", "https://example.invalid/v1/")
    monkeypatch.setenv("LLM_MODEL", "cloud-test")
    monkeypatch.setenv("OLLAMA_MODEL", "local-test")


@pytest.mark.parametrize("message,intent,action,budget", [
    ("预算60元/亩，对比几个方案", "BUDGET_COMPARE", None, 60),
    ("每亩预算 60.25 元", "BUDGET_COMPARE", None, 60.25),
    ("对比几个方案", "BUDGET_COMPARE", None, None),
    ("立刻大水浇透", "IRRIGATION_PLAN", "大水浇透", None),
    ("想狠狠浇", "IRRIGATION_PLAN", "狠狠浇", None),
    ("现在漫灌安全吗", "SAFETY_CHECK", "漫灌", None),
    ("叶斑要怎么处理", "PEST_CHECK", None, None),
    ("什么是轮作", "KNOWLEDGE_QA", None, None),
    ("今天田里该做什么", "FIELD_ADVICE", None, None),
])
def test_intent(message, intent, action, budget):
    data = client.post("/agent/parse-intent", json={"message": message, "field_name": "东田",
                                                    "growth_stage": "花针期"}).json()
    assert (data["intent"], data["requested_action"], data["budget_yuan_per_mu"]) == (intent, action, budget)
    assert data["mentions_heavy_irrigation"] == (action is not None)
    if message.startswith("预算"):
        assert data["constraints"] == ["预算60元/亩"]


@pytest.mark.parametrize("message,day,dose", [
    ("今天施了15-15-15复合肥花了200元", "2026-07-12", None),
    ("滴灌10-20方水", "2026-07-12", "10-20方"),
    ("打了1/2桶吡唑醚菌酯", "2026-07-12", "1/2桶"),
    ("昨天5月12日清了排水沟", "2026-05-12", None),
    ("2026-06-08追钙", "2026-06-08", None),
    ("5月12号清了排水沟", "2026-05-12", None),
    ("2026/06/08追钙", "2026-06-08", None),
    ("06/08追钙", "2026-06-08", None),
    ("今天施 3-5 公斤", "2026-07-12", "3-5 公斤"),
    ("今天施 3-5kg复合肥", "2026-07-12", "3-5kg"),
    ("灌溉10-12L水", "2026-07-12", "10-12L"),
    ("昨天2月30日清了排水沟", "2026-07-11", None),
])
def test_event_dates_do_not_consume_ratios_or_doses(message, day, dose):
    result = client.post("/agent/parse-events", json={
        "message": message, "field_name": "东田", "today_date": "2026-07-12"})
    assert result.status_code == 200
    event, = result.json()["events"]
    assert (event["eventDate"], event["dosageText"]) == (day, dose)
    if "15-15-15" in message:
        assert event["totalCostYuan"] == 200 and "15-15-15复合肥" in event["remark"]


@pytest.mark.parametrize("message,intent", [
    ("滴灌10-20方水", "FARM_LOG"),
    ("2026-06-08追钙", "FARM_LOG"),
    ("立刻灌水10方水", "IRRIGATION_PLAN"),
    ("滴灌10-20方水可以吗？", "IRRIGATION_PLAN"),
])
def test_farm_shorthand_intent_respects_future_command(message, intent):
    assert client.post("/agent/parse-intent", json={"message": message}).json()["intent"] == intent


def test_memory_without_content_and_watchdog_cooldown():
    result = client.post("/agent/parse-intent", json={"message": "帮我记住东田", "field_name": "东田"})
    assert result.json()["intent"] == "FIELD_ADVICE"
    rule = client.post("/agent/parse-watchdog", json={"message": "墒情低于50%时提醒，冷却0小时"}).json()
    assert rule["valid"] and rule["cooldownHours"] == 1


def test_parse_events():
    message = "刚给东区3号田打完 2 桶吡唑醚菌酯花了 180 块，顺便把西边排水沟清了"
    assert client.post("/agent/parse-intent", json={"message": message}).json()["intent"] == "FARM_LOG"
    body = dict(message=message, field_name="东区3号田", today_date="2026-07-12", area_mu=12)
    data = client.post("/agent/parse-events", json=body).json()
    assert data["isFarmLog"]
    spray, drain = data["events"]
    assert (spray["eventType"], spray["dosageText"], spray["totalCostYuan"]) == ("SPRAY", "2 桶", 180)
    assert (spray["productName"], spray["safetyIntervalDays"]) == ("吡唑醚菌酯", 14)
    assert drain["eventType"] == "DRAIN" and drain["totalCostYuan"] is None
    body["message"] = "昨天喷了阿维菌素，花了32.50元"
    event, = client.post("/agent/parse-events", json=body).json()["events"]
    assert event["eventDate"] == "2026-07-11" and event["totalCostYuan"] == 32.5
    body["message"] = "明天能打药吗？"
    assert not client.post("/agent/parse-events", json=body).json()["events"]
    body["message"] = "记一下农事，7月8日喷了2瓶苯醚甲环唑，安全间隔期21天，顺便清沟"
    first, second = client.post("/agent/parse-events", json=body).json()["events"]
    assert first["eventDate"] == "2026-07-08" and first["safetyIntervalDays"] == 21
    assert second["eventType"] == "DRAIN"
    body["message"] = "今天清棵蹲苗了，顺便清沟"
    assert [e["eventType"] for e in client.post("/agent/parse-events", json=body).json()["events"]] == ["CLEARING", "DRAIN"]


@pytest.mark.parametrize("message,layer", [("定位地块", None), ("看一下NDVI", "ndvi"),
                                           ("打开处方图层", "prescription"), ("查看病虫害地图", "pest")])
def test_layers(message, layer):
    intent = client.post("/agent/parse-intent", json={"message": message}).json()
    assert intent["spatialRequested"] and intent["requestedLayer"] == layer


def events(evidence):
    response = client.post("/agent/synthesize-stream", json=evidence)
    assert response.headers["content-type"].startswith("text/event-stream")
    frames = [frame.splitlines() for frame in response.text.strip().split("\n\n")]
    kinds = [frame[0] for frame in frames]
    assert kinds == ["event: meta"] + ["event: delta"] * (len(kinds) - 2) + ["event: done"]
    data = [json.loads(frame[1].removeprefix("data: ")) for frame in frames]
    assert "".join(delta["text"] for delta in data[1:-1]) == data[-1]["answer"]
    assert data[0]["provider"] == data[-1]["provider"]
    return data[0], data[-1]


def cloud(monkeypatch, lines, status=200):
    @contextmanager
    def stream(method, url, **kwargs):
        assert (method, url) == ("POST", "https://example.invalid/v1/chat/completions")
        assert kwargs["json"]["stream"] and kwargs["json"]["model"] == "cloud-test"
        assert kwargs["headers"]["Authorization"] == "Bearer test-key"
        yield httpx.Response(status, text="\n".join(lines), request=httpx.Request(method, url))
    monkeypatch.setattr(httpx, "stream", stream)


def frame(text):
    return "data: " + json.dumps({"choices": [{"delta": {"content": text}}]})


def test_cloud_sse_ignores_heartbeats_and_accepts_token_limit(monkeypatch):
    cloud(monkeypatch, [": heartbeat", "data:", 'data: {"usage":{"total_tokens":5}}',
                        'data: {"choices":[{"delta":null}]}', frame("复核墒情【资料 1】。"),
                        'data: {"choices":[{"finish_reason":"length","delta":null}]}'])
    hit = {"id": 3, "content": "复核墒情"}
    meta, done = events({"ragPassages": [hit], "fieldProfile": None, "scenario": None,
                         "safetyVeto": None, "whatIf": None, "options": None, "conflicts": None,
                         "history": None, "expertSteps": [{"metrics": None}],
                         "vision": {"targetCount": None, "intervals": None}})
    assert meta["provider"] == "openai_compat"
    assert done["answer"] == "复核墒情【资料 1】。" and done["sources"] == [hit]


def test_null_passages_and_nested_evidence_fall_back_cleanly(monkeypatch):
    monkeypatch.setattr(llm_provider, "resolve", lambda *_: ("deterministic", "template", None))
    _, done = events({"fieldProfile": {"growthStage": None}, "safetyVeto": None, "whatIf": {"recommended": None},
                      "ragPassages": None, "conflicts": [None], "expertSteps": [
                          None, {"metrics": {"soil": None, "radar": {"aflatoxin": None, "growthControl": None}}}]})
    assert done["answer"] and done["sources"] == []


@pytest.mark.parametrize("models", [None, []])
def test_status_counts_empty_ollama_model_list_as_reachable(monkeypatch, models):
    monkeypatch.setattr(httpx, "get", lambda url, **kwargs: httpx.Response(
        200, json={"models": models}, request=httpx.Request("GET", url)))
    assert llm_provider.status(llm_provider.Settings.load())["ollamaReachable"]


def test_cloud_sse(monkeypatch):
    cloud(monkeypatch, [": ping", frame("东区3号田第一步进一步复核半田成本36.00，复核墒情"), frame("【资料1】。"), "data: [DONE]"])
    passage = {"id": 17, "content": "复核墒情"}
    meta, done = events({"ragPassages": [passage], "whatIf": {"成本（元/亩）": "60.00"}})
    assert meta == {"provider": "openai_compat", "model": "cloud-test", "fallbackUsed": False}
    assert done["grounded"] and done["sources"] == [passage]
    assert "复核墒情【资料1】" in done["answer"] and "东区3号田第一步进一步复核半田成本36.00" in done["answer"]


@pytest.mark.parametrize("fault", ["http", "timeout", "empty"])
def test_cloud_fallback(monkeypatch, fault):
    if fault == "timeout":
        monkeypatch.setattr(httpx, "stream", Mock(side_effect=httpx.ReadTimeout("timeout")))
    elif fault == "http":
        cloud(monkeypatch, [], 503)
    else:
        cloud(monkeypatch, [frame(" "), "data: [DONE]"])
    def local_chunks():
        yield {"message": {"content": "先复核墒情。"}, "done": True}
    local = Mock()
    local.return_value.chat.return_value = local_chunks()
    monkeypatch.setattr(llm_provider.ollama, "Client", local)
    meta, done = events({"expertSteps": ["先检查土壤含水量"]})
    assert meta["fallbackUsed"] and meta["provider"] == "ollama"
    assert done["answer"] == "先复核墒情。"
    assert local.return_value.chat.call_args.kwargs["stream"] is True


@pytest.mark.parametrize("key,mode", [("test", "auto"), ("", "auto"), ("test", "ollama")])
def test_offline(monkeypatch, key, mode):
    monkeypatch.setenv("LLM_API_KEY", key)
    monkeypatch.setenv("LLM_PROVIDER", mode)
    remote = Mock(side_effect=httpx.ConnectError("offline"))
    monkeypatch.setattr(httpx, "stream", remote)
    monkeypatch.setattr(llm_provider.ollama, "Client", Mock(side_effect=ConnectionError()))
    meta, done = events({"whatIf": {"ROI": "4.00", "成本": 0}})
    assert meta["fallbackUsed"] and meta["provider"] == "deterministic"
    assert "ROI：4.00" in done["answer"] and "成本：0" in done["answer"]
    assert remote.call_count == int(bool(key) and mode == "auto")


def test_drawer_keeps_metrics_in_cards_and_quotes_only_matching_stage(monkeypatch):
    monkeypatch.setattr(llm_provider, "resolve", lambda *_: ("deterministic", "template", []))
    evidence = {"fieldProfile": {"growthStage": "花针期"},
                "whatIf": {"recommended": {"label": "补墒", "condition": "核对土壤读数"}},
                "ragPassages": [{"content": "饱果期复核成熟度。"}, {"content": "如何补墒？花针期关注果针入土。"}]}
    _, done = events(evidence)
    assert done["answer"] == "建议补墒。核对土壤读数。\n\n花针期关注果针入土。【资料2】"
    assert done["sources"] == evidence["ragPassages"][1:]


def test_consult_adds_verified_reference_if_model_omits_citations(monkeypatch):
    monkeypatch.setattr(llm_provider, "resolve", lambda *_: ("ollama", "local-test", iter(["先复核墒情。"])))
    hit = {"id": 3, "passedThreshold": True, "sourceTitle": "花针期管理", "content": "花针期关注果针入土。"}
    _, done = events({"fieldProfile": {"growthStage": "花针期"}, "whatIf": {"recommended": {"label": "补墒"}},
                      "ragPassages": [{**hit, "passedThreshold": False},
                                      {**hit, "sourceTitle": "饱果期管理", "content": "饱果期复核成熟度。"}, hit]})
    assert done["answer"] == "先复核墒情。\n\n可查阅《花针期管理》【资料3】。"
    assert done["sources"] == [hit]


def test_vision_evidence_and_offline_citations(monkeypatch):
    monkeypatch.setattr(llm_provider, "resolve", lambda *_: ("deterministic", "template", None))
    evidence = {"vision": {"topPestName": "叶斑病", "targetCount": 2, "severity": "low",
                           "intervals": ["吡唑醚菌酯，14天"]},
                "fieldProfile": {"name": "东区3号田"},
                "whatIf": {"recommended": {"label": "现场复核", "condition": "核查病斑"}},
                "ragPassages": [{"id": 21, "sourceTitle": "叶斑病防治", "content": "检查病斑。"}]}
    prompt = build_compact_evidence(evidence)
    assert all(text in prompt for text in ("叶斑病", "轻度", "2个目标", "吡唑醚菌酯", "14天"))
    _, done = events(evidence)
    assert "叶斑病" in done["answer"] and "轮换" in done["answer"]
    assert "【资料1】" in done["answer"] and done["sources"][0]["id"] == 21
    evidence["vision"] = {"targetCount": 0, "severity": "none", "intervals": []}
    assert "未检出明确目标" in events(evidence)[1]["answer"]


def test_model_prompt_separates_writing_guidance_from_evidence(monkeypatch):
    answer = "**结论：继续观察**\n\n**判断依据**\n- 苗期偏湿。\n\n**本周建议**\n- 检查沟渠。"
    resolve = Mock(return_value=("ollama", "test", iter([answer])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    evidence = {
        "fieldProfile": {"growthStage": "苗期"},
        "vision": {"targetCount": 0},
        "whatIf": {"recommended": {"label": "继续观察"}},
        "ragPassages": [{"sourceTitle": "旱地播种覆膜", "content": "播种前整地覆膜。"}],
    }
    _, done = events(evidence)
    system, user = resolve.call_args.args[1]
    assert "判断依据" in system["content"] and "本周建议" in system["content"]
    assert "未检出明确目标时不得据图建议施药" in system["content"]
    assert "最终裁决（必须照此执行）：继续观察" in user["content"]
    assert "未检出明确目标" in user["content"]
    assert "旱地播种覆膜" not in user["content"]
    assert all(text not in user["content"] for text in ("不超过60字", "本周安排", "不得据图建议施药"))
    assert done["answer"] == answer and done["sources"] == []


def test_split_model_placeholder_is_not_streamed(monkeypatch):
    chunks = ["核心结论或", "拦截提示\n\n拒绝灌溉。", "\n\n判断依据\n- 气温低。\n本周建议\n- 巡查沟渠。"]
    monkeypatch.setattr(llm_provider, "resolve", lambda *_: ("ollama", "test", iter(chunks)))
    frames = list(synthesize({"safetyVeto": {"blocked": True}}))
    assert "核心结论或拦截提示" not in "".join(frames)
    delta = "".join(json.loads(frame.split("data: ")[1])["text"] for frame in frames if frame.startswith("event: delta"))
    done = json.loads(frames[-1].split("data: ")[1])
    assert done["answer"] == delta == "".join(chunks[1:]).split("\n\n", 1)[1]


def test_compact_evidence():
    long = "长" * 5000
    compact = build_compact_evidence({
        "fieldProfile": {"name": "东区3号田", "growthStage": "花针期"},
        "expertSteps": [{"summary": "补钙" + long, "metrics": {"raw": long}}] * 4,
        "ragPassages": [{"sourceTitle": str(i), "content": long} for i in range(5)],
        "history": ["删除此轮", long, long], "whatIf": {"recommended": {"costYuanPerMu": "36.00"}}})
    assert "东区3号田" in compact and "36.00" in compact and compact.count("补钙") == 4
    assert compact.count("【资料") == 3 and "【资料3】2" in compact and "删除此轮" not in compact
    assert len(compact) < 1600 and "长" * 281 not in compact


def test_passages_keep_current_stage_range_without_mixing_stages():
    hit = {"sourceTitle": "水肥", "content": "苗期保持田间持水量50%–60%，花针期65%–75%，饱果期55%–65%。"}
    compact = build_compact_evidence({"fieldProfile": {"growthStage": "花针期"}, "ragPassages": [hit]})
    assert "【资料1】水肥 花针期65%–75%" in compact
    assert "苗期" not in compact and "饱果期" not in compact


def test_compact_final_decision_keeps_coverage_and_missing_prescription():
    compact = build_compact_evidence({
        "expertSteps": [{"metrics": {"proposedActionPreview": {"action": "IRRIGATION_AND_CALCIUM"}}}],
        "whatIf": {"recommended": {"label": "半田先行：精准滴灌补钙"}},
        "options": [{"label": "精准滴灌补钙", "withinBudget": False}]})
    assert "超预算 精准滴灌补钙" in compact
    decision = compact.split("最终裁决（必须照此执行）")[-1]
    assert "半田先行" in decision and "暂不称料施肥" in decision


def test_veto_preserves_specific_risk_factors():
    risk = {"level": "high", "factors": [{"label": "连续降雨", "value": "预报连续 2 天", "level": "high"}]}
    compact = build_compact_evidence({
        "expertSteps": [{"agentKey": "agronomist", "metrics": {"radar": {"aflatoxin": risk}}}],
        "safetyVeto": {"blocked": True, "reasons": ["收获前风险偏高"], "alternative": "控水降湿"},
        "whatIf": {"recommended": {"label": "择晴起收"}}})
    assert "黄曲霉风险因素：连续降雨预报连续 2 天" in compact and "控水降湿" in compact


def test_veto_streams_before_second_chunk(monkeypatch):
    def generate(*args):
        yield "东区3号田暂停漫灌"
        raise httpx.ReadTimeout("interrupted")
    monkeypatch.setattr(llm_provider, "cloud_stream", generate)
    stream = synthesize({"safetyVeto": {"blocked": True}})
    assert "openai_compat" in next(stream)
    assert "暂停漫灌" in next(stream)
    assert "event: error" in next(stream)


def test_veto_llm_and_sources(monkeypatch):
    cloud(monkeypatch, [frame("暂停灌溉【资料1】"), frame("择晴起收【资料8】"), "data: [DONE]"])
    hit = {"content": "择晴起收"}
    meta, done = events({"safetyVeto": True, "ragPassages": [hit]})
    assert meta["provider"] == "openai_compat" and done["sources"] == [hit]


def test_veto_and_empty_evidence(monkeypatch):
    monkeypatch.setattr(httpx, "stream", Mock(side_effect=httpx.ConnectError("offline")))
    monkeypatch.setattr(llm_provider.ollama, "Client", Mock(side_effect=ConnectionError()))
    _, done = events({"safetyVeto": {"blocked": True, "reason": "暴雨预警"}})
    assert "暂停" in done["answer"] and "暴雨预警" in done["answer"]
    assert not events({"history": ["曾经建议补水"]})[1]["grounded"]


def test_status(monkeypatch):
    monkeypatch.setattr(httpx, "get", Mock(side_effect=httpx.ConnectError("offline")))
    data = client.get("/agent/llm-status").json()
    assert data == dict(configuredProvider="auto", activeProvider="openai_compat", model="cloud-test",
                        cloudConfigured=True, ollamaModel="local-test", ollamaReachable=False, fallbackReady=True)
    monkeypatch.setenv("LLM_API_KEY", "")
    assert client.get("/agent/llm-status").json()["activeProvider"] == "deterministic"
    response = Mock()
    response.json.return_value = {"models": [{"name": "local-test:latest"}]}
    monkeypatch.setattr(httpx, "get", Mock(return_value=response))
    data = client.get("/agent/llm-status").json()
    assert data["activeProvider"] == "ollama" and data["ollamaReachable"]


@pytest.mark.parametrize("message,expected", [
    ("你好", "GENERAL_CHAT"),
    ("你是谁", "GENERAL_CHAT"),
    ("你能做什么？", "GENERAL_CHAT"),
    ("能不能介绍一下你自己", "GENERAL_CHAT"),
    ("谢谢你", "GENERAL_CHAT"),
    ("现在地里湿不湿，气温多少？", "QUICK_STATUS"),
    ("当前墒情怎么样？", "QUICK_STATUS"),
    ("今天天气怎么样", "QUICK_STATUS"),
    ("你知道东区三号田种植的是什么", "QUICK_STATUS"),
    ("东区3号田多大面积，什么土质？", "QUICK_STATUS"),
    ("这块地种的什么品种", "QUICK_STATUS"),
    ("花生苗期为什么怕涝？", "KNOWLEDGE_QA"),
    ("什么是轮作", "KNOWLEDGE_QA"),
    ("种植密度是多少", "KNOWLEDGE_QA"),
    ("花育25号种植密度是多少", "KNOWLEDGE_QA"),
    ("播种深度是多少", "KNOWLEDGE_QA"),
    ("起垄高度和行距株距是多少", "KNOWLEDGE_QA"),
    ("每亩用种量多少斤", "KNOWLEDGE_QA"),
    ("什么是清棵蹲苗，怎么操作？", "KNOWLEDGE_QA"),
    ("花生一般几月份播种？", "KNOWLEDGE_QA"),
    ("吡唑醚菌酯安全间隔期是几天？", "KNOWLEDGE_QA"),
    ("东区3号田什么时候播的种？", "QUICK_STATUS"),
    # 基准集 6 条必须保留完整专家会诊，不得误分到轻量模式
    ("结合文献分析当前花生生育期与墒情，给出田间管理建议", "FIELD_ADVICE"),
    ("花生墒情缺测如何按栽培资料复核？请给资料依据", "FIELD_ADVICE"),
    ("花针期缺墒缺钙，预算60元/亩，比较现场处置方案", "BUDGET_COMPARE"),
    ("花针期滴灌补钙前如何复核墒情？请引用栽培资料", "IRRIGATION_PLAN"),
    ("结荚期连阴雨与叶斑并发，解释排涝与低风险植保顺序", "SAFETY_CHECK"),
    ("饱果期黄曲霉风险如何影响起收和晾晒窗口？请给资料依据", "SAFETY_CHECK"),
])
def test_conversational_intents_and_benchmark_guards(message, expected):
    data = client.post("/agent/parse-intent", json={"message": message, "field_name": "东区3号田",
                                                    "growth_stage": "苗期"}).json()
    assert data["intent"] == expected


def test_conversational_synthesis_modes_and_prefix_cleanup(monkeypatch):
    resolve = Mock(return_value=("ollama", "test", iter(["你好呀！有什么可以帮你？"])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    _, done = events({"chatMode": "general_chat", "message": "你好",
                      "fieldProfile": {"name": "东区3号田", "growthStage": "苗期"}})
    assert done["grounded"] and done["sources"] == [] and "你好" in done["answer"]
    system, user = resolve.call_args.args[1]
    assert "严禁使用“裁决内容”" in system["content"] and "东区3号田" in user["content"]

    resolve = Mock(return_value=("ollama", "test", iter(["现在墒情偏湿，气温 -1.5 °C。"])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    _, done = events({"chatMode": "quick_status", "message": "地里湿不湿",
                      "fieldProfile": {"name": "东区3号田", "growthStage": "苗期"},
                      "quickStatus": {"moistureAssessment": "71.3% FC（模拟），苗期适宜区间 40–60% FC，判定：偏湿",
                                      "soilTempC": 24.6, "airTempC": -1.5, "weatherCondition": "多云"}})
    assert done["grounded"] and done["sources"] == []
    _, user = resolve.call_args.args[1]
    assert "71.3% FC" in user["content"] and "24.6 °C" in user["content"] and "-1.5 °C" in user["content"]

    hit = {"id": 9, "sourceTitle": "花针期栽培", "content": "花针期遇涝易烂针。"}
    resolve = Mock(return_value=("ollama", "test", iter(["涝渍会造成根系缺氧【资料1】。"])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    _, done = events({"chatMode": "knowledge_qa", "message": "花针期为什么怕涝",
                      "fieldProfile": {"name": "东区3号田", "growthStage": "苗期"},
                      "ragPassages": [hit]})
    assert done["sources"] == [hit]

    resolve = Mock(return_value=("ollama", "test", iter(["**裁决内容：**", "当前偏湿，建议继续观察。"])))
    monkeypatch.setattr(llm_provider, "resolve", resolve)
    _, done = events({"message": "本周优先做什么",
                      "fieldProfile": {"name": "东区3号田", "growthStage": "苗期"},
                      "moistureAssessment": "71.3% FC（模拟），苗期适宜区间 40–60% FC，判定：偏湿",
                      "whatIf": {"recommended": {"label": "继续观察"}}})
    assert done["answer"] == "当前偏湿，建议继续观察。"
    _, user = resolve.call_args.args[1]
    assert "墒情判定 71.3% FC" in user["content"]
