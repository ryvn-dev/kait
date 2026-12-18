# Framework overhead benchmarks

These benchmarks compare Kait against LangChain Python and LangChain
TypeScript (`create_agent` / `createAgent`) doing identical work with a
fake chat model. No real API calls are made on any side: the fake model
returns scripted replies with zero latency, so what is measured is
framework overhead only.

## Scenarios

All three implementations run the same scenarios with the same prompts,
the same `get_weather(city)` tool, and the same reply texts:

1. `simple_invoke` — one model reply, no tools.
2. `tool_loop` — model requests one tool call, tool returns a fixed
   string, model replies.
3. `tool_loop_middleware` — scenario 2 with all six middleware hooks
   registered as pass-through.
4. `structured_output` — same small schema (`label`, `score`), fake
   model returns the same JSON.
5. `streaming_100_chunks` — fake model emits 100 chunks; total time and
   `streaming_ttft` (time to first chunk) are reported.
6. `agent_creation` — agent construction only.
7. `tool_loop_10ms_delay` — scenario 2 with a simulated 10 ms delay per
   model call, to show overhead as a share of model latency.
8. `tool_loop_concurrent_50_batch` — 50 concurrent tool-loop invokes,
   measured as one batch.

## Methodology

- Warmup iterations run before measuring (1000 for invoke scenarios,
  100 for streaming, 200 for creation); counts are reported per scenario.
- Per-iteration latency is measured with a monotonic clock
  (`System.nanoTime`, `time.perf_counter_ns`, `process.hrtime.bigint`).
- Reported per scenario: n, mean, p50, p95, p99, max, throughput
  (ops/sec derived from the mean). Fast scenarios use 1000 measured
  iterations; streaming uses 300.
- Sequential single-threaded execution is the headline; the concurrency
  scenario is secondary.
- Cold start is measured separately: process start to first completed
  tool-loop invoke (`cold` argument), several runs per side.
- Each side is run at least twice and both runs are reported; no
  cherry-picking.
- Versions (Kotlin, JDK, Python, Node, langchain, @langchain/core,
  zod, pydantic) and machine specs are recorded with the results.

## Caveats

- This measures framework overhead with a fake model, not real API
  latency. With a real model call taking hundreds of milliseconds, the
  overhead differences are a small share of end-to-end time; the 10 ms
  delay scenario quantifies that share at a low-latency extreme.
- JVM JIT warmup is excluded from steady-state numbers and included in
  cold start.
- LangChain Python and TypeScript run on a graph runtime (LangGraph)
  with checkpointing, callbacks, and tracing hooks that Kait does not
  have; part of the gap is feature surface, not pure inefficiency.

## Running

Kotlin (from the repository root):

```bash
./gradlew :examples:benchmark:run
./gradlew :examples:benchmark:run --args=cold
```

Python:

```bash
python -m venv .venv
.venv/bin/pip install langchain
.venv/bin/python benchmarks/langchain_benchmark.py
```

TypeScript:

```bash
cd benchmarks && npm install langchain @langchain/core zod
node benchmarks/langchain_ts_benchmark.mjs
```

Each program prints one JSON object with per-scenario statistics.
