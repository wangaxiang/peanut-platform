import json
import logging
import os
from contextlib import closing
from itertools import chain
from dataclasses import dataclass

import httpx
import ollama


LOG = logging.getLogger(__name__)
DEFAULT_OLLAMA_HOST = "http://ollama:11434"
DEFAULT_OLLAMA_MODEL = "qwen2.5:3b"


@dataclass
class Settings:
    provider: str
    base: str
    key: str
    model: str
    timeout: float
    host: str
    local_model: str

    @classmethod
    def load(cls):
        provider = os.getenv("LLM_PROVIDER", "auto").strip().lower()
        if provider not in {"auto", "openai_compat", "ollama"}:
            LOG.warning("Invalid LLM_PROVIDER; using local Ollama fallback")
        return cls(
            provider, os.getenv("LLM_API_BASE", "https://api.deepseek.com/v1").rstrip("/"),
            os.getenv("LLM_API_KEY", "").strip(), os.getenv("LLM_MODEL", "deepseek-chat"),
            float(os.getenv("LLM_TIMEOUT_SECONDS", "25")), os.getenv("OLLAMA_HOST", DEFAULT_OLLAMA_HOST),
            os.getenv("OLLAMA_MODEL", DEFAULT_OLLAMA_MODEL),
        )

    @property
    def use_cloud(self):
        return self.provider in ("auto", "openai_compat") and bool(self.key)


def cloud_stream(config, messages):
    for content, _ in _cloud_frames(config, messages):
        if content:
            yield content


def _cloud_frames(config, messages, **options):
    with httpx.stream("POST", config.base + "/chat/completions",
                      headers={"Authorization": f"Bearer {config.key}"},
                      json={"model": config.model, "messages": messages, "stream": True, **options},
                      timeout=config.timeout) as response:
        response.raise_for_status()
        saw_content = finished = False
        for line in response.iter_lines():
            if not line.startswith("data:"):
                continue
            data = line[5:].strip()
            if not data:
                continue
            if data == "[DONE]":
                finished = True
                yield "", "stop"
                break
            for choice in (json.loads(data).get("choices") or [])[:1]:
                reason = choice.get("finish_reason")
                if reason and reason not in ("stop", "length"):
                    raise ValueError("Incomplete cloud answer")
                finished |= reason in ("stop", "length")
                content = (choice.get("delta") or {}).get("content")
                if isinstance(content, str) and content:
                    saw_content |= bool(content.strip())
                    yield content, reason
                elif reason:
                    yield "", reason
            if finished and saw_content:
                return
        if not (finished and saw_content):
            raise ValueError("Cloud stream closed before completing a nonempty answer")


def local_stream(config, messages):
    client = ollama.Client(host=config.host, timeout=max(config.timeout, 45.0))
    options = {"num_ctx": int(os.getenv("OLLAMA_CONTEXT_TOKENS", "6144")), "num_predict": 800,
               "temperature": 0.35, "repeat_penalty": 1.15}
    with closing(client.chat(model=config.local_model, messages=messages, stream=True,
                             keep_alive=os.getenv("OLLAMA_KEEP_ALIVE", "30m"), options=options)) as chunks:
        for chunk in chunks:
            if chunk["message"]["content"]:
                yield chunk["message"]["content"]
            if chunk.get("done") and chunk.get("done_reason") in (None, "stop", "length"):
                return
    raise ValueError("Incomplete Ollama answer")


STREAM_ERRORS = (httpx.HTTPError, ollama.ResponseError, ollama.RequestError, ValueError,
                 KeyError, IndexError, TypeError, AttributeError, EOFError, OSError)


def _cloud_message(config, messages, timeout, **options):
    response = httpx.post(config.base + "/chat/completions",
                          headers={"Authorization": f"Bearer {config.key}"},
                          json={"model": config.model, "messages": messages, "stream": False, **options},
                          timeout=timeout)
    response.raise_for_status()
    choice = response.json()["choices"][0]
    message = choice["message"]
    if not isinstance(message, dict):
        raise ValueError("Invalid cloud message")
    return message, choice.get("finish_reason")


def cloud_plan(config, messages, tools, timeout=12.0):
    if not config.use_cloud:
        return None
    try:
        message, _ = _cloud_message(config, messages, timeout, tools=tools,
                                    tool_choice="auto", temperature=0.2)
        if not message.get("tool_calls") and not (isinstance(message.get("content"), str)
                                                  and message["content"].strip()):
            raise ValueError("Empty cloud plan")
        return message
    except STREAM_ERRORS as error:
        LOG.warning("Cloud planning failed: %s", type(error).__name__)
        return None


def react_step(config, messages, tools=None, timeout=30.0):
    """Run one OpenAI-compatible ReAct step supporting parallel tool calls."""
    if not config.use_cloud:
        return None
    options = {"temperature": 0.25, "max_tokens": 900}
    if tools:
        options["tools"] = tools
        options["tool_choice"] = "auto"
    try:
        message, _ = _cloud_message(config, messages, timeout, **options)
        raw_calls = message.get("tool_calls")
        if isinstance(raw_calls, list) and raw_calls:
            parsed_calls = []
            clean_raw_calls = []
            for idx, call in enumerate(raw_calls):
                fn = (call or {}).get("function") or {}
                name = fn.get("name")
                if not isinstance(name, str) or not name.strip():
                    continue
                call_id = call.get("id") or f"call_{idx}"
                raw_args = fn.get("arguments")
                if isinstance(raw_args, dict):
                    args = raw_args
                    raw_args_str = json.dumps(raw_args, ensure_ascii=False)
                elif isinstance(raw_args, str) and raw_args.strip():
                    try:
                        loaded = json.loads(raw_args)
                        args = loaded if isinstance(loaded, dict) else {}
                    except ValueError:
                        args = {}
                    raw_args_str = raw_args
                else:
                    args = {}
                    raw_args_str = "{}"
                parsed_calls.append({"id": call_id, "name": name.strip(), "arguments": args})
                clean_raw_calls.append({
                    "id": call_id,
                    "type": "function",
                    "function": {"name": name.strip(), "arguments": raw_args_str},
                })
            if parsed_calls:
                assistant_msg = {
                    "role": "assistant",
                    "content": message.get("content") or "",
                    "tool_calls": clean_raw_calls,
                }
                return {
                    "type": "tool_calls",
                    "provider": "openai_compat",
                    "model": config.model,
                    "assistant_message": assistant_msg,
                    "tool_calls": parsed_calls,
                }
        content = message.get("content")
        if isinstance(content, str) and content.strip():
            return {
                "type": "answer",
                "provider": "openai_compat",
                "model": config.model,
                "content": content.strip(),
            }
        raise ValueError("Empty ReAct cloud response")
    except STREAM_ERRORS as error:
        LOG.warning("Cloud ReAct step failed: %s", type(error).__name__)
        return None


def quick_complete(config, messages, timeout=8.0, max_tokens=220):
    """Short non-streaming completion for morning briefings."""
    if not config.use_cloud:
        return None
    try:
        message, _ = _cloud_message(config, messages, timeout, temperature=0.3, max_tokens=max_tokens)
        content = message.get("content")
        return content.strip() if isinstance(content, str) and content.strip() else None
    except STREAM_ERRORS as error:
        LOG.warning("Quick cloud completion failed: %s", type(error).__name__)
        return None


def chat(config, messages, *, stream, local_client, keep_alive, options):
    """Return provider, model and an iterator of (text, finish reason)."""
    if config.use_cloud:
        try:
            cloud_options = {"max_tokens": options["num_predict"], "temperature": options["temperature"]}
            if stream:
                # Commit cloud deltas only after upstream completion, so retries never mix answers.
                frames = list(_cloud_frames(config, messages, **cloud_options))
            else:
                message, reason = _cloud_message(config, messages, config.timeout, **cloud_options)
                content = message["content"]
                if not isinstance(content, str) or not content.strip() or reason not in (None, "stop", "length"):
                    raise ValueError("Incomplete cloud answer")
                frames = [(content, reason)]
            return "openai_compat", config.model, (frame for frame in frames)
        except STREAM_ERRORS as error:
            LOG.warning("Cloud chat failed: %s", type(error).__name__)

    def local_frames():
        client = local_client()
        kwargs = dict(model=config.local_model, messages=messages, keep_alive=keep_alive, options=options)
        if stream:
            with closing(client.chat(**kwargs, stream=True)) as replies:
                for reply in replies:
                    yield reply.message.content or "", reply.done_reason
        else:
            reply = client.chat(**kwargs)
            yield reply.message.content or "", reply.done_reason

    return "ollama", config.local_model, local_frames()


def resolve(config, messages):
    candidates = []
    if config.use_cloud:
        candidates.append(("openai_compat", config.model, cloud_stream))
    candidates.append(("ollama", config.local_model, local_stream))
    for provider, model, stream in candidates:
        try:
            chunks = stream(config, messages)
            for first in chunks:
                if first.strip():
                    return provider, model, chain((first,), chunks)
        except STREAM_ERRORS as error:
            logging.getLogger(__name__).warning("Agent provider %s failed: %s", provider, type(error).__name__)
    return "deterministic", "template", None


def status(config):
    reachable = available = False
    try:
        response = httpx.get(config.host.rstrip("/") + "/api/tags", timeout=min(2, config.timeout))
        response.raise_for_status()
        payload = response.json()
        reachable = True
        models = payload.get("models") if isinstance(payload, dict) else None
        names = {entry["name"] for entry in (models or [])
                 if isinstance(entry, dict) and isinstance(entry.get("name"), str)}
        available = config.local_model in names or config.local_model + ":latest" in names
    except (httpx.HTTPError, ValueError, KeyError, TypeError):
        pass
    if config.use_cloud:
        provider, model = "openai_compat", config.model
    elif available:
        provider, model = "ollama", config.local_model
    else:
        provider, model = "deterministic", "template"
    return dict(configuredProvider=config.provider, activeProvider=provider, model=model,
                cloudConfigured=bool(config.key), ollamaModel=config.local_model,
                ollamaReachable=reachable, fallbackReady=True)
