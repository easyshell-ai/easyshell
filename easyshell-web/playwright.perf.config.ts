import { defineConfig } from '@playwright/test';

// Explicit opt-in: default Playwright/Vitest discover *.spec.ts and *.test.ts, not *.perf.ts.
export default defineConfig({
  testDir: './tests/perf',
  testMatch: '**/*.perf.ts',
  workers: 1,
  retries: 0,
  timeout: 120_000,
  outputDir: './test-results/chat-perf',
  reporter: 'list',
  projects: [{
    name: 'chromium-chat-perf',
    use: {
      browserName: 'chromium',
      colorScheme: 'dark',
      locale: 'zh-CN',
      timezoneId: 'Asia/Shanghai',
      viewport: { width: 1440, height: 900 },
      deviceScaleFactor: 1,
      reducedMotion: 'no-preference',
      serviceWorkers: 'block',
      trace: 'off',
    },
  }],
});
