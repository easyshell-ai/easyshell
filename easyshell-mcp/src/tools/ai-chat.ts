import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { chatRequestId, idParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { toMcpError } from "../errors.js";
import { pickFields, readOnlyHints, toolResult } from "./result.js";

const chatPath = "/api/v1/ai/chat";
const maxRunContentLength = 16_000;
const runFields = [
  "runId", "sessionId", "status", "finalized", "assistantMessageId", "recoveryScope", "contentTruncated",
] as const;
const sessionInput = { sessionId: idParam("Existing EasyShell chat session ID") };
const submissionRequestId = chatRequestId.unwrap()
  .describe("Original requestId from ai_chat or send_notification (16–128 ASCII token characters)");

function chatSessionPath(sessionId: string | null | undefined): string | undefined {
  return sessionId ? `/ai/chat?session=${encodeURIComponent(sessionId)}` : undefined;
}

function chatRunResult(run: { content?: string; contentTruncated?: boolean }, includeContent?: boolean) {
  const metadata = pickFields(run, runFields);
  if (!includeContent || typeof run.content !== "string") return metadata;

  const truncated = run.content.length > maxRunContentLength;
  // Keep a Unicode character intact if it straddles the length limit.
  const boundary = run.content.codePointAt(maxRunContentLength - 1) ?? 0;
  const end = boundary > 0xffff ? maxRunContentLength - 1 : maxRunContentLength;
  return {
    ...metadata,
    content: run.content.slice(0, end),
    contentTruncated: truncated || run.contentTruncated === true,
  };
}

export function registerAiChatTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "ai_chat",
    "Send a new message to EasyShell chat and return its answer or current run status. To recover an existing submission, use get_chat_submission with the original requestId. If waiting for input or approval, open the session in EasyShell.",
    {
      message: z
        .string()
        .describe(
          "Natural language instruction, e.g. 'Check disk usage on all production hosts'"
        ),
      sessionId: idParam("Session ID for conversation continuity").optional(),
      targetAgentIds: z.array(idParam("Host ID")).optional().describe("Limit execution to specific hosts"),
      skipPlanning: z
        .boolean()
        .default(false)
        .optional()
        .describe("Skip BUILD orchestration planning; does not change the execution mode or approvals"),
      requestId: chatRequestId.describe("Set a unique requestId before sending. Recover a lost response with get_chat_submission using this ID."),
      executionMode: z.enum(["PLAN", "BUILD"]).optional()
        .describe("PLAN can analyze and record chat and preparation notes but does not make host changes. BUILD can request operations subject to server approval rules and is the server default."),
    },
    async ({ message, sessionId, targetAgentIds, skipPlanning, requestId, executionMode }) => {
      try {
        const result = await client.chat({
          message,
          sessionId,
          targetAgentIds,
          skipPlanning,
          executionMode,
        }, requestId);

        return {
          content: [{ type: "text" as const, text: JSON.stringify(result, null, 2) }],
        };
      } catch (error) {
        return toMcpError(error);
      }
    }
  );

  server.tool(
    "get_chat_submission",
    "Look up the original Chat or notification submission by requestId for this account. Returns receipt and original run status only. NOT_FOUND or UNKNOWN does not prove the submission did not start; do not resend to recover.",
    { requestId: submissionRequestId },
    readOnlyHints,
    ({ requestId }) => toolResult(client.getChatSubmission(requestId).then(submission => ({
      requestId,
      ...pickFields(submission, ["status", "retryable", "runId", "sessionId", "canRetire", "sessionUnavailable"]),
      run: submission.run == null ? null : pickFields(submission.run, runFields),
      sessionPath: submission.sessionUnavailable ? undefined : chatSessionPath(submission.sessionId),
    }))),
  );

  server.tool(
    "get_chat_run",
    "Read an exact run's status and optionally its recorded assistant reply. A finalized WAITING_INPUT run can have a successor; use get_chat_session_recovery to check the session. If the run is gone, recover via its session without resending.",
    {
      runId: idParam("Exact EasyShell chat run ID"),
      includeContent: z.boolean().default(false).optional()
        .describe("Include up to 16,000 characters of the recorded assistant reply. Defaults to false. Never includes events or transcripts."),
    },
    readOnlyHints,
    ({ runId, includeContent }) => toolResult(
      client.get<{ content?: string; contentTruncated?: boolean }>(`${chatPath}/runs/${runId}`)
        .then(run => chatRunResult(run, includeContent)),
    ),
  );

  server.tool(
    "get_chat_session_recovery",
    "Read a session's active or latest recoverable run, which may differ from the original submission's run after user input. Use the returned run.runId with get_chat_run to read its reply. Open the session in EasyShell for decisions.",
    sessionInput,
    readOnlyHints,
    ({ sessionId }) => toolResult(client.get<{ run: unknown }>(`${chatPath}/sessions/${sessionId}/recovery`, {
      messageLimit: "1",
    }).then(recovery => ({
      ...pickFields(recovery, ["sessionId", "recoveryScope", "runtimeStatus", "assistantMessageId", "responseSource"]),
      run: recovery.run == null ? null : pickFields(recovery.run, runFields),
      sessionPath: chatSessionPath(sessionId),
    }))),
  );

  server.tool(
    "list_chat_approval_history",
    "Read recorded Shell approval states and associated task references for this account in a chat session. Does not decide approvals. If a dispatch exists, use dispatchedTaskId to check execution.",
    sessionInput,
    readOnlyHints,
    ({ sessionId }) => toolResult(client.get<unknown[]>(`${chatPath}/sessions/${sessionId}/approval-history`)
      .then(approvals => approvals.map(approval => pickFields(approval, [
        "taskId", "runId", "toolCallId", "assistantMessageId", "dispatchedTaskId",
        "state", "approvalStatus", "confirmationStatus", "riskLevel", "createdAt",
      ])))),
  );

  server.tool(
    "list_chat_shell_invocations",
    "Read the recent Shell invocation, approval and dispatch receipts for this account in a chat session. Returns IDs and statuses, without command text or output.",
    sessionInput,
    readOnlyHints,
    ({ sessionId }) => toolResult(client.get<unknown[]>(`${chatPath}/sessions/${sessionId}/shell-invocations`)
      .then(invocations => invocations.map(invocation => pickFields(invocation, [
        "invocationId", "originRunId", "assistantMessageId", "toolName", "approvalTaskId", "dispatchedTaskId",
        "approvalStatus", "executionStatus", "receiptAvailable", "createdAt",
      ])))),
  );
}
