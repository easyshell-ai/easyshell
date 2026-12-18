import { expect, test } from '@playwright/test';
import {
  bootstrap,
  bootstrapApiOnly,
  installWebSocketProbe,
  readTerminalText,
  readWsProbe,
} from './helpers';

// Regression for the two interception approaches (design §6.4):
//   page.route: the WebSocket goes to the server and the handler is never called.
//   routeWebSocket: the handler intercepts one connection and closes it.
//
// The two cases fail if helpers.ts regresses to page.route or uses a path-only pattern.
// A pattern starting with '/ws' does not match the full URL ws://host:port/ws/....
//
// The star-slash sequence terminates a block comment, even inside a quoted example.
// Keep patterns such as '**/ws/**' in code or line comments.

test('routeWebSocket 能接管 /ws/** 并确定性地关闭连接', async ({ page }) => {
  const pageRouteHits: string[] = [];
  const wsHandlerHits: string[] = [];

  // Count page.route matches to show that it never handles the WebSocket.
  await page.route('**/ws/**', async (route) => {
    pageRouteHits.push(route.request().url());
  });

  await bootstrap(page, 'dark', {
    onWebSocket: (ws) => wsHandlerHits.push(ws.url()),
  });

  await page.goto('/terminal/demo-agent-001');
  // HTTP idle can precede the lazy terminal mount, ticket request and socket close.
  await expect(page.locator('.xterm-rows')).toContainText('连接已断开');

  // 1. routeWebSocket intercepts one connection to /ws/terminal/.
  expect(wsHandlerHits).toHaveLength(1);
  expect(wsHandlerHits[0]).toContain('/ws/terminal/demo-agent-001');

  // 2. xterm's DOM shows that the connection closed rather than opening successfully.
  const terminalText = await readTerminalText(page);
  expect(terminalText).toContain('连接已断开');
  expect(terminalText).not.toContain('已连接');

  // 3. page.route cannot intercept the WebSocket.
  expect(pageRouteHits).toEqual([]);
});

test('page.route 拦不住 WebSocket：连接直穿到服务器（对照组）', async ({ page }) => {
  const pageRouteHits: string[] = [];
  await page.route('**/ws/**', async (route) => {
    pageRouteHits.push(route.request().url());
  });

  await installWebSocketProbe(page);
  await bootstrapApiOnly(page); // Leave routeWebSocket unregistered so the browser opens a real connection.

  await page.goto('/terminal/demo-agent-001');
  // A failed handshake emits error before close. Only the first terminal event is rendered.
  await expect(page.locator('.xterm-rows')).toContainText('连接错误');
  await expect(page.locator('.terminal-status')).toHaveAttribute('data-status', 'disconnected');

  // 1. The page requests /ws/terminal/, never opens the connection, and closes with code 1006.
  //    The request reached the preview server, which has no /ws endpoint. page.route did not intercept it.
  const probes = await readWsProbe(page);
  expect(probes).toHaveLength(1);
  expect(probes[0].url).toContain('/ws/terminal/demo-agent-001');
  expect(probes[0].events).not.toContain('open');
  expect(probes[0].events).toContain('close:1006');

  // 2. The page.route handler was never called.
  expect(pageRouteHits).toEqual([]);

  // 3. The UI shows failure and never shows a connected state.
  const terminalText = await readTerminalText(page);
  expect(terminalText).not.toContain('连接已断开');
  expect(terminalText).not.toContain('已连接');
});
