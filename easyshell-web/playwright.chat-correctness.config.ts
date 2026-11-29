import { defineConfig } from '@playwright/test';

// No timed probes or metrics from these gated scenarios enter the perf lane.
export default defineConfig({
  testDir: './tests/correctness',
  testMatch: '**/*.correctness.ts',
  workers: 1,
  retries: 0,
  outputDir: './test-results/chat-correctness',
  reporter: 'list',
  use: {
    browserName: 'chromium',
    locale: 'zh-CN',
    viewport: { width: 1440, height: 900 },
    serviceWorkers: 'block',
    trace: 'retain-on-failure',
  },
});
