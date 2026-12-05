import { describe, expect, it } from 'vitest';
import { jobStatusMap, taskStatusEntry, taskStatusMap } from './status';

describe('backend task/job state contracts', () => {
  it('does not confuse failed, timeout and cancelled jobs with task statuses', () => {
    expect(taskStatusMap[3].text).toBe('status.task.partialFailed');
    expect(jobStatusMap[3].text).toBe('status.task.failed');
    expect(jobStatusMap[4].text).toBe('status.task.timeout');
    expect(jobStatusMap[5].text).toBe('status.task.cancelled');
  });
  it('keeps task confirmation separate from unresolved task and job UNKNOWN', () => {
    expect(taskStatusMap[6].text).toBe('status.task.confirmation');
    expect(taskStatusMap[7]).toEqual({ color: 'warning', text: 'status.task.unknown' });
    expect(jobStatusMap[6]).toEqual({ color: 'warning', text: 'status.task.unknown' });
  });

  it('distinguishes rejected and expired approvals from execution timeouts', () => {
    expect(taskStatusEntry({ status: 5, approvalStatus: 'rejected' }).text).toBe('status.task.rejected');
    expect(taskStatusEntry({ status: 5, approvalStatus: 'expired' }).text).toBe('status.task.expired');
    expect(taskStatusEntry({ status: 5 }).text).toBe('status.task.rejectedOrExpired');
    expect(jobStatusMap[4].text).toBe('status.task.timeout');
  });
});
