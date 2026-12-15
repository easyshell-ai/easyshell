import { useEffect, useState } from 'react';
import { Select, Typography } from 'antd';
import { useTranslation } from 'react-i18next';
import { schedulePreview, scheduleZones, type CalendarMoment } from '../../api/scheduleCalendar';
import type { OverlapPolicy } from '../../types';
import { viewerZone, zoneTime } from '../../utils/timeZone';
import './calendar.css';

export function ZoneSelect({ value, onChange, ...props }: {
  value?: string; onChange?: (zone: string) => void; 'aria-label'?: string; id?: string;
}) {
  const [zones, setZones] = useState<string[]>([]);
  useEffect(() => {
    let active = true;
    scheduleZones().then(data => { if (active) setZones(data); })
      .catch(() => { if (active) setZones(Intl.supportedValuesOf?.('timeZone') ?? []); });
    return () => { active = false; };
  }, []);
  const options = [...new Set([value, viewerZone(), 'UTC', ...zones])].filter((zone): zone is string => !!zone);
  return <Select {...props} value={value} onChange={onChange} showSearch={{ optionFilterProp: 'label' }}
    options={options.map(zone => ({ value: zone, label: zone }))} />;
}

export function OverlapSelect({ value = 'FIRST', ...props }: {
  value?: OverlapPolicy; onChange?: (policy: OverlapPolicy) => void; 'aria-label'?: string; id?: string;
}) {
  const { t } = useTranslation();
  return <Select<OverlapPolicy> {...props} value={value} options={[
    { value: 'FIRST', label: t('calendar.first') },
    { value: 'BOTH', label: t('calendar.both') },
  ]} />;
}

export function CalendarPreview({ cron, zone, overlap = 'FIRST' }: {
  cron?: string; zone?: string; overlap?: OverlapPolicy;
}) {
  const { t } = useTranslation();
  const [preview, setPreview] = useState<{ key: string; moments: CalendarMoment[] }>();
  const key = JSON.stringify([cron, zone, overlap]);
  const local = viewerZone();
  useEffect(() => {
    if (!cron || !zone) return;
    const controller = new AbortController();
    const timer = setTimeout(async () => {
      let moments: CalendarMoment[] = [];
      try {
        const response = await schedulePreview(cron, zone, overlap, controller.signal);
        if (response.code === 200) moments = response.data;
      } catch {
        // A partial or invalid expression must never display a previous schedule's preview.
      }
      if (!controller.signal.aborted) setPreview({ key, moments });
    }, 300);
    return () => { clearTimeout(timer); controller.abort(); };
  }, [cron, zone, overlap, key]);
  const moments = preview?.key === key ? preview.moments : undefined;
  return <div className="schedule-calendar-preview" aria-live="polite" data-testid="schedule-frequency-preview">
    <Typography.Text type="secondary">{t('calendar.gap')}</Typography.Text>
    {moments?.length ? <>
      <strong>{t('security.schedUx.freq.nextRunsLabel')} · {zone}</strong>
      {moments.map(({ instant, local: wall, offset }) => <div key={instant}>
        <time dateTime={instant}>{wall.replace('T', ' ')} UTC{offset === 'Z' ? '' : offset}</time>
        {local !== zone && <span>{local} · {zoneTime(instant, local)}</span>}
      </div>)}
    </> : moments && <Typography.Text type="secondary">{t('security.schedUx.freq.previewUnavailable')}</Typography.Text>}
  </div>;
}

export function NextRunTime({ instant, zone }: { instant: string; zone?: string }) {
  const local = viewerZone();
  return <time dateTime={instant} title={instant}>
    {zoneTime(instant, local)}
    {zone && zone !== local && <small className="schedule-plan-time">{zone} · {zoneTime(instant, zone)}</small>}
  </time>;
}
