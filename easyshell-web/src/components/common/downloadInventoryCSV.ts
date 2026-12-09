import dayjs from 'dayjs';

export function downloadInventoryCSV(filename: string, headers: unknown[], rows: unknown[][]) {
  const cell = (value: unknown) => {
    const text = String(value ?? '');
    // Treat spreadsheet formula prefixes as literal text.
    const safe = /^[=+\-@\t\r]/.test(text) ? `'${text}` : text;
    return `"${safe.replace(/"/g, '""')}"`;
  };
  const csv = '\uFEFF' + [headers, ...rows].map(row => row.map(cell).join(',')).join('\n');
  const url = URL.createObjectURL(new Blob([csv], { type: 'text/csv;charset=utf-8;' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = `${filename}-${dayjs().format('YYYYMMDD-HHmmss')}.csv`;
  link.click();
  URL.revokeObjectURL(url);
}
