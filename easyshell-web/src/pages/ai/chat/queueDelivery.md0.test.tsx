import { describe, it } from 'vitest';

/**
 * MD-0 reproductions for chat delivery (§1.3). The MD-1 fix replaces the old
 * send-now flow with one server call and turns these into executable tests in
 * queueSendNow.test.ts / useChatResumeSignals.test.tsx / useAiChatRecovery.test.tsx.
 */
describe.skip('MD-0 chat delivery defects (enabled by MD-1)', () => {
  it('running send-now keeps the row queued and executes it once after the current answer', () => {
    // Before MD-1: sendQueuedNow() called chat.handleSteer() then completeChatQueue().
    // complete() only deletes SENDING rows, so the PENDING row survived and the
    // dispatcher sent the same message again after the answer.
    // Manual: queue one message, start a long answer, click 立即发送, wait for the
    // answer to finish, and observe two executions before the fix / one after.
  });

  it('queued messages wait while the AI question is WAITING_INPUT and the question is not cancelled', () => {
    // Before MD-1: queued dispatch only checked ai_chat_run_snapshot.finished=FALSE.
    // A WAITING_INPUT run is finished=true, so the queued message started a new run
    // and cancelWaitingForNewMessage() cancelled the pending question.
    // Manual: queue one message, let the AI ask a question, wait > poll interval and
    // confirm the queued row is still PENDING and the question card remains.
  });

  it('steer text is filtered for the model while history keeps the original', () => {
    // Before MD-1: injectPendingSteers/closeAndDrain added new UserMessage(text)
    // directly to the current messages. Use a fake sk- key in a steer and inspect
    // the provider request; history still shows the original text.
  });

  it('send-now on an attachment row while busy keeps the row and its attachment', () => {
    // Before MD-1: the busy path converted the row into a text-only steer and the
    // attachments were dropped. Manual: queue an attachment message, start a long
    // answer, click 立即发送, confirm the row stays queued with its attachment.
  });

  it('the 21st steer returns 429 and the first 20 remain', () => {
    // MD-0 cannot hit the in-memory gate through HTTP: POST /steer returns 409 when
    // no run is active and has no 429 branch. Manual reproduction is documented in
    // AiChatQueueDeliveryMd0Test.steerOverLimitReturns429AndKeepsTheFirstTwenty.
    // MD-3 owns the persistent 429 behaviour.
  });
});
