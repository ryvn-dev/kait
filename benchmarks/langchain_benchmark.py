import asyncio
import json
import math
import sys
import time
from typing import Any, Optional

from langchain.agents import create_agent
from langchain.agents.middleware import AgentMiddleware
from langchain.agents.structured_output import ProviderStrategy
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage, AIMessageChunk, ToolMessage
from langchain_core.outputs import ChatGeneration, ChatGenerationChunk, ChatResult
from langchain_core.tools import tool
from pydantic import BaseModel


class FakeModel(BaseChatModel):
    mode: str = "tool"
    delay_ms: float = 0.0
    chunks: int = 100

    @property
    def _llm_type(self) -> str:
        return "fake"

    def bind_tools(self, tools, **kwargs):
        return self

    def _reply(self, messages):
        last = messages[-1]
        if self.mode == "structured":
            return AIMessage(content='{"label":"positive","score":0.9}')
        if isinstance(last, ToolMessage):
            return AIMessage(content="It is sunny in Taipei.")
        if self.mode == "tool":
            return AIMessage(
                content="",
                tool_calls=[
                    {
                        "name": "get_weather",
                        "args": {"city": "Taipei"},
                        "id": "call_1",
                        "type": "tool_call",
                    }
                ],
            )
        return AIMessage(content="Hello from the fake model.")

    def _generate(self, messages, stop=None, run_manager=None, **kwargs):
        if self.delay_ms:
            time.sleep(self.delay_ms / 1000.0)
        msg = self._reply(messages)
        return ChatResult(generations=[ChatGeneration(message=msg)])

    async def _agenerate(self, messages, stop=None, run_manager=None, **kwargs):
        if self.delay_ms:
            await asyncio.sleep(self.delay_ms / 1000.0)
        msg = self._reply(messages)
        return ChatResult(generations=[ChatGeneration(message=msg)])

    def _stream(self, messages, stop=None, run_manager=None, **kwargs):
        for _ in range(self.chunks):
            chunk = ChatGenerationChunk(
                text="token ", message=AIMessageChunk(content="token ")
            )
            if run_manager:
                run_manager.on_llm_new_token("token ", chunk=chunk)
            yield chunk


@tool
def get_weather(city: str) -> str:
    """Get the current weather for a city."""
    return f"Sunny in {city}"


class PassThroughMiddleware(AgentMiddleware):
    def before_agent(self, state, runtime):
        return None

    def before_model(self, state, runtime):
        return None

    def wrap_model_call(self, request, handler):
        return handler(request)

    def wrap_tool_call(self, request, handler):
        return handler(request)

    def after_model(self, state, runtime):
        return None

    def after_agent(self, state, runtime):
        return None

    async def abefore_agent(self, state, runtime):
        return None

    async def abefore_model(self, state, runtime):
        return None

    async def awrap_model_call(self, request, handler):
        return await handler(request)

    async def awrap_tool_call(self, request, handler):
        return await handler(request)

    async def aafter_model(self, state, runtime):
        return None

    async def aafter_agent(self, state, runtime):
        return None


class Sentiment(BaseModel):
    label: str
    score: float


def tool_agent(mode="tool", delay_ms=0.0, middleware=False):
    return create_agent(
        model=FakeModel(mode=mode, delay_ms=delay_ms),
        tools=[get_weather],
        system_prompt="You are a helpful assistant.",
        middleware=[PassThroughMiddleware()] if middleware else [],
    )


def stats(name, warmup, samples_ns):
    ordered = sorted(samples_ns)

    def percentile(p):
        index = max(1, math.ceil(p / 100.0 * len(ordered))) - 1
        return ordered[index] / 1000.0

    mean_us = (sum(samples_ns) / len(samples_ns)) / 1000.0
    return name, {
        "n": len(samples_ns),
        "warmup": warmup,
        "mean_us": round(mean_us, 2),
        "p50_us": round(percentile(50), 2),
        "p95_us": round(percentile(95), 2),
        "p99_us": round(percentile(99), 2),
        "max_us": round(ordered[-1] / 1000.0, 2),
        "ops_per_sec": round(1_000_000.0 / mean_us, 1),
    }


def measure(warmup, iterations, block):
    for _ in range(warmup):
        block()
    samples = []
    for _ in range(iterations):
        start = time.perf_counter_ns()
        block()
        samples.append(time.perf_counter_ns() - start)
    return samples


def invoke(agent, text):
    return agent.invoke({"messages": [{"role": "user", "content": text}]})


def main():
    if len(sys.argv) > 1 and sys.argv[1] == "cold":
        agent = tool_agent()
        result = invoke(agent, "What's the weather in Taipei?")
        print(result["messages"][-1].content)
        return

    results = {}

    simple_agent = create_agent(
        model=FakeModel(mode="simple"), system_prompt="You are a helpful assistant."
    )
    results.update([stats("simple_invoke", 1000, measure(1000, 1000, lambda: invoke(simple_agent, "Hi")))])

    tool = tool_agent()
    results.update(
        [stats("tool_loop", 1000, measure(1000, 1000, lambda: invoke(tool, "What's the weather in Taipei?")))]
    )

    tool_middleware = tool_agent(middleware=True)
    results.update(
        [
            stats(
                "tool_loop_middleware",
                1000,
                measure(1000, 1000, lambda: invoke(tool_middleware, "What's the weather in Taipei?")),
            )
        ]
    )

    structured_agent = create_agent(
        model=FakeModel(mode="structured"),
        system_prompt="You are a helpful assistant.",
        response_format=ProviderStrategy(Sentiment),
    )
    results.update(
        [stats("structured_output", 1000, measure(1000, 1000, lambda: invoke(structured_agent, "Classify")))]
    )

    streaming_agent = create_agent(
        model=FakeModel(mode="simple"), system_prompt="You are a helpful assistant."
    )
    ttft_samples = []

    def stream_once():
        start = time.perf_counter_ns()
        first = True
        for chunk, _meta in streaming_agent.stream(
            {"messages": [{"role": "user", "content": "Write tokens."}]},
            stream_mode="messages",
        ):
            if first and getattr(chunk, "content", ""):
                ttft_samples.append(time.perf_counter_ns() - start)
                first = False

    results.update([stats("streaming_100_chunks", 100, measure(100, 300, stream_once))])
    results.update([stats("streaming_ttft", 100, ttft_samples[-300:])])

    results.update(
        [stats("agent_creation", 200, measure(200, 1000, lambda: tool_agent(middleware=True)))]
    )

    delayed_tool = tool_agent(delay_ms=10)
    results.update(
        [
            stats(
                "tool_loop_10ms_delay",
                20,
                measure(20, 200, lambda: invoke(delayed_tool, "What's the weather in Taipei?")),
            )
        ]
    )

    async def concurrent_batch():
        await asyncio.gather(
            *[
                tool.ainvoke(
                    {"messages": [{"role": "user", "content": "What's the weather in Taipei?"}]}
                )
                for _ in range(50)
            ]
        )

    results.update(
        [
            stats(
                "tool_loop_concurrent_50_batch",
                5,
                measure(5, 30, lambda: asyncio.run(concurrent_batch())),
            )
        ]
    )

    print(json.dumps({"side": "langchain-python", "scenarios": results}))


if __name__ == "__main__":
    main()
