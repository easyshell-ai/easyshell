/**
 * Pure alignment-guide and snapping calculation (option 3).
 *
 * Compare the dragged node with other node bounds. Return the nearest alignment
 * on each axis within tolerance, with the guides and snap offset. The drag
 * callback uses this without changing the React Flow store.
 */

export interface Box {
  x: number;
  y: number;
  width: number;
  height: number;
}

export interface AlignmentGuide {
  /** A vertical guide aligns left or right edges or horizontal centers; a horizontal guide runs across the canvas. */
  orientation: 'vertical' | 'horizontal';
  /** Line position in flow coordinates. */
  position: number;
  /** Guide endpoints in flow coordinates, along the axis perpendicular to the snap offset. */
  start: number;
  end: number;
}

export interface AlignmentResult {
  guides: AlignmentGuide[];
  /** Expected top-left position after snapping. */
  snapped: { x: number; y: number };
  snappedX: boolean;
  snappedY: boolean;
}

export const ALIGN_THRESHOLD = 6;

export function computeAlignment(moving: Box, others: Box[], threshold = ALIGN_THRESHOLD): AlignmentResult {
  const movingX: [number, number, number] = [moving.x, moving.x + moving.width / 2, moving.x + moving.width];
  const movingY: [number, number, number] = [moving.y, moving.y + moving.height / 2, moving.y + moving.height];

  let bestX: number | null = null;
  let bestY: number | null = null;
  let guideX = moving.x;
  let guideY = moving.y;
  let minX = moving.x;
  let maxX = moving.x + moving.width;
  let minY = moving.y;
  let maxY = moving.y + moving.height;

  for (const other of others) {
    minX = Math.min(minX, other.x);
    maxX = Math.max(maxX, other.x + other.width);
    minY = Math.min(minY, other.y);
    maxY = Math.max(maxY, other.y + other.height);
    for (let i = 0; i < 3; i++) {
      const otherX = i === 0 ? other.x : i === 1 ? other.x + other.width / 2 : other.x + other.width;
      const otherY = i === 0 ? other.y : i === 1 ? other.y + other.height / 2 : other.y + other.height;
      const deltaX = otherX - movingX[i];
      const deltaY = otherY - movingY[i];
      if (!(Math.abs(deltaX) > threshold) && (bestX === null || Math.abs(deltaX) < Math.abs(bestX))) {
        bestX = deltaX;
        guideX = otherX;
      }
      if (!(Math.abs(deltaY) > threshold) && (bestY === null || Math.abs(deltaY) < Math.abs(bestY))) {
        bestY = deltaY;
        guideY = otherY;
      }
    }
  }

  const guides: AlignmentGuide[] = [];
  if (bestX !== null) {
    guides.push({
      orientation: 'vertical',
      position: guideX,
      start: minY,
      end: maxY,
    });
  }
  if (bestY !== null) {
    guides.push({
      orientation: 'horizontal',
      position: guideY,
      start: minX,
      end: maxX,
    });
  }

  return {
    guides,
    snapped: { x: moving.x + (bestX ?? 0), y: moving.y + (bestY ?? 0) },
    snappedX: bestX !== null,
    snappedY: bestY !== null,
  };
}
