import { act, cleanup, render, screen } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { schedulePreview } from '../../api/scheduleCalendar';
import { CalendarPreview } from './CalendarFields';

vi.mock('react-i18next', () => ({ useTranslation: () => ({ t: (key: string) => key }) }));
vi.mock('../../api/scheduleCalendar', () => ({ schedulePreview: vi.fn() }));

afterEach(() => {
  cleanup();
  vi.useRealTimers();
  vi.resetAllMocks();
});

it('discards a delayed response after changing the schedule region and overlap policy', async () => {
  vi.useFakeTimers();
  const cron = '0 30 1 * * *';
  const fold = [
    { instant: '2027-11-07T05:30:00Z', local: '2027-11-07T01:30', offset: '-04:00' },
    { instant: '2027-11-07T06:30:00Z', local: '2027-11-07T01:30', offset: '-05:00' },
  ];
  let resolveOld!: (value: Awaited<ReturnType<typeof schedulePreview>>) => void;
  vi.mocked(schedulePreview).mockImplementationOnce(() => new Promise(resolve => { resolveOld = resolve; }))
    .mockResolvedValueOnce({ code: 200, message: '', data: fold });
  const page = render(<CalendarPreview cron={cron} zone="UTC" />);
  await act(() => vi.advanceTimersByTimeAsync(350));
  expect(schedulePreview).toHaveBeenCalledWith(cron, 'UTC', 'FIRST', expect.any(AbortSignal));
  page.rerender(<CalendarPreview cron={cron} zone="America/New_York" overlap="BOTH" />);
  expect(vi.mocked(schedulePreview).mock.calls[0][3].aborted).toBe(true);
  await act(() => vi.advanceTimersByTimeAsync(350));
  expect(schedulePreview).toHaveBeenLastCalledWith(cron, 'America/New_York', 'BOTH', expect.any(AbortSignal));
  await act(async () => resolveOld({ code: 200, message: '', data: [] }));
  expect(screen.getByText('2027-11-07 01:30 UTC-04:00').getAttribute('datetime')).toBe(fold[0].instant);
  expect(screen.getByText('2027-11-07 01:30 UTC-05:00').getAttribute('datetime')).toBe(fold[1].instant);
  page.rerender(<CalendarPreview cron="" zone="America/New_York" overlap="BOTH" />);
  expect(page.container.querySelector('time')).toBeNull();
});
