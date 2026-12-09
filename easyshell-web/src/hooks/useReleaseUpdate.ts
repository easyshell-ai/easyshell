import { useEffect, useState } from 'react';
import { getLatestSystemVersion } from '../api/system';

const CHECK_INTERVAL_MS = 15 * 60 * 1000;
const productVersion = /^[vV]?(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})\.(0|[1-9]\d{0,8})(-[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/;

function getNewerVersion(installed: RegExpExecArray, latest: unknown): string | undefined {
  if (typeof latest !== 'string') return;
  const stable = productVersion.exec(latest);
  if (!stable || latest !== stable.slice(1, 4).join('.')) return;
  for (let part = 1; part <= 3; part++) {
    const difference = Number(stable[part]) - Number(installed[part]);
    if (difference) return difference > 0 ? latest : undefined;
  }
  // A stable release supersedes a prerelease of the same version.
  return installed[4] ? latest : undefined;
}

export function useReleaseUpdate(installedVersion: string | undefined, sessionEpoch: number) {
  const [result, setResult] = useState<{ installed: string; sessionEpoch: number; update?: string }>();

  useEffect(() => {
    if (!installedVersion) return;
    const installed = productVersion.exec(installedVersion.trim());
    if (!installed) return;
    const controller = new AbortController();
    const check = async () => {
      let update: string | undefined;
      try {
        const response = await getLatestSystemVersion(controller.signal);
        if (response.code === 200) update = getNewerVersion(installed, response.data?.version);
      } catch {
        // A failed check must not affect the current version or the workspace.
      }
      if (!controller.signal.aborted) setResult({ installed: installedVersion, sessionEpoch, update });
    };
    void check();
    const interval = window.setInterval(() => { void check(); }, CHECK_INTERVAL_MS);
    return () => {
      controller.abort();
      window.clearInterval(interval);
    };
  }, [installedVersion, sessionEpoch]);

  return result && result.installed === installedVersion && result.sessionEpoch === sessionEpoch
    ? result.update : undefined;
}
