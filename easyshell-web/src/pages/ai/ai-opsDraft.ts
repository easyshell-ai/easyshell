import { useState } from 'react';
import type { FormInstance } from 'antd';

function fieldValue(value: unknown) {
  if (value == null || value === '' || (Array.isArray(value) && !value.length)) return undefined;
  return typeof value === 'object' ? JSON.stringify(value) : value;
}

export function draftChanged(values: object, initial: object) {
  const baseline = initial as Record<string, unknown>;
  return Object.entries(values).some(([key, value]) =>
    value !== baseline[key] && fieldValue(value) !== fieldValue(baseline[key]));
}

// Read preserved fields in the edit handler. AntD batches watchers until the next task,
// and its touched flag also covers initialization and edits that have been reverted.
export function useOpsDraft(form: FormInstance, initial?: object) {
  const [dirty, setDirty] = useState(false);
  const refresh = () => setDirty(!!initial && draftChanged(form.getFieldsValue(true), initial));
  return { dirty, refresh, reset: () => setDirty(false) };
}
