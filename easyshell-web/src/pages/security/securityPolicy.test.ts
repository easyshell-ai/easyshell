import { describe, expect, it } from 'vitest';
import {
  buildSecurityPolicyJson,
  parseSecurityPolicy,
  SECURITY_POLICY_EVENTS,
  SECURITY_POLICY_SEVERITIES,
} from './securityPolicy';

describe('securityPolicy', () => {
  it('distinguishes missing policy from malformed JSON', () => {
    expect(parseSecurityPolicy(null)).toEqual({
      values: {},
      base: {},
      notifyBase: {},
      missing: true,
      invalid: false,
    });
    expect(parseSecurityPolicy('   ')).toEqual({
      values: {},
      base: {},
      notifyBase: {},
      missing: true,
      invalid: false,
    });

    expect(parseSecurityPolicy('{broken')).toEqual({
      values: {},
      base: {},
      notifyBase: {},
      missing: false,
      invalid: true,
    });
    expect(parseSecurityPolicy('["not-an-object"]')).toEqual({
      values: {},
      base: {},
      notifyBase: {},
      missing: false,
      invalid: true,
    });
  });

  it('keeps legacy minimumSeverity + channels serialization exact when channelsBySeverity is omitted', () => {
    const json = buildSecurityPolicyJson({
      objective: '  Check SSH exposure  ',
      scope: '  Linux hosts  ',
      minimumSeverity: 'HIGH',
      channels: ['inapp'],
      events: [...SECURITY_POLICY_EVENTS],
    });

    expect(JSON.parse(json)).toEqual({
      objective: 'Check SSH exposure',
      scope: 'Linux hosts',
      executionMode: 'BUILD',
      notifyPolicy: {
        minimumSeverity: 'HIGH',
        channels: ['inapp'],
        events: [
          'FINDING_NEW',
          'REOPENED',
          'NEEDS_REVIEW',
          'SCAN_FAILED',
          'SCAN_PARTIAL',
        ],
      },
    });
  });

  it.each(['notifications', 'severityNotifyPolicy', 'notifyPolicy'])(
    'edits %s as a single threshold policy and keeps an explicit event opt-out on reopen',
    (alias) => {
      const parsed = parseSecurityPolicy(JSON.stringify({
        objective: 'Audit',
        extra: { keep: true },
        [alias]: {
          minSeverity: 'LOW',
          channels: ['telegram'],
          channelsBySeverity: { LOW: ['telegram'] },
          events: [],
          future: 'preserved',
        },
      }));
      expect(parsed.values).toMatchObject({
        minimumSeverity: 'LOW',
        channelsBySeverity: { LOW: ['telegram'] },
        events: [],
      });
      const saved = buildSecurityPolicyJson({
        base: parsed.base,
        notifyBase: parsed.notifyBase,
        objective: 'Audit',
        minimumSeverity: 'HIGH',
        channels: ['inapp'],
        channelsBySeverity: null,
        events: parsed.values.events ?? [...SECURITY_POLICY_EVENTS],
      });
      expect(JSON.parse(saved)).toEqual({
        objective: 'Audit',
        executionMode: 'BUILD',
        extra: { keep: true },
        notifyPolicy: {
          minimumSeverity: 'HIGH',
          channels: ['inapp'],
          events: [],
          future: 'preserved',
        },
      });
      const reopened = parseSecurityPolicy(saved);
      expect(reopened.values.channelsBySeverity).toBeUndefined();
      expect(reopened.values.events).toEqual([]);
    },
  );

  it('reads only the active routing fields while preserving extensions from superseded aliases', () => {
    const parsed = parseSecurityPolicy(JSON.stringify({
      notifications: { minSeverity: 'LOW', channelsBySeverity: { LOW: ['telegram'] }, extra: 1 },
      severityNotifyPolicy: { channels: ['slack'], events: [], other: 2 },
      notifyPolicy: {
        minimumSeverity: 'HIGH', minSeverity: 'LOW', channels: ['inapp'],
        events: ['FINDING_REOPENED', 'scan_failed'], current: 3,
      },
    }));
    expect(parsed.values.minimumSeverity).toBe('HIGH');
    expect(parsed.values.channelsBySeverity).toBeUndefined();
    expect(parsed.values.events).toEqual(['REOPENED', 'SCAN_FAILED']);
    const saved = JSON.parse(buildSecurityPolicyJson({
      base: parsed.base, notifyBase: parsed.notifyBase, objective: 'Check',
      minimumSeverity: 'MEDIUM', channels: ['inapp'], events: parsed.values.events ?? [],
    }));
    expect(saved.notifyPolicy).toEqual({
      extra: 1, other: 2, current: 3,
      minimumSeverity: 'MEDIUM', channels: ['inapp'], events: ['REOPENED', 'SCAN_FAILED'],
    });
    expect(saved).not.toHaveProperty('notifications');
    expect(saved).not.toHaveProperty('severityNotifyPolicy');
  });

  it('does not restore inactive routes when the edited policy is invalid', () => {
    const parsed = parseSecurityPolicy('{"notifyPolicy":null,"notifications":{"channels":["telegram"]}}');
    expect(parsed.values.channels).toBeUndefined();
  });

  it('keeps a legacy flat threshold map distinct from explicit board-only severity routing', () => {
    const flat = parseSecurityPolicy('{"notifications":{"HIGH":["inapp"],"medium":["telegram"]}}');
    expect(flat.values.minimumSeverity).toBe('MEDIUM');
    expect(flat.values.channels).toEqual(['inapp', 'telegram']);
    expect(flat.values.channelsBySeverity).toBeUndefined();
    expect(flat.values.events).toBeUndefined();

    const board = parseSecurityPolicy('{"notifyPolicy":{"channelsBySeverity":{},"channels":["telegram"]}}');
    expect(board.values.channelsBySeverity).toEqual({});
    const saved = JSON.parse(buildSecurityPolicyJson({
      base: flat.base, notifyBase: flat.notifyBase, objective: 'Check',
      channelsBySeverity: { HIGH: ['inapp'] }, events: ['SCAN_PARTIAL'],
    }));
    expect(saved.notifyPolicy).toEqual({
      channelsBySeverity: { HIGH: ['inapp'] }, channels: ['inapp'], events: ['SCAN_PARTIAL'],
    });
  });

  it('parses per-severity channelsBySeverity including explicit empty array for dashboard-only LOW', () => {
    const raw = JSON.stringify({
      objective: 'Inspect listening ports',
      scope: 'prod',
      provider: 'openai',
      notifyPolicy: {
        minSeverity: 'MEDIUM',
        channels: ['inapp', 'feishu'],
        channelsBySeverity: {
          HIGH: [' inapp ', 'feishu', 'inapp', ''],
          MEDIUM: ['inapp'],
          LOW: [],
          UNKNOWN_LEVEL: ['slack'],
        },
        events: ['FINDING_NEW', 'REOPENED', 'NOT_REAL'],
        customNotifyFlag: true,
      },
    });

    const parsed = parseSecurityPolicy(raw);
    expect(parsed.missing).toBe(false);
    expect(parsed.invalid).toBe(false);
    expect(parsed.values).toEqual({
      aiSettings: { provider: 'openai' },
      objective: 'Inspect listening ports',
      scope: 'prod',
      minimumSeverity: 'MEDIUM',
      channels: ['inapp', 'feishu'],
      channelsBySeverity: {
        HIGH: ['inapp', 'feishu'],
        MEDIUM: ['inapp'],
        LOW: [],
      },
      events: ['FINDING_NEW', 'REOPENED'],
    });
    expect(parsed.base.provider).toBe('openai');
    expect(parsed.notifyBase.customNotifyFlag).toBe(true);
  });

  it('clears all model overrides without dropping other policy fields', () => {
    const parsed = parseSecurityPolicy('{"provider":"p","model":"m","reasoningEffort":"high","future":1}');
    expect(parsed.values.aiSettings).toEqual({ provider: 'p', model: 'm', reasoningEffort: 'high' });
    const saved = JSON.parse(buildSecurityPolicyJson({
      base: parsed.base, objective: 'check', events: [], aiSettings: { provider: '', model: '', reasoningEffort: '' },
    }));
    expect(saved.future).toBe(1);
    for (const field of ['provider', 'model', 'reasoningEffort']) expect(saved).not.toHaveProperty(field);
  });

  it('serializes channelsBySeverity cleanly, preserves unknown fields, and derives fallback channels union when channels is omitted', () => {
    expect(SECURITY_POLICY_SEVERITIES).toEqual(['HIGH', 'MEDIUM', 'LOW']);

    const initial = parseSecurityPolicy(
      JSON.stringify({
        objective: 'Old objective',
        provider: 'provider-a',
        notifyPolicy: {
          customField: 'keep-me',
        },
      }),
    );

    const updatedJson = buildSecurityPolicyJson({
      objective: 'Check SSH root login',
      channelsBySeverity: {
        HIGH: ['inapp', 'feishu', 'inapp'],
        MEDIUM: [' inapp '],
        LOW: [],
      },
      events: ['FINDING_NEW', 'NEEDS_REVIEW'],
      base: initial.base,
      notifyBase: initial.notifyBase,
    });

    expect(JSON.parse(updatedJson)).toEqual({
      objective: 'Check SSH root login',
      provider: 'provider-a',
      executionMode: 'BUILD',
      notifyPolicy: {
        customField: 'keep-me',
        channels: ['inapp', 'feishu'],
        channelsBySeverity: {
          HIGH: ['inapp', 'feishu'],
          MEDIUM: ['inapp'],
          LOW: [],
        },
        events: ['FINDING_NEW', 'NEEDS_REVIEW'],
      },
    });
  });

  it('preserves an existing notifyBase.channelsBySeverity on round-trip when a legacy caller does not pass channelsBySeverity', () => {
    const parsed = parseSecurityPolicy(
      JSON.stringify({
        objective: 'Audit sudoers',
        notifyPolicy: {
          minimumSeverity: 'MEDIUM',
          channels: ['inapp', 'slack'],
          channelsBySeverity: {
            HIGH: ['inapp', 'slack'],
            MEDIUM: ['inapp'],
            LOW: [],
          },
          events: ['FINDING_NEW'],
        },
      }),
    );

    const roundTripped = JSON.parse(
      buildSecurityPolicyJson({
        objective: parsed.values.objective ?? '',
        minimumSeverity: parsed.values.minimumSeverity,
        channels: parsed.values.channels ?? [],
        events: parsed.values.events ?? [],
        base: parsed.base,
        notifyBase: parsed.notifyBase,
      }),
    );

    expect(roundTripped.notifyPolicy.channelsBySeverity).toEqual({
      HIGH: ['inapp', 'slack'],
      MEDIUM: ['inapp'],
      LOW: [],
    });
  });
});
