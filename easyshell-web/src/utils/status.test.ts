import { describe, expect, it } from 'vitest';
import { jobStatusMap, taskStatusMap } from './status';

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
});
