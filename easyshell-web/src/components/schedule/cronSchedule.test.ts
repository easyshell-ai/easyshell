import { describe, expect, it } from 'vitest';
import { buildCronSchedule, parseCronSchedule } from './cronSchedule';
import { occurrenceInstant, zoneTime } from '../../utils/timeZone';

describe('security schedule preview', () => {
  it('distinguishes the two New York slots and converts the same instant in Kathmandu', () => {
    const one = '2027-11-07T05:30:00Z';
    const two = '2027-11-07T06:30:00Z';
    expect(zoneTime(one, 'America/New_York')).toBe('2027-11-07 01:30:00 UTC-04:00');
    expect(zoneTime(two, 'America/New_York')).toBe('2027-11-07 01:30:00 UTC-05:00');
    expect(zoneTime(two, 'Asia/Kathmandu')).toBe('2027-11-07 12:15:00 UTC+05:45');
  });

  it.each(['+05:45', 'UTC+05:45', 'GMT+05:45', 'UT+0545'])('displays a legacy %s schedule in its own day', zone => {
    expect(zoneTime('2027-01-31T19:15:00Z', zone)).toBe('2027-02-01 01:00:00 UTC+05:45');
  });

  it('keeps the sign and second precision of an older offset without guessing invalid zones', () => {
    const instant = '2027-01-01T01:00:00Z';
    expect(zoneTime(instant, 'UTC-03:30:15')).toBe('2026-12-31 21:29:45 UTC-03:30:15');
    expect(zoneTime(instant, 'Z')).toBe('2027-01-01 01:00:00 UTC');
    expect(zoneTime(instant, 'Invalid/Zone')).toBe(instant);
  });

  it('keeps steps that do not divide a day as custom expressions', () => {
    const cron = '0 15 */5 * * ?';
    const parsed = parseCronSchedule(cron);
    expect(parsed.mode).toBe('custom');
    expect(buildCronSchedule(parsed)).toBe(cron);
  });

  it('does not turn a legacy wall time into a browser-local instant', () => {
    expect(occurrenceInstant('2027-11-07T01:30:00')).toBeNull();
    expect(occurrenceInstant('2027-11-07T01:30:00', Date.parse('2027-11-07T06:30:00Z')))
      .toBe('2027-11-07T06:30:00.000Z');
  });
});
