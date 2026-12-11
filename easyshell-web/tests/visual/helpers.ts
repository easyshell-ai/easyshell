import { readFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import type { Locator, Page, WebSocketRoute } from '@playwright/test';
import { fallbackFor } from './fixtures';

const fixturesRoot = path.join(path.dirname(fileURLToPath(import.meta.url)), '..', 'fixtures', 'api');

export interface BootstrapHooks {
  /** Called each time routeWebSocket intercepts a connection; ws-intercept.spec.ts uses it to count interceptions. */
  onWebSocket?: (ws: WebSocketRoute) => void;
}

/** Stub the token, theme, and locale. The token lives in sessionStorage (src/api/request.ts). */
async function bootstrapSession(page: Page, theme: 'dark' | 'light', locale = 'zh-CN'): Promise<void> {
  await page.addInitScript(({ t, locale }) => {
    sessionStorage.setItem('token', 'stub-token');
    localStorage.setItem('locale', locale);
    localStorage.setItem('easyshell-theme-mode', t);
    localStorage.setItem('easyshell.studio.view.version', 'charts-default-v2');
    localStorage.setItem('easyshell.studio.view', 'scene');
  }, { t: theme, locale });
  // Fix prefers-reduced-motion so the host operating system's setting does not affect screenshots.
  // Playwright 1.49 did not support reducedMotion in UseOptions; emulate it on the page.
  await page.emulateMedia({ reducedMotion: 'no-preference' });
}

/**
 * Stub API requests using a matching fixture under tests/fixtures/api when present.
 * Otherwise mirror the endpoint's real response shape instead of returning a generic records/total object (C-4).
 */
async function stubApi(page: Page): Promise<void> {
  await page.route('**/api/**', async (route) => {
    const url = new URL(route.request().url());
    if (url.pathname === '/api/v1/setup/status') {
      await route.fulfill({ json: { code: 200, message: 'ok', data: { initialized: true } } });
      return;
    }
    if (url.pathname === '/api/v1/ws/ticket') {
      await route.fulfill({ json: { code: 200, message: 'ok', data: { ticket: 'visual-proof-ticket' } } });
      return;
    }
    const file = `${path.join(fixturesRoot, url.pathname.replace('/api/v1', ''))}.json`;
    try {
      const body = JSON.parse(await readFile(file, 'utf8'));
      await route.fulfill({ json: body });
    } catch {
      await route.fulfill({ json: fallbackFor(url.pathname) });
    }
  });
}

/**
 * Stub HTTP only. The control case in ws-intercept.spec.ts leaves routeWebSocket
 * unregistered so the browser's WebSocket goes directly to the preview server.
 */
export async function bootstrapApiOnly(page: Page, theme: 'dark' | 'light' = 'dark', locale = 'zh-CN'): Promise<void> {
  await bootstrapSession(page, theme, locale);
  await stubApi(page);
}

/**
 * Stub session state, HTTP endpoints, and WebSockets.
 * ThemeContext.tsx uses easyshell-theme-mode with dark or light values (design §8.2-W1).
 * ThemeProvider migrates and removes the old easyshell-theme key once.
 */
export async function bootstrap(page: Page, theme: 'dark' | 'light', hooks: BootstrapHooks = {}, locale = 'zh-CN'): Promise<void> {
  await bootstrapSession(page, theme, locale);

  // Use routeWebSocket for C-3. In Chromium, page.route did not intercept any WebSocket connections.
  // The glob matches the full URL, so '**/ws/**' matches whereas '/ws/**' does not.
  await page.routeWebSocket('**/ws/**', (ws) => {
    hooks.onWebSocket?.(ws);
    ws.close(); // Close deterministically to establish the disconnected state.
  });

  await stubApi(page);
}

/** Wait for fonts, network idle, and Ant Design's asynchronous CSS-in-JS injection before capturing a screenshot. */
export async function waitStable(page: Page): Promise<void> {
  await page.evaluate(() => document.fonts.ready);
  await page.waitForLoadState('networkidle');
  await page.waitForTimeout(120);
}

/**
 * Mask content with unstable timing (design guard 3). Global toasts and notifications
 * can appear asynchronously on request failure and race the screenshot. Masking them
 * does not change steady-state assertions. Fixed fixture timestamps and the Asia/Shanghai
 * time zone already stabilize dates. Add locators here if a screenshot later includes a clock or random value.
 */
export function maskVolatile(page: Page): Locator[] {
  return [page.locator('.ant-message'), page.locator('.ant-notification')];
}

export interface WsProbeEntry {
  url: string;
  /** Lifecycle events other than new: open, close:<code>, and error. */
  events: string[];
}

/**
 * Patch WebSocket before page scripts run and record each instance's lifecycle in window.__wsProbe.
 *
 * Playwright also replaces window.WebSocket when routeWebSocket is registered.
 * Use this probe only in the HTTP-only control case created by bootstrapApiOnly,
 * as ws-intercept.spec.ts does when testing that page.route cannot intercept WebSockets.
 */
export async function installWebSocketProbe(page: Page): Promise<void> {
  await page.addInitScript(() => {
    const win = window as unknown as { WebSocket: typeof WebSocket; __wsProbe: WsProbeEntry[] };
    win.__wsProbe = [];
    const NativeWebSocket = win.WebSocket;

    class ProbeWebSocket extends NativeWebSocket {
      constructor(url: string | URL, protocols?: string | string[]) {
        super(url, protocols);
        const probe: WsProbeEntry = { url: String(url), events: [] };
        win.__wsProbe.push(probe);
        this.addEventListener('open', () => probe.events.push('open'));
        this.addEventListener('close', (event) => probe.events.push(`close:${(event as CloseEvent).code}`));
        this.addEventListener('error', () => probe.events.push('error'));
      }
    }

    Object.defineProperty(win, 'WebSocket', { value: ProbeWebSocket, writable: true, configurable: true });
  });
}

/** Read the WebSocket lifecycle recorded by installWebSocketProbe. */
export async function readWsProbe(page: Page): Promise<WsProbeEntry[]> {
  return page.evaluate(() => (window as unknown as { __wsProbe: WsProbeEntry[] }).__wsProbe);
}

/** xterm records connection progress in .xterm-rows, where the test can observe the WebSocket lifecycle. */
export async function readTerminalText(page: Page): Promise<string> {
  return page.locator('.xterm-rows').innerText();
}
