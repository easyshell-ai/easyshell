import { McpServer } from "@modelcontextprotocol/sdk/server/mcp.js";
import { z } from "zod";
import { chatRequestId, idParam } from "./params.js";
import type { EasyShellClient } from "../client.js";
import { projectRecovery, projectRun } from "../chat-projection.js";
import { EasyShellError } from "../errors.js";
import { pickFields, readOnlyHints, toolResult } from "./result.js";

const chatPath = "/api/v1/ai/chat";
const sessionInput = { sessionId: idParam("Existing EasyShell chat session ID") };
const submissionRequestId = chatRequestId.unwrap()
  .describe("Original requestId from ai_chat or send_notification (16–128 ASCII token characters)");

function chatSessionPath(sessionId: string | null | undefined): string | undefined {
  return sessionId ? `/ai/chat?session=${encodeURIComponent(sessionId)}` : undefined;
}

function chatResult(request: Promise<unknown>) {
  return toolResult(request.catch(error => {
    const code = error instanceof EasyShellError ? error.code : "UNKNOWN";
    throw new EasyShellError("Chat request failed.", error instanceof EasyShellError ? error.statusCode : 0, code);
  }));
}

export function registerAiChatTools(server: McpServer, client: EasyShellClient) {
  server.tool(
    "ai_chat",
    "Send a new message to EasyShell chat and return its finalized answer or current status. Recover with get_chat_submission using the original requestId; never resend for recovery. For input or approval, open the session in EasyShell.",
    {
      message: z
        .string()
        .describe(
          "Natural language instruction, e.g. 'Check disk usage on all production hosts'"
        ),
      sessionId: idParam("Session ID for conversation continuity").optional(),
      targetAgentIds: z.array(idParam("Host ID")).optional().describe("Limit execution to specific hosts"),
      requestId: chatRequestId.describe("Set a unique requestId before sending. Recover a lost response with get_chat_submission using this ID."),
      executionMode: z.enum(["PLAN", "BUILD"]).optional()
        .describe("PLAN can analyze and record chat and preparation notes but does not make host changes. BUILD can request operations subject to server approval rules and is the server default."),
    },
    ({ requestId, ...request }) => chatResult(client.chat(request, requestId)),
  );

  server.tool(
    "get_chat_submission",
    "Look up the original Chat or notification submission by requestId for this account. Returns receipt and original run status only. NOT_FOUND or UNKNOWN does not prove the submission did not start; do not resend to recover.",
    { requestId: submissionRequestId },
    readOnlyHints,
    ({ requestId }) => chatResult(client.getChatSubmission(requestId).then(submission => ({
      requestId,
      ...submission,
      sessionPath: submission.sessionUnavailable ? undefined : chatSessionPath(submission.sessionId),
    }))),
  );

  server.tool(
    "get_chat_run",
    "Read an exact run's status and optionally its recorded assistant reply. A finalized WAITING_INPUT run can have a successor; use get_chat_session_recovery to check the session. If the run is gone, recover via its session without resending.",
    {
      runId: idParam("Exact EasyShell chat run ID"),
      sessionId: idParam("Matching session ID from the receipt or session recovery. Required to include content.").optional(),
      includeContent: z.boolean().default(false).optional()
        .describe("With sessionId, include up to 16,000 characters of the finalized reply and trusted workflow results. Defaults to false."),
    },
    readOnlyHints,
    ({ runId, sessionId, includeContent }) => chatResult(
      client.get(`${chatPath}/runs/${runId}`).then(run => projectRun(run, { runId, sessionId }, includeContent)),
    ),
  );

  server.tool(
    "get_chat_session_recovery",
    "Read a session's active or latest recoverable run, which may differ from the original submission's run after user input. Use the returned sessionId and run.runId with get_chat_run to read its reply. Open the session in EasyShell for decisions.",
    sessionInput,
    readOnlyHints,
    ({ sessionId }) => chatResult(client.get(`${chatPath}/sessions/${sessionId}/recovery`, {
      messageLimit: "1",
    }).then(recovery => ({
      ...projectRecovery(recovery, sessionId),
      sessionPath: chatSessionPath(sessionId),
    }))),
  );

  server.tool(
    "list_chat_approval_history",
    "Read recorded Shell approval states and associated task references for this account in a chat session. Does not decide approvals. If a dispatch exists, use dispatchedTaskId to check execution.",
    sessionInput,
    readOnlyHints,
    ({ sessionId }) => chatResult(client.get<unknown[]>(`${chatPath}/sessions/${sessionId}/approval-history`)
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
    ({ sessionId }) => chatResult(client.get<unknown[]>(`${chatPath}/sessions/${sessionId}/shell-invocations`)
      .then(invocations => invocations.map(invocation => pickFields(invocation, [
        "invocationId", "originRunId", "assistantMessageId", "toolName", "approvalTaskId", "dispatchedTaskId",
        "approvalStatus", "executionStatus", "receiptAvailable", "createdAt",
      ])))),
  );
}
