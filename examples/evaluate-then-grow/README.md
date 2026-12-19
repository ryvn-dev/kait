# Evaluate-then-grow (Kait Labs)

Concept reproduction of DAGent's evaluate-then-grow planning
(NeurIPS 2026), in plain Kotlin over Kait primitives. This reproduces
the algorithm concept only — not the paper's training method (DAGRPO)
and not its benchmark results.

Instead of planning everything up front, a planner looks at the
evidence so far and either declares it enough or proposes only the
next batch of lookup tasks. Each batch runs in parallel with
`async`/`awaitAll`; findings feed the next evaluation round. The whole
run sits inside one `withBudget`, so planner and researcher calls share
one ceiling.

`fixedPlan` is the baseline: every task decided before any evidence,
run in order. The tests compare the two on the same scripted
`FakeModel` sources — same model, same tools — and count tool calls:
when the first evidence already answers the question, growing spends
one lookup where the fixed plan spends three. That is a scripted
illustration of the mechanism, not a quality claim; a real comparison
needs a live model, fixed tasks, and the metric set in the harness
research-lab notes (success, tokens, latency, duplicate work).

Run offline (scripted FakeModel):

```bash
./gradlew :examples:evaluate-then-grow:run
./gradlew :examples:evaluate-then-grow:test
```

Set `OPENAI_API_KEY` (and optionally `OPENAI_MODEL`, default
`gpt-6-luna`) to run against a real model.
