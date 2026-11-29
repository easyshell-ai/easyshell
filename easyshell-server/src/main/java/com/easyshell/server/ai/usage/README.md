# Actual usage first batch

`GET /api/ai/usage?from=2026-11-01T00:00:00Z&to=2026-11-02T00:00:00Z&groupBy=DAY&page=0&size=20`

Returns the existing `R<Report>` envelope. All active user accounts can read global data through
`LiteUserAccess`; anonymous, disabled and agent identities cannot read this endpoint.

## Frontend contract

- `from`, `to`: required ISO instants with offset; half-open `[from,to)`, at most 31 days.
- `groupBy`: `DAY` (default), `MODEL`, `AGENT`, `SESSION`. Daily buckets always use UTC.
- Optional exact filters: `model` (model name), `agentId` (speaker agent identity), `sessionId`.
- `page`: zero-based, 0..10000; `size`: 1..100, default 20. Groups sort by key ascending.
- `items`: `{key, usage}`; `totals` covers all matching groups, independent of pagination.
- `totalGroups` counts groups, not call rows. Empty days are not filled.
- `MODEL` key is `provider/model`; absent snapshot model is `UNKNOWN`. Config snapshots,
  endpoints, credentials, raw usage JSON and prompts are never returned.
- `coverage=TEAM_AND_RECORDED_CHAT` merges the team ledger with actual chat observations.
  `chatCoverage=RECORDED_INVOCATIONS_ONLY`, `historicalChatCovered=false` and
  `legacyChatCovered=false` explicitly avoid claiming full legacy/historical coverage.
  `firstRecordedChatAt` is the earliest stored chat invocation time globally (nullable),
  **not** a guarantee that all calls since that instant were captured.
- Requests selecting more than 10,000 candidate team model rows return business code 400
  `USAGE_RANGE_TOO_DENSE_NARROW_RANGE`; narrow time, agent or session. The model filter is applied
  after the bounded snapshot read, so it does not bypass this candidate limit.

Each `usage` contains:

- `recordedCalls`: model ledger records, including queued, pending and not-sent records.
- `calls`: confirmed provider responses (REPORTED usage or SUCCEEDED call); NOT_SENT excluded.
- `unknownCalls`: terminal records whose provider invocation cannot be confirmed, excluding pending.
- `unknownUsageCalls`: terminal records lacking valid reported input/output, including uncertain calls.
- `pendingCalls`: QUEUED or RUNNING records, excluded from confirmed/unknown terminal counts.
- `notSentCalls`: explicitly NOT_SENT records, excluded from confirmed calls and tokens.
- `knownInputTokens`, `knownOutputTokens`: sum of valid nonnegative integral provider-reported values.
- `inputTokens`, `outputTokens`: the above sums only when `complete=true`; otherwise null.
- `complete`: no pending records or terminal usage gaps **within the selected team ledger rows**.
  It never implies platform-wide coverage. The frontend must preserve null and show coverage.

Time filtering and DAY grouping use the ledger's immutable `created_at` (admission time),
interpreted as UTC, consistent with the team runtime clock. Later settlement updates the usage
in the original admission bucket. This endpoint is a current projection, not an immutable export.

## Sources and limitations

Reads `ai_team_call` (`call_kind=MODEL`) left joined with `ai_team_model_input` by session/input id,
plus `ai_chat_actual_usage`. Candidate limit applies to the combined rows before model filtering.
Only `usage_status=REPORTED` and valid `usage_json.inputTokens/outputTokens` enter actual sums.
Malformed or absent reported tokens remain unknown. `reserved_tokens`, `settled_tokens`,
`input_token_count`, max output and work-item budget counters are never read as actual usage.
Team adapter requires genuine nonempty native provider usage and validates input+output=total;
missing provider usage stays UNKNOWN. Failed/cancelled/uncertain outcomes can remain unknown.
Tool, consultation bookkeeping and legacy orchestration are not counted as model calls themselves.
Every actual MODEL ledger row is counted once, including planning/expert/result phases.

V1_2_24 adds `ai_chat_actual_usage` for provider observations that have no existing ledger.
It stores no prompts, prices or budget estimates and deliberately retains history without a
session-deletion foreign key. Historical unrecorded usage cannot be reconstructed.

## Legacy persistence handoff

`ActualUsageRecorder` now has a real `JdbcActualUsageRecorder` Spring bean using REQUIRES_NEW.
Each call returns after persistence; failures propagate. This lane does not modify the engine,
so automatic capture begins only when the owning agent connects the following calls.

Use one stable `invocationId` per provider request, not per stream chunk or chat message.
Recommended: `chat:` + UUID, generated inside the subscription/request attempt. Retry attempts
get distinct ids; repeated lifecycle observations reuse the id and immutable dimensions/time.
The table primary key and row lock make repeated and concurrent observations idempotent.
Source namespaces are disjoint: team calls exist only in `ai_team_call`, never mirrored to chat;
the recorder rejects reserved `team:` ids. There is no heuristic deduplication by session/model/time,
which would erase legitimate repeated calls. Two distinct requests require distinct ids.

Minimal API (constructor-inject `ActualUsageRecorder`):

```java
var id = "chat:" + java.util.UUID.randomUUID();
var started = java.time.Instant.now();
recorder.record(new ActualUsageRecorder.Observation(id, sessionId, agentId,
        effectiveProvider, effectiveModel, started,
        ActualUsageRecorder.Outcome.RUNNING, null, null));
// After completion with validated native provider usage:
recorder.record(new ActualUsageRecorder.Observation(id, sessionId, agentId,
        effectiveProvider, effectiveModel, started,
        ActualUsageRecorder.Outcome.REPORTED, inputTokens, outputTokens));
```

For missing provider usage, timeout, cancellation or transport failure, record UNKNOWN with null
tokens. NOT_SENT is valid only with proof no dispatch occurred. RUNNING remains visible as pending
after a crash; this module does not infer completion or redispatch anything. RUNNING can become
any terminal outcome; UNKNOWN can later become REPORTED with native evidence. Conflicting reported
values or immutable dimensions are rejected; delayed RUNNING retries do not overwrite terminal data.

Engine integration points (method names are authoritative as line numbers move):

- `executeAgenticLoop`: each `chatModel.stream(prompt)` attempt inside the model iteration.
- `executeSubAgentLoop`: each `chatModel.stream(p)` attempt; preserve session context
  and the actual selected agent identity/model, not the coordinator's model.
- `generatePlan`: each `plannerModel.stream(prompt)` attempt, using the effective planner model.
- Read-only `runStream` helper can be wrapped by its owning agent, but needs explicit invocation
  context because it currently receives only a supplier.

Record RUNNING immediately before dispatch, outside the cancelled orchestration run guard so final
UNKNOWN can still be persisted after cancellation. Retain only the latest cumulative native usage
per stream; do not sum repeated cumulative chunks. Require nonempty native usage, nonnegative input/
output, and input+output=total, as the team adapter does; Spring EmptyUsage/default zeros are UNKNOWN.
Persist the final observation on completion/error/cancellation exactly once (idempotence handles
repeated callbacks). Record provider usage even if generated text later fails application validation.
Storage failures must be surfaced to the owning call path; never silently claim capture succeeded.

## Verification

`ActualUsageServiceTest` uses synthetic H2 ledger projection fixtures to check UTC bounds, filters,
grouping/paging, malformed usage, unknown/not-sent/pending, candidate limits and recorder validation.
`ActualUsageControllerTest` checks active cross-user global access and rejection of invalid identities.
These tests do not claim real inference, production MySQL migration coverage or full HTTP filter wiring.
`JdbcActualUsageRecorderTest` applies the real SQL migration, checks schema constraints, concurrent
duplicates, immutable terminal conflicts and persistence across an outer transaction rollback via
the Spring transaction proxy. The merged query test verifies team+chat sums and pending gaps.
No Gradle was run in this agent lane; 11 tests passed with direct javac `--release 17` and JUnit
against cached jars and existing compiled project classes, executed by the available JDK 21.
This is not a substitute for the parent session's normal Gradle/Java 17 checks or MySQL validation.
