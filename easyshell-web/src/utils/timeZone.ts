export function viewerZone(): string {
  return Intl.DateTimeFormat().resolvedOptions().timeZone || 'UTC';
}

export function occurrenceInstant(value?: string | null, epochMs?: number | null) {
  if (epochMs != null) return new Date(epochMs).toJSON();
  if (!value || !/(?:Z|[+-]\d\d:\d\d)$/.test(value)) return null;
  return Number.isFinite(Date.parse(value)) ? value : null;
}

// Java ZoneId also accepts fixed offsets with UT, UTC or GMT prefixes, which Intl may reject.
function fixedOffsetTime(instant: string, zone: string) {
  const parts = /^(?:UTC?|GMT)?([+-])(\d{2}|\d$)(?:(:?)([0-5]\d)(?:\3([0-5]\d))?)?$/.exec(zone);
  if (!parts) return;
  const [, sign, hours, , minutes = '00', seconds = '00'] = parts;
  const offset = Number(hours) * 3600 + Number(minutes) * 60 + Number(seconds);
  if (offset > 18 * 3600) return instant;
  const wall = new Date(Date.parse(instant) + (sign === '-' ? -offset : offset) * 1000);
  const suffix = offset === 0 ? '' : `${sign}${hours.padStart(2, '0')}:${minutes}${seconds === '00' ? '' : `:${seconds}`}`;
  return `${wall.toISOString().slice(0, 19).replace('T', ' ')} UTC${suffix}`;
}

export function zoneTime(instant: string, timeZone: string) {
  try {
    const fixed = fixedOffsetTime(instant, timeZone);
    if (fixed) return fixed;
    const parts = new Intl.DateTimeFormat('en-CA', {
      timeZone: timeZone === 'Z' || timeZone === 'UT' ? 'UTC' : timeZone,
      year: 'numeric', month: '2-digit', day: '2-digit',
      hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23', timeZoneName: 'longOffset',
    }).formatToParts(new Date(instant));
    const fields = Object.fromEntries(parts.map(part => [part.type, part.value]));
    const offset = fields.timeZoneName.replace(/^GMT(?:\+00:00)?/, 'UTC');
    return `${fields.year}-${fields.month}-${fields.day} ${fields.hour}:${fields.minute}:${fields.second} ${offset}`;
  } catch {
    return instant;
  }
}
