import { describe, expect, it } from 'vitest';
import { buildCronSchedule, computeNextCronRuns, parseCronSchedule } from './cronSchedule';

describe('security schedule preview', () => {
  it('shows three weekly runs in the configured timezone', () => {
    const from = new Date('2026-11-23T00:00:00Z');
    expect(computeNextCronRuns('0 0 9 ? * MON', 'Asia/Tokyo', 3, from)).toEqual([
      '2026-11-30 09:00',
      '2026-12-07 09:00',
      '2026-12-14 09:00',
    ]);
  });

  it('keeps steps that do not divide a day as custom expressions', () => {
    const cron = '0 15 */5 * * ?';
    const parsed = parseCronSchedule(cron);
    expect(parsed.mode).toBe('custom');
    expect(buildCronSchedule(parsed)).toBe(cron);
  });

  it('does not preview a five-field expression or silently substitute a timezone', () => {
    expect(computeNextCronRuns('0 9 * * *', 'Asia/Tokyo')).toEqual([]);
    expect(computeNextCronRuns('0 0 9 * * ?', 'Invalid/Zone')).toEqual([]);
  });
});
