import type { ClusterCustomField, ClusterFieldValue } from '../../types';

export function isEmptyClusterFieldValue(value: ClusterFieldValue | undefined): boolean {
  return value == null || (typeof value === 'string' && value.trim() === '')
    || (Array.isArray(value) && value.length === 0);
}

export function missingRequiredClusterFields(fields: ClusterCustomField[],
  values: Record<string, ClusterFieldValue>): string[] {
  return fields.filter(field => field.required && isEmptyClusterFieldValue(values[String(field.id)]))
    .map(field => field.label);
}
