import { useMemo, useState } from 'react';
import { Input, Segmented, Select, Space, Tag, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import {
  EVEN_HOUR_INTERVALS,
  buildCronSchedule,
  computeNextCronRuns,
  describeCronSchedule,
  parseCronSchedule,
  type EvenHourInterval,
  type ScheduleFrequencyMode,
} from './cronSchedule';

export interface FrequencyPickerProps {
  value?: string;
  timeZone?: string;
  onChange?: (cron: string) => void;
}

const BASE_MINUTES = [0, 5, 10, 15, 20, 30, 40, 45, 50];

const WEEKDAYS = [1, 2, 3, 4, 5, 6, 7];

export default function FrequencyPicker({
  value,
  timeZone = 'Asia/Shanghai',
  onChange,
}: FrequencyPickerProps) {
  const { t, i18n } = useTranslation();
  const isZh = !i18n?.language || i18n.language.startsWith('zh');

  const parsed = useMemo(() => parseCronSchedule(value), [value]);
  const [forceCustom, setForceCustom] = useState(false);

  const effectiveMode: ScheduleFrequencyMode = forceCustom ? 'custom' : parsed.mode;

  const nextRuns = useMemo(
    () => computeNextCronRuns(value || '0 0 2 * * ?', timeZone, 3),
    [value, timeZone],
  );

  const summary = useMemo(
    () => describeCronSchedule(value || '0 0 2 * * ?', isZh ? 'zh' : 'en'),
    [value, isZh],
  );

  const handleModeSwitch = (nextMode: ScheduleFrequencyMode) => {
    if (nextMode === 'custom') {
      setForceCustom(true);
      return;
    }
    setForceCustom(false);
    const nextCron = buildCronSchedule({
      mode: nextMode,
      hour: parsed.hour,
      minute: parsed.minute,
      weekdays: parsed.weekdays.length > 0 ? parsed.weekdays : [1],
      everyHours: parsed.everyHours,
      rawCron: value,
    });
    onChange?.(nextCron);
  };

  const updateFields = (patch: Partial<{ hour: number; minute: number; weekdays: number[]; everyHours: EvenHourInterval }>) => {
    setForceCustom(false);
    const nextCron = buildCronSchedule({
      mode: effectiveMode === 'custom' ? 'daily' : effectiveMode,
      hour: patch.hour ?? parsed.hour,
      minute: patch.minute ?? parsed.minute,
      weekdays: patch.weekdays ?? parsed.weekdays,
      everyHours: patch.everyHours ?? parsed.everyHours,
      rawCron: value,
    });
    onChange?.(nextCron);
  };

  const hourOptions = useMemo(
    () =>
      Array.from({ length: 24 }, (_, i) => ({
        value: i,
        label: isZh ? `${String(i).padStart(2, '0')} 时` : `${String(i).padStart(2, '0')}h`,
      })),
    [isZh],
  );

  const minuteOptions = useMemo(() => {
    const formatMinute = (m: number) =>
      isZh ? `${String(m).padStart(2, '0')} 分` : `:${String(m).padStart(2, '0')}`;
    const base = BASE_MINUTES.map((m) => ({ value: m, label: formatMinute(m) }));
    if (base.some((opt) => opt.value === parsed.minute)) return base;
    return [...base, { value: parsed.minute, label: formatMinute(parsed.minute) }].sort(
      (a, b) => a.value - b.value,
    );
  }, [parsed.minute, isZh]);

  return (
    <div data-testid="schedule-frequency-picker">
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          gap: 8,
          flexWrap: 'wrap',
          marginBottom: 10,
        }}
      >
        <Segmented<ScheduleFrequencyMode>
          size="small"
          value={effectiveMode}
          onChange={handleModeSwitch}
          options={[
            { value: 'daily', label: t('security.schedUx.freq.daily') },
            { value: 'weekly', label: t('security.schedUx.freq.weekly') },
            { value: 'everyHours', label: t('security.schedUx.freq.everyHours') },
            { value: 'custom', label: t('security.schedUx.freq.custom') },
          ]}
        />
        <Tag>{value || '0 0 2 * * ?'}</Tag>
      </div>

      {effectiveMode === 'daily' && (
        <Space wrap>
          <Typography.Text>{t('security.schedUx.freq.atTime')}</Typography.Text>
          <Select
            aria-label={t('security.schedUx.freq.hourLabel')}
            style={{ width: 100 }}
            value={parsed.hour}
            options={hourOptions}
            onChange={(hour: number) => updateFields({ hour })}
          />
          <Select
            aria-label={t('security.schedUx.freq.minuteLabel')}
            style={{ width: 100 }}
            value={parsed.minute}
            options={minuteOptions}
            onChange={(minute: number) => updateFields({ minute })}
          />
        </Space>
      )}

      {effectiveMode === 'weekly' && (
        <Space orientation="vertical" size={8} style={{ width: '100%' }}>
          <Select
            mode="multiple"
            aria-label={t('security.schedUx.freq.weekdaysLabel')}
            style={{ width: '100%' }}
            value={parsed.weekdays}
            options={WEEKDAYS.map((day) => ({
              value: day,
              label: t(`security.schedUx.freq.weekday.${day}`),
            }))}
            onChange={(weekdays: number[]) =>
              updateFields({ weekdays: weekdays.length > 0 ? weekdays : [1] })
            }
          />
          <Space wrap>
            <Typography.Text>{t('security.schedUx.freq.atTime')}</Typography.Text>
            <Select
              aria-label={t('security.schedUx.freq.hourLabel')}
              style={{ width: 100 }}
              value={parsed.hour}
              options={hourOptions}
              onChange={(hour: number) => updateFields({ hour })}
            />
            <Select
              aria-label={t('security.schedUx.freq.minuteLabel')}
              style={{ width: 100 }}
              value={parsed.minute}
              options={minuteOptions}
              onChange={(minute: number) => updateFields({ minute })}
            />
          </Space>
        </Space>
      )}

      {effectiveMode === 'everyHours' && (
        <Space orientation="vertical" size={6} style={{ width: '100%' }}>
          <Space wrap>
            <Select<EvenHourInterval>
              aria-label={t('security.schedUx.freq.intervalHoursLabel')}
              style={{ width: 150 }}
              value={parsed.everyHours}
              options={EVEN_HOUR_INTERVALS.map((n) => ({
                value: n,
                label: t('security.schedUx.freq.everyNHoursOption', { count: n }),
              }))}
              onChange={(everyHours: EvenHourInterval) => updateFields({ everyHours })}
            />
            <Typography.Text>{t('security.schedUx.freq.atMinuteOffset')}</Typography.Text>
            <Select
              aria-label={t('security.schedUx.freq.minuteLabel')}
              style={{ width: 100 }}
              value={parsed.minute}
              options={minuteOptions}
              onChange={(minute: number) => updateFields({ minute })}
            />
          </Space>
          <Typography.Text type="secondary" style={{ fontSize: 12 }}>
            {t('security.schedUx.freq.evenHoursNote')}
          </Typography.Text>
        </Space>
      )}

      {effectiveMode === 'custom' && (
        <div>
          <Input
            aria-label={t('security.schedUx.freq.customInputLabel')}
            value={value}
            placeholder="0 0 2 * * ?"
            style={{ fontFamily: 'monospace' }}
            onChange={(e) => onChange?.(e.target.value)}
          />
          <Typography.Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 4 }}>
            {t('scheduled.cron.hint')}
          </Typography.Text>
        </div>
      )}

      <div
        data-testid="schedule-frequency-preview"
        style={{
          marginTop: 10,
          padding: '8px 10px',
          borderRadius: 6,
          background: 'var(--es-color-fill-quaternary, rgba(0,0,0,0.02))',
          fontSize: 12,
        }}
      >
        <div>
          <Typography.Text strong>{summary}</Typography.Text>{' '}
          <Typography.Text type="secondary">({timeZone})</Typography.Text>
        </div>
        {nextRuns.length > 0 ? (
          <div style={{ marginTop: 4 }}>
            <Typography.Text type="secondary">
              {t('security.schedUx.freq.nextRunsLabel')}: {nextRuns.join(' · ')}
            </Typography.Text>
          </div>
        ) : (
          <Typography.Text type="secondary" style={{ display: 'block', marginTop: 4 }}>
            {t('security.schedUx.freq.previewUnavailable')}
          </Typography.Text>
        )}
      </div>
    </div>
  );
}
