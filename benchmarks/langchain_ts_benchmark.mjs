import { createAgent, createMiddleware, tool, ProviderStrategy } from "langchain";
import { BaseChatModel } from "@langchain/core/language_models/chat_models";
import { AIMessage, AIMessageChunk, ToolMessage } from "@langchain/core/messages";
import { ChatGenerationChunk } from "@langchain/core/outputs";
import { z } from "zod";

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

class FakeModel extends BaseChatModel {
  constructor(mode = "tool", delayMs = 0, chunks = 100) {
    super({});
    this.mode = mode;
    this.delayMs = delayMs;
    this.chunks = chunks;
  }

  _llmType() {
    return "fake";
  }

  bindTools() {
    return this;
  }

  reply(messages) {
    const last = messages[messages.length - 1];
    if (this.mode === "structured") {
      return new AIMessage('{"label":"positive","score":0.9}');
    }
    if (last instanceof ToolMessage) {
      return new AIMessage("It is sunny in Taipei.");
    }
    if (this.mode === "tool") {
      return new AIMessage({
        content: "",
        tool_calls: [
          { name: "get_weather", args: { city: "Taipei" }, id: "call_1", type: "tool_call" },
        ],
      });
    }
    return new AIMessage("Hello from the fake model.");
  }

  async _generate(messages) {
    if (this.delayMs) await sleep(this.delayMs);
    const msg = this.reply(messages);
    return { generations: [{ text: msg.content, message: msg }] };
  }

  async *_streamResponseChunks(messages, options, runManager) {
    for (let i = 0; i < this.chunks; i++) {
      await runManager?.handleLLMNewToken("token ");
      yield new ChatGenerationChunk({
        text: "token ",
        message: new AIMessageChunk("token "),
      });
    }
  }
}

const getWeather = tool(async ({ city }) => `Sunny in ${city}`, {
  name: "get_weather",
  description: "Get the current weather for a city.",
  schema: z.object({ city: z.string() }),
});

const passThrough = createMiddleware({
  name: "PassThrough",
  beforeAgent: async () => undefined,
  beforeModel: async () => undefined,
  wrapModelCall: async (request, handler) => handler(request),
  wrapToolCall: async (request, handler) => handler(request),
  afterModel: async () => undefined,
  afterAgent: async () => undefined,
});

function toolAgent(mode = "tool", delayMs = 0, middleware = false) {
  return createAgent({
    model: new FakeModel(mode, delayMs),
    tools: [getWeather],
    systemPrompt: "You are a helpful assistant.",
    middleware: middleware ? [passThrough] : [],
  });
}

function stats(name, warmup, samplesNs) {
  const ordered = [...samplesNs].sort((a, b) => a - b);
  const percentile = (p) =>
    ordered[Math.max(1, Math.ceil((p / 100) * ordered.length)) - 1] / 1000;
  const meanUs = samplesNs.reduce((a, b) => a + b, 0) / samplesNs.length / 1000;
  return [
    name,
    {
      n: samplesNs.length,
      warmup,
      mean_us: Math.round(meanUs * 100) / 100,
      p50_us: Math.round(percentile(50) * 100) / 100,
      p95_us: Math.round(percentile(95) * 100) / 100,
      p99_us: Math.round(percentile(99) * 100) / 100,
      max_us: Math.round((ordered[ordered.length - 1] / 1000) * 100) / 100,
      ops_per_sec: Math.round((1_000_000 / meanUs) * 10) / 10,
    },
  ];
}

async function measure(warmup, iterations, block) {
  for (let i = 0; i < warmup; i++) await block();
  const samples = [];
  for (let i = 0; i < iterations; i++) {
    const start = process.hrtime.bigint();
    await block();
    samples.push(Number(process.hrtime.bigint() - start));
  }
  return samples;
}

const invoke = (agent, text) => agent.invoke({ messages: [{ role: "user", content: text }] });

async function main() {
  if (process.argv[2] === "cold") {
    const agent = toolAgent();
    const result = await invoke(agent, "What's the weather in Taipei?");
    console.log(result.messages[result.messages.length - 1].content);
    return;
  }

  const results = {};
  const add = ([name, value]) => {
    results[name] = value;
  };

  const simpleAgent = createAgent({
    model: new FakeModel("simple"),
    systemPrompt: "You are a helpful assistant.",
  });
  add(stats("simple_invoke", 1000, await measure(1000, 1000, () => invoke(simpleAgent, "Hi"))));

  const toolLoop = toolAgent();
  add(
    stats(
      "tool_loop",
      1000,
      await measure(1000, 1000, () => invoke(toolLoop, "What's the weather in Taipei?")),
    ),
  );

  const toolMiddleware = toolAgent("tool", 0, true);
  add(
    stats(
      "tool_loop_middleware",
      1000,
      await measure(1000, 1000, () => invoke(toolMiddleware, "What's the weather in Taipei?")),
    ),
  );

  const structuredAgent = createAgent({
    model: new FakeModel("structured"),
    systemPrompt: "You are a helpful assistant.",
    responseFormat: ProviderStrategy.fromSchema(
      z.object({ label: z.string(), score: z.number() }),
    ),
  });
  add(
    stats(
      "structured_output",
      1000,
      await measure(1000, 1000, () => invoke(structuredAgent, "Classify")),
    ),
  );

  const streamingAgent = createAgent({
    model: new FakeModel("simple"),
    systemPrompt: "You are a helpful assistant.",
  });
  const ttftSamples = [];
  const streamOnce = async () => {
    const start = process.hrtime.bigint();
    let first = true;
    const stream = await streamingAgent.stream(
      { messages: [{ role: "user", content: "Write tokens." }] },
      { streamMode: "messages" },
    );
    for await (const [chunk] of stream) {
      if (first && chunk.content) {
        ttftSamples.push(Number(process.hrtime.bigint() - start));
        first = false;
      }
    }
  };
  add(stats("streaming_100_chunks", 100, await measure(100, 300, streamOnce)));
  add(stats("streaming_ttft", 100, ttftSamples.slice(-300)));

  add(stats("agent_creation", 200, await measure(200, 1000, async () => toolAgent("tool", 0, true))));

  const delayedTool = toolAgent("tool", 10);
  add(
    stats(
      "tool_loop_10ms_delay",
      20,
      await measure(20, 200, () => invoke(delayedTool, "What's the weather in Taipei?")),
    ),
  );

  add(
    stats(
      "tool_loop_concurrent_50_batch",
      5,
      await measure(5, 30, () =>
        Promise.all(
          Array.from({ length: 50 }, () => invoke(toolLoop, "What's the weather in Taipei?")),
        ),
      ),
    ),
  );

  console.log(JSON.stringify({ side: "langchain-ts", scenarios: results }));
}

await main();
