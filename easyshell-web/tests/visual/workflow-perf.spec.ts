import { expect, test } from '@playwright/test';
import { bootstrap, waitStable } from './helpers';

/**
 * Canvas performance budget (NF-3, M1 option 3): with 100 nodes and 150 edges,
 * dragging one node should not substantially increase frame times over idle on
 * the same machine. Playwright measures actual frames.
 *
 * The full graph is loaded and the viewport starts at 100% zoom. This exercises
 * onlyRenderVisibleElements in a realistic view. Nodes are memoized, positions
 * serialize only onNodeDragStop, edges do not animate, the grid snaps at 20 px,
 * and configuration uses a Drawer.
 *
 * Earlier fixed thresholds caused CI false positives. Idle P95 was already
 * 22.6–26.9 ms on shared CI runners compared with 20.2–21.6 ms locally, making
 * P95 < 18 ms impractical. Requiring median < 18 ms plus a relative P95 budget
 * also failed in all three projects at 3c8db5e. CI drag medians ranged from
 * 16.4 to 19.5 ms (mean 17.9), compared with 16.3–17.4 ms (mean 16.8) locally.
 * The median differed by about 7%, while CI drag P95 was 53.5–70.5 ms against
 * 20.4–28.6 ms locally, a roughly two- to threefold increase.
 *
 * Compare drag median to idle median so machine-wide slowdown largely cancels
 * out. A regression that re-renders the graph on every drag event can push the
 * ratio above two. P95 also has a separate hard budget relative to idle.
 */

/** The drag median may be at most 60% slower than idle; see the assertion for the derivation. */
const DRAG_IDLE_RATIO_BUDGET = 1.6;

/**
 * Absolute drag median ceiling: 33.4 ms, two 60 Hz vsync periods.
 * A ratio alone cannot catch slowdown that affects drag and idle equally.
 * Above this ceiling at least half of drag frame intervals exceed two vsync
 * periods. The slowest observed CI drag median was 19.5 ms, so the ceiling
 * allows about 71% headroom over that measurement.
 */
const DRAG_MEDIAN_CEILING_MS = 33.4;

const DRAG_STEPS = 40;

interface FrameSample {
  t: number;
  dt: number;
}

test('画布性能：100 节点 / 150 边拖拽帧时间不高于空闲基线的 1.6 倍', async ({ page }, info) => {
  const pageErrors: Error[] = [];
  page.on('pageerror', (error) => pageErrors.push(error));

  const theme = info.project.name.startsWith('light') ? 'light' : 'dark';
  await bootstrap(page, theme);
  await page.goto('/workflow/editor/3');
  await waitStable(page);
  await expect(page.locator('html')).toHaveAttribute('data-theme', theme);

  const nodes = page.locator('.react-flow__node');
  await expect.poll(async () => nodes.count(), { timeout: 10_000 }).toBeGreaterThanOrEqual(20);
  console.log(`图已加载：可见节点 ${await nodes.count()} / 100，边 ${await page.locator('.react-flow__edge').count()} / 150`);

  // Use real wheel events to reach 100% zoom; avoid changing the DOM transform behind React Flow's back.
  const canvas = page.getByTestId('workflow-canvas');
  const viewport = canvas.locator('.react-flow__viewport');
  const zoom = () => viewport.evaluate((element) => new DOMMatrixReadOnly(getComputedStyle(element).transform).a);
  const canvasBox = await canvas.boundingBox();
  expect(canvasBox).not.toBeNull();
  await page.mouse.move(canvasBox!.x + canvasBox!.width / 2, canvasBox!.y + canvasBox!.height / 2);
  // For pixel-mode wheel events, @xyflow/system uses -deltaY * 0.002 and d3 applies a 2^delta scale.
  await page.mouse.wheel(0, Math.log2(await zoom()) / 0.002);
  await expect.poll(zoom).toBeCloseTo(1, 4);

  // onlyRenderVisibleElements does not guarantee that the first mounted node is fully inside the viewport.
  const targetId = await nodes.evaluateAll((elements) => {
    const canvas = document.querySelector('[data-testid="workflow-canvas"]')!.getBoundingClientRect();
    return elements.find((node) => {
      const rect = node.getBoundingClientRect();
      const x = rect.x + rect.width / 2, y = rect.y + rect.height / 2;
      return rect.left >= canvas.left + 20 && rect.top >= canvas.top + 20 &&
        rect.right + 240 <= canvas.right - 20 && rect.bottom + 80 <= canvas.bottom - 20 &&
        document.elementFromPoint(x, y)?.closest('.react-flow__node') === node;
    })?.getAttribute('data-id');
  });
  expect(targetId, '100% zoom must expose a fully visible, hittable node with room to drag').toBeTruthy();
  const target = canvas.locator(`.react-flow__node[data-id="${targetId}"]`);

  // Frame sampler
  await page.evaluate(() => {
    const win = window as unknown as { __frames: FrameSample[] };
    win.__frames = [];
    let last: number | undefined;
    const tick = (now: number) => {
      if (last !== undefined) {
        win.__frames.push({ t: now, dt: now - last });
      }
      last = now;
      requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
  });

  const takeFrames = () =>
    page.evaluate(() => {
      const win = window as unknown as { __frames: FrameSample[] };
      const copy = win.__frames.slice();
      win.__frames = [];
      return copy;
    });

  const p95 = (frames: FrameSample[]) => {
    const sorted = frames.map((frame) => frame.dt).sort((a, b) => a - b);
    return sorted[Math.max(0, Math.ceil(sorted.length * 0.95) - 1)] ?? sorted[sorted.length - 1];
  };

  const median = (frames: FrameSample[]) => {
    const sorted = frames.map((frame) => frame.dt).sort((a, b) => a - b);
    return sorted[Math.floor(sorted.length * 0.5)] ?? sorted[sorted.length - 1];
  };

  // Measure an idle baseline to separate the machine's frame time from the additional drag cost.
  // Use it as the ratio's denominator so both samples reflect the same hardware and load.
  await page.waitForTimeout(600);
  const idle = await takeFrames();
  // Fail fast if there are too few idle samples to compute a meaningful ratio.
  expect(idle.length).toBeGreaterThan(10);
  const idleMedian = median(idle);
  const idleP95 = p95(idle);
  console.log(`空闲帧时间：frames=${idle.length} median=${idleMedian.toFixed(2)}ms p95=${idleP95.toFixed(2)}ms`);

  const nodePosition = () => target.evaluate((node) => {
    const transform = new DOMMatrixReadOnly(getComputedStyle(node).transform);
    return { x: transform.m41, y: transform.m42 };
  });
  const initialPosition = await nodePosition();
  const box = await target.boundingBox();
  expect(box).not.toBeNull();
  const startX = box!.x + box!.width / 2;
  const startY = box!.y + box!.height / 2;
  expect(await page.evaluate(({ x, y }) =>
    document.elementFromPoint(x, y)?.closest('.react-flow__node')?.getAttribute('data-id'),
  { x: startX, y: startY })).toBe(targetId);
  console.log(`拖拽目标：id=${targetId} zoom=${await zoom()} position=${JSON.stringify(initialPosition)}`);

  const startedAt = await page.evaluate(() => performance.now());
  await page.mouse.move(startX, startY);
  await page.mouse.down();
  for (let step = 1; step <= DRAG_STEPS; step += 1) {
    await page.mouse.move(startX + step * 6, startY + step * 2);
  }
  await page.mouse.up();
  const finishedAt = await page.evaluate(() => performance.now());

  const frames = (await takeFrames()).filter((frame) => frame.t >= startedAt && frame.t <= finishedAt);
  await expect.poll(nodePosition).not.toEqual(initialPosition);
  expect(frames.length).toBeGreaterThan(20);
  const dragMedian = median(frames);
  const measured = p95(frames);
  const ratio = dragMedian / idleMedian;

  console.log(
    `画布拖拽帧时间：frames=${frames.length} median=${dragMedian.toFixed(2)}ms p95=${measured.toFixed(2)}ms`
  );
  console.log(
    `性能门槛：拖拽/空闲 median 比率=${ratio.toFixed(2)}（预算 < ${DRAG_IDLE_RATIO_BUDGET}），` +
      `拖拽 median < ${DRAG_MEDIAN_CEILING_MS}ms；P95 ≤ ${Math.max(80, idleP95 * 3).toFixed(2)}ms`
  );

  expect(pageErrors).toEqual([]);
  // Shared CI runners can have two to three times worse P95 than local machines.
  // Keep a loose absolute limit for severe regressions; the median ratio below remains the primary check.
  expect(measured).toBeLessThanOrEqual(Math.max(80, idleP95 * 3));
  // Keep the median below two vsync periods; otherwise at least half of drag frame intervals exceed that budget.
  expect(dragMedian).toBeLessThan(DRAG_MEDIAN_CEILING_MS);
  // Primary budget: drag degradation relative to idle. The 1.6 multiplier comes from these observations:
  //   Passing runs on a three-core dev machine had 15.9–17.1 ms idle and 16.9–18.0 ms drag medians,
  //     with ratios of 0.99–1.07. CI logged only idle P95 (22.6–26.9 ms) before this check,
  //     but the slowest CI drag median (19.5 ms) suggests a ratio around 1.2 relative to the local baseline.
  //   A full re-render regression that doubles frame time produces a ratio around 2.0–2.4.
  //   The geometric midpoint sqrt(1.2 * 2.2) is about 1.6, 33% above the noise and 25% below the regression.
  // If the ratio exceeds 1.6 and the drag median rises, investigate a drag regression.
  // If idle and drag slow down together without a higher ratio, investigate the environment and the absolute ceiling.
  expect(ratio).toBeLessThan(DRAG_IDLE_RATIO_BUDGET);
});
