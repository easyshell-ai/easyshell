# P5 team page integration

Router: default export `src/pages/ai/team/index.tsx`, mount at `/ai/team`.
Existing sessions use `/ai/team?session=<id>`; an empty locator shows the explicit
title + GROUP creation form. No automatic create on route load. All creates are
global (`resourceAgentId: null`). Main owns router/navigation and both locale files.

`translations.ts` is the complete `teamPage.*` Chinese fallback inventory. Install
each entry into zh-CN and en-US before shipping. Presentation owns `teamChat.*`.

Reception keys live only in an in-memory map scoped to authentication epoch and
session (or the current create operation). Route remount/manual refresh and HTTP
timeout recover via lookup of the original key. A full browser reload loses this
memory by design; no storage is written and no automatic write occurs on reload.
ACCEPTED and ambiguous transport errors block new writes until lookup converges.
APPLIED loads authoritative history and referenced Work; it is never an AI reply.

Polling uses awaited single-flight refreshes, a 2s interval after completion,
hidden-tab pause and a 150-refresh foreground bound. Manual refresh remains
available afterwards. Topic/session/account changes invalidate response application
and cancel the old polling timer. Frozen API functions do not expose AbortSignal,
so an already-issued HTTP request can finish but cannot update the new context.

This first page replaces and deduplicates the latest 100-message history window
on refresh; it does not merge older pages, read event cursors, or start an SSE
stream. The history snapshot watermark is never fed into a history cursor.
Work list uses latest 100 entries plus APPLIED referenced work reads. Older-history
pagination and an event replay UI are not exposed in this initial page.

Only ACTIVE participants in this session may become structured ADDRESS recipients;
reply targets must be messages already read in the same session. Sender identity
is never synthesized. Revisions stay strings. Only the composer calls send.

The actual view export is passed `cancellationAvailable` for the currently loaded
authenticated session. Execution qualification and archival do not block requests
to cancel existing work. Backend denial remains authoritative; successful cancel
shows only the returned Work (including CANCELLING), never local termination.
UNKNOWN has query only and never a retry-send action.

Verification: `npx vitest run src/pages/ai/team` and
`npx eslint src/pages/ai/team`. No new dependencies, full build, commit or deployment.
