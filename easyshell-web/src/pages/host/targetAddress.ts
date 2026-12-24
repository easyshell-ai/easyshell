/** Mirror HostProvisionServiceImpl's literal and DNS checks without resolving a host. */
export function validTargetAddress(value: string): boolean {
  const address = value.trim().toLowerCase();
  if (!address || address.length > 64) return false;
  if (address.includes(':')) {
    // The server expects an unbracketed Inet6Address. A scope is resolved on the server.
    const [literal, scope, extra] = address.split('%');
    if (extra !== undefined || (scope !== undefined && !/^[a-z0-9_.-]+$/.test(scope))
        || !/^[a-f0-9:.]+$/.test(literal)) return false;
    try {
      const { hostname } = new URL(`http://[${literal}]`);
      // Java resolves IPv4-mapped literals to Inet4Address.
      return !/^\[::ffff:[a-f0-9]+:[a-f0-9]+\]$/.test(hostname);
    } catch {
      return false;
    }
  }
  const labels = address.split('.');
  if (/^[0-9.]+$/.test(address)) {
    // Inet4Address accepts one to four decimal parts; the last fills the remaining bytes.
    return address.length <= 15 && labels.length <= 4 && labels.every((part, index) =>
      part !== '' && Number(part) < (index === labels.length - 1 ? 256 ** (4 - index) : 256));
  }
  return labels.every(label => label.length <= 63 && /^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$/.test(label));
}
