import { z } from "zod";
import { EasyShellError } from "./errors.js";
import { idParam } from "./tools/params.js";

const id = idParam("Chat ID");
const code = z.string().regex(/^[A-Z][A-Z0-9_]{0,63}$/);
const messageId = z.int().positive().nullish();
const contentLimit = 16_000;

const submission = z.object({
  status: z.enum(["ASSOCIATED", "UNKNOWN", "ABANDONED", "RETIRED"]),
  retryable: z.boolean().optional(),
  runId: id.nullish(),
  sessionId: id.nullish(),
  canRetire: z.boolean().optional(),
  sessionUnavailable: z.boolean().optional(),
  run: z.unknown().optional(),
});

const recovery = z.object({
  sessionId: id,
  recoveryScope: code.optional(),
  runtimeStatus: code.optional(),
  assistantMessageId: messageId,
  responseSource: code.optional(),
  run: z.unknown().optional(),
});

const snapshot = z.object({
  runId: id,
  sessionId: id,
  status: code,
  finalized: z.boolean().catch(false),
  assistantMessageId: messageId,
  recoveryScope: code.optional(),
  contentTruncated: z.boolean().optional(),
  errorCode: code.nullish().catch(undefined),
  content: z.unknown().optional(),
  presentationEvents: z.unknown().optional(),
});

const decimalId = z.string().regex(/^[1-9]\d{0,18}$/);
const workflowResult = z.object({
  schemaVersion: z.literal(1),
  callId: z.string().min(1).max(128),
  toolName: z.enum(["createWorkflowDraft", "readWorkflow", "validateWorkflowDefinition", "saveWorkflowDraft"]),
  result: z.object({
    status: z.enum(["SUCCEEDED", "INVALID", "CONFLICT", "NOT_FOUND", "FORBIDDEN", "FAILED"]),
    code: z.string().regex(/^WORKFLOW_[A-Z0-9_]{1,96}$/),
    resourceRef: z.object({ type: z.literal("workflow"), id: decimalId, versionId: decimalId.optional() }).optional(),
    draftId: z.int().positive().optional(),
    baseVersion: z.int().nonnegative().optional(),
    definitionSha256: z.string().regex(/^[a-f0-9]{64}$/).optional(),
    validationValid: z.boolean().optional(),
  }),
});

function workflowResults(events: unknown) {
  if (!Array.isArray(events)) return;
  const results = new Map<string, z.infer<typeof workflowResult>>();
  for (const event of events) {
    if (event?.type !== "TOOL_RESULT" || !event.workflowDraftResult) continue;
    const parsed = workflowResult.safeParse(event.workflowDraftResult);
    if (!parsed.success || parsed.data.callId !== event.callId || parsed.data.toolName !== event.toolName) continue;
    results.set(parsed.data.callId, parsed.data);
    if (results.size === 128) break;
  }
  return results.size ? [...results.values()] : undefined;
}

function invalidResponse(): never {
  throw new EasyShellError("Invalid chat response.", 200, "INVALID_RESPONSE");
}

export function projectRun(value: unknown, expected: { runId?: string; sessionId?: string }, includeContent = false) {
  const parsed = snapshot.safeParse(value);
  if (!parsed.success) invalidResponse();
  const { content, presentationEvents, ...run } = parsed.data;
  if ((expected.runId !== undefined && run.runId !== expected.runId)
    || (expected.sessionId !== undefined && run.sessionId !== expected.sessionId)) invalidResponse();

  if (!includeContent || !run.finalized || !expected.runId || !expected.sessionId) return run;
  const reply = typeof content === "string" ? content.slice(0, contentLimit).replace(/[\uD800-\uDBFF]$/, "") : undefined;
  return {
    ...run,
    content: reply,
    contentTruncated: run.contentTruncated === true || (reply !== undefined && reply !== content),
    toolResults: workflowResults(presentationEvents),
  };
}

export function readSubmission(value: unknown, expectedSessionId?: string) {
  const parsed = submission.safeParse(value);
  if (!parsed.success) invalidResponse();
  const { runId, sessionId, status } = parsed.data;
  if (status === "ASSOCIATED" && (!runId || !sessionId || (expectedSessionId && sessionId !== expectedSessionId))) {
    invalidResponse();
  }
  if (status !== "ASSOCIATED" && (runId || sessionId || parsed.data.run != null)) invalidResponse();
  return parsed.data;
}

export function projectSubmission(value: unknown) {
  const { run, ...receipt } = readSubmission(value);
  const { runId, sessionId } = receipt;
  return {
    ...receipt,
    run: run != null && runId && sessionId && !receipt.sessionUnavailable ? projectRun(run, { runId, sessionId }) : null,
  };
}

export function projectRecovery(value: unknown, sessionId: string) {
  const parsed = recovery.safeParse(value);
  if (!parsed.success || parsed.data.sessionId !== sessionId) invalidResponse();
  const { run, ...metadata } = parsed.data;
  return { ...metadata, run: run == null ? null : projectRun(run, { sessionId }) };
}
