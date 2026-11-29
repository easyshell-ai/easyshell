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
