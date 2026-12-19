# Ktor error mapping

The built-in JSON and SSE routes map a run failure to an HTTP status
and a structured error body `{error: {type, message, retryable,
code}}`. The SSE stream sends the same body as its terminal `error`
event. This table is checked against `kaitHttpError` by
`KtorErrorTableTest`, so the two cannot drift.

Explicit mappings by KAIT code:

| Code | HTTP | Error type | Retryable |
| --- | --- | --- | --- |
| KAIT-E101 | 422 | limit_exceeded | false |
| KAIT-E102 | 422 | limit_exceeded | false |
| KAIT-E103 | 504 | timeout | true |
| KAIT-E104 | 500 | tool_error | false |
| KAIT-E105 | 502 | structured_output | false |
| KAIT-E106 | 500 | checkpoint_failed | false |
| KAIT-E111 | 422 | budget_exceeded | false |
| KAIT-E112 | 422 | guardrail_tripwire | false |
| KAIT-E113 | 504 | tool_timeout | true |
| KAIT-E114 | 403 | tool_denied | false |
| KAIT-E117 | 422 | model_refusal | false |
| KAIT-E121 | 422 | answer_rejected | false |
| KAIT-E123 | 409 | unknown_outcome | false |
| KAIT-E124 | 409 | conversation_version_conflict | false |
| KAIT-E126 | 409 | execution_conflict | false |
| KAIT-E301 | 502 | provider_error | depends |
| KAIT-E302 | 429 | rate_limited | true |

`KAIT-E301` is retryable when the provider status is absent, 429, or
5xx; otherwise it is not retryable.

Every other KAIT code (KAIT-E100, KAIT-E107, KAIT-E118 to
KAIT-E120, KAIT-E122, KAIT-E125, KAIT-E127, KAIT-E207, and
KAIT-E209 to KAIT-E212) falls
back by outcome: configuration errors return HTTP 500 with error
type `configuration_error`, other failures return HTTP 500 with
error type `kait_error`; both are not retryable and keep their
KAIT code in the body. A failure that is not a Kait exception
returns HTTP 500, error type `internal_error`, no code, and no
internal detail.

Request-level failures before a run starts: missing authentication
returns HTTP 401 `unauthorized`; a malformed body, blank message,
or invalid conversation id returns HTTP 400 `bad_request`. Neither
is retryable.
