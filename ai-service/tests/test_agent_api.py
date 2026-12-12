import json
from contextlib import contextmanager
from unittest.mock import Mock

import httpx
import pytest
from fastapi.testclient import TestClient

from agent import llm_provider
from agent.api import build_compact_evidence, synthesize
from rag.main import app


client = TestClient(app)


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
