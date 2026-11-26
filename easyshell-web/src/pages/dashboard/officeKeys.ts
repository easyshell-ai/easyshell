/** Office copy keys are owned by the English locale bundle; this keeps the dashboard type-safe without a second copy table. */
export type OfficeKey = keyof typeof import('../../i18n/locales/en-US.json')['office'];
