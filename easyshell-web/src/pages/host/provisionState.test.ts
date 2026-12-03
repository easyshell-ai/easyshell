import { expect, it } from 'vitest';
import { canDeployProvision, isActiveProvision } from './provisionState';
it('requires a current attempt ID and a delivered active state', () => {
  expect(isActiveProvision({ provisionStatus: 'QUEUED', latestAttemptId: 'attempt' })).toBe(true);
  expect(isActiveProvision({ provisionStatus: 'PREFLIGHT', latestAttemptId: 'attempt' })).toBe(true);
  expect(isActiveProvision({ provisionStatus: 'QUEUED', latestAttemptId: null })).toBe(false);
  expect(isActiveProvision({ provisionStatus: 'CONNECTING', latestAttemptId: null })).toBe(false);
  expect(isActiveProvision({ provisionStatus: 'INSTALLED_UNVERIFIED', latestAttemptId: 'attempt' })).toBe(false);
});
it('allows a saved import to deploy without prior inspection', () => {
  expect(canDeployProvision({ provisionStatus: 'SAVED', targetRevision: 2 })).toBe(true);
  expect(canDeployProvision({ provisionStatus: 'SAVED' })).toBe(false);
  expect(canDeployProvision({ provisionStatus: 'SAVED', targetRevision: 2, archived: true })).toBe(false);
});

it('requires authoritative inspection eligibility for non-saved terminal states', () => {
  const target = { provisionStatus: 'FRESH_INSTALL_ELIGIBLE', targetRevision: 2, eligibleRevision: 2, inspectedAt: '2026-11-12T00:00:00Z' };
  expect(canDeployProvision(target)).toBe(true);
  expect(canDeployProvision({ ...target, eligibleRevision: 1 })).toBe(false);
  expect(canDeployProvision({ ...target, inspectedAt: null })).toBe(false);
});
