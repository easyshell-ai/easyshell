import { defineConfig, devices } from '@playwright/test';

/**
 * Preview uses port 4717 by default in both CI and local runs.
 *
 * Vite's usual port, 4173, is often occupied by another local service. With
 * reuseExistingServer enabled, Playwright can mistake that service for our preview
 * and report misleading missing-element failures. Use a less common port and
 * disable reuse so a collision reports EADDRINUSE. PLAYWRIGHT_PREVIEW_PORT can
 * override the default. Playwright 1.49 did not support an async config function
 * for picking a free port automatically.
 */
const previewPort = Number(process.env.PLAYWRIGHT_PREVIEW_PORT ?? 4717);
const baseURL = `http://127.0.0.1:${previewPort}`;

/**
 * EasyShell visual regression setup (frontend-redesign-design-v3.md §6).
 *
 * 1. Set snapshotDir explicitly. Git ignores the PNGs under Playwright's default
 *    snapshot paths, while .visual-baselines/ is included by a .gitignore exception.
 * 2. Intercept WebSockets with routeWebSocket; page.route does not handle them.
 *    See tests/visual/helpers.ts and ws-intercept.spec.ts.
 * 3. Match fallback API stubs to the real response shapes, including arrays and
 *    paginated data. See fallbackFor in tests/visual/fixtures.ts.
 */
export default defineConfig({
  testDir: './tests',
  fullyParallel: true,
  forbidOnly: !!process.env.CI, // Disallow test.only in CI so regressions cannot be hidden by running only part of the suite.
  retries: process.env.CI ? 1 : 0, // Retry once in CI to distinguish an intermittent failure from a repeated failure.
  workers: process.env.CI ? 2 : undefined,
  reporter: [['html', { open: 'never' }], ['github']],
  // Store baselines under snapshotDir, with spec, project, and platform in the path.
  snapshotDir: '.visual-baselines',
  use: {
    baseURL, // vite preview
    // Fix the theme, locale, and time zone so screenshots do not depend on host settings.
    colorScheme: 'dark',
    locale: 'zh-CN',
    timezoneId: 'Asia/Shanghai',
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 1, // False-positive guard 6.
    // Disable animations and transitions in the screenshot assertions below.
    // Playwright 1.49 did not accept animations in use, despite the example in design §6.2.
    // That setting was ignored at runtime and produced TS2769 under tsconfig.test.json.
    trace: 'retain-on-failure',
  },
  expect: {
    toHaveScreenshot: {
      maxDiffPixelRatio: 0.002, // At 1440×900, this allows a difference of about 2600 pixels.
      animations: 'disabled', // Disable CSS animations and transitions, including xterm cursor blinking.
      caret: 'hide',
    },
  },
  projects: [
    { name: 'dark-1440', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } },
    { name: 'dark-1920', use: { ...devices['Desktop Chrome'], viewport: { width: 1920, height: 1080 } } },
    { name: 'light-1440', use: { ...devices['Desktop Chrome'], colorScheme: 'light', viewport: { width: 1440, height: 900 } } },
  ],
  webServer: {
    // Do not run npm run build && npm run preview here. In CI the second build
    // hid part of Vite's reporter output, and the npm wrapper hid the preview banner.
    // As a result, a failed health check left no useful diagnostics in frontend-visual's first CI run.
    // The CI workflow builds once. Start vite preview directly to preserve startup and error output.
    // strictPort fails on a port collision rather than switching ports silently.
    command: `npx vite preview --port ${previewPort} --strictPort --host 127.0.0.1`,
    url: baseURL,
    // Do not reuse an unknown server on this port. Starting our own preview surfaces EADDRINUSE
    // instead of connecting to the wrong service and reporting missing elements.
    reuseExistingServer: false,
    timeout: 180_000,
  },
});
