// Keep these IDs aligned with the official marketplace's SUPPORTED_OS_VALUES.
export const scriptOSOptions = [
  { value: 'ubuntu', label: 'Ubuntu' },
  { value: 'debian', label: 'Debian' },
  { value: 'centos', label: 'CentOS' },
  { value: 'rhel', label: 'Red Hat Enterprise Linux' },
  { value: 'rocky', label: 'Rocky Linux' },
  { value: 'almalinux', label: 'AlmaLinux' },
  { value: 'ol', label: 'Oracle Linux' },
  { value: 'amzn', label: 'Amazon Linux' },
  { value: 'fedora', label: 'Fedora' },
  { value: 'alpine', label: 'Alpine Linux' },
  { value: 'suse', label: 'SUSE' },
  { value: 'opensuse', label: 'openSUSE' },
  { value: 'arch', label: 'Arch Linux' },
  { value: 'windows', label: 'Windows' },
  { value: 'macos', label: 'macOS' },
];

export function normalizeScriptOS(values?: string[] | null): string[] {
  if (!Array.isArray(values)) return [];
  const ids = values
    .filter((value) => typeof value === 'string')
    .map((value) => value.trim().toLowerCase())
    .filter((value) => /^[a-z0-9][a-z0-9_-]{0,31}$/.test(value));
  return [...new Set(ids)];
}

export function scriptOSName(value: string): string {
  return scriptOSOptions.find((option) => option.value === value)?.label ?? value;
}
