import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Button, Space, Tag, Typography } from 'antd';
import { CloseOutlined } from '@ant-design/icons';
import { useNavigate } from 'react-router-dom';
import { useTranslation } from 'react-i18next';
import {
  getSecurityScans,
  type SecurityScanSummary,
} from '../../api/security';
import HostIdentity from './HostIdentity';
import { summarizeScanTargets } from './hostIdentity';
import { isTerminalScanStatus, resolveScanStatusPresentation } from './scanStatus';
import { securityScanDetailPath } from './securityNavigation';

const DISMISSED_STORAGE_KEY = 'easyshell.security.dismissedScanFeedback.v1';
const MAX_COLLAPSED_ACTIVE = 3;
const MAX_VISIBLE_RECENT_FEEDBACK = 3;
const POLL_INTERVAL_MS = 5000;

export interface ScansActivitySnapshot {
  loaded: boolean;
  activeCount: number;
  recentTotal: number;
  completedZeroRiskCount: number;
}

export interface ActiveInvestigationsProps {
  refreshToken?: number;
  onScansSnapshot?: (snapshot: ScansActivitySnapshot) => void;
}

function readDismissedKeys(): Set<string> {
  try {
    const raw = window.localStorage.getItem(DISMISSED_STORAGE_KEY);
    if (!raw) return new Set();
    const parsed = JSON.parse(raw) as unknown;
    if (!Array.isArray(parsed)) return new Set();
    return new Set(parsed.filter((item): item is string => typeof item === 'string'));
  } catch {
    return new Set();
  }
}

function writeDismissedKeys(keys: Set<string>): void {
  try {
    const bounded = Array.from(keys).slice(-100);
    window.localStorage.setItem(DISMISSED_STORAGE_KEY, JSON.stringify(bounded));
  } catch {
    // Ignore storage quota or private-mode errors.
  }
}

function feedbackKey(scan: Pick<SecurityScanSummary, 'id' | 'status'>): string {
  return `${scan.id}:${scan.status}`;
}

export default function ActiveInvestigations({
  refreshToken = 0,
  onScansSnapshot,
}: ActiveInvestigationsProps) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const [activeScans, setActiveScans] = useState<SecurityScanSummary[]>([]);
  const [recentScans, setRecentScans] = useState<SecurityScanSummary[]>([]);
  const [expanded, setExpanded] = useState(false);
  const [dismissed, setDismissed] = useState<Set<string>>(() => readDismissedKeys());
  const requestRef = useRef(0);
  const snapshotCallbackRef = useRef(onScansSnapshot);

  useEffect(() => {
    snapshotCallbackRef.current = onScansSnapshot;
  }, [onScansSnapshot]);

  const fetchActivity = useCallback(async () => {
    const reqId = ++requestRef.current;
    try {
      const [activeRes, recentRes] = await Promise.all([
        Promise.resolve(getSecurityScans({ active: true, size: 10 })).catch(() => undefined),
        Promise.resolve(getSecurityScans({ page: 0, size: 8 })).catch(() => undefined),
      ]);
      if (reqId !== requestRef.current) return;

      const nextActive =
        activeRes?.code === 200 && activeRes.data
          ? (activeRes.data.items ?? [])
          : null;
      const nextRecent =
        recentRes?.code === 200 && recentRes.data
          ? (recentRes.data.items ?? [])
          : null;

      if (nextActive !== null) setActiveScans(nextActive);
      if (nextRecent !== null) setRecentScans(nextRecent);

      if (nextActive !== null || nextRecent !== null) {
        const effectiveActiveCount =
          activeRes?.code === 200 && activeRes.data
            ? (activeRes.data.total ?? nextActive?.length ?? 0)
            : 0;
        const effectiveRecentTotal =
          recentRes?.code === 200 && recentRes.data
            ? (recentRes.data.total ?? nextRecent?.length ?? 0)
            : effectiveActiveCount;
        const completedZeroRiskCount = (nextRecent ?? []).filter(
          (item) => item.status === 'COMPLETED' && item.findingCount === 0,
        ).length;
        snapshotCallbackRef.current?.({
          loaded: true,
          activeCount: effectiveActiveCount,
          recentTotal: effectiveRecentTotal,
          completedZeroRiskCount,
        });
      }
    } catch {
      // Best-effort strip; main tabs keep functioning independently.
    }
  }, []);

  useEffect(() => {
    void fetchActivity();
  }, [fetchActivity, refreshToken]);

  useEffect(() => {
    const reqRef = requestRef;
    let timer: number | null = null;

    const scheduleNext = () => {
      if (timer !== null) window.clearTimeout(timer);
      if (document.hidden) return;
      timer = window.setTimeout(() => {
        void fetchActivity().finally(() => {
          if (!document.hidden) scheduleNext();
        });
      }, POLL_INTERVAL_MS);
    };

    const handleVisibilityChange = () => {
      if (document.hidden) {
        if (timer !== null) {
          window.clearTimeout(timer);
          timer = null;
        }
      } else {
        void fetchActivity().finally(scheduleNext);
      }
    };

    scheduleNext();
    document.addEventListener('visibilitychange', handleVisibilityChange);
    return () => {
      if (timer !== null) window.clearTimeout(timer);
      document.removeEventListener('visibilitychange', handleVisibilityChange);
      ++reqRef.current;
    };
  }, [fetchActivity]);

  const unreadTerminalScans = useMemo(
    () =>
      recentScans
        .filter((scan) => isTerminalScanStatus(scan.status) && !dismissed.has(feedbackKey(scan)))
        .slice(0, MAX_VISIBLE_RECENT_FEEDBACK),
    [recentScans, dismissed],
  );

  const dismissOne = (scan: SecurityScanSummary) => {
    setDismissed((prev) => {
      const next = new Set(prev);
      next.add(feedbackKey(scan));
      writeDismissedKeys(next);
      return next;
    });
  };

  const dismissAllVisible = () => {
    setDismissed((prev) => {
      const next = new Set(prev);
      for (const scan of unreadTerminalScans) next.add(feedbackKey(scan));
      writeDismissedKeys(next);
      return next;
    });
  };

  if (activeScans.length === 0 && unreadTerminalScans.length === 0) {
    return null;
  }

  const visibleActive = expanded
    ? activeScans
    : activeScans.slice(0, MAX_COLLAPSED_ACTIVE);
  const hiddenActiveCount = Math.max(0, activeScans.length - MAX_COLLAPSED_ACTIVE);

  const renderFeedbackText = (scan: SecurityScanSummary): string => {
    if (scan.status === 'COMPLETED') {
      return scan.findingCount > 0
        ? t('security.invest.active.completedWithRisks', {
            id: scan.id,
            count: scan.findingCount,
          })
        : t('security.invest.active.completedZero', { id: scan.id });
    }
    if (scan.status === 'PARTIAL') {
      return t('security.invest.active.partialOutcome', {
        id: scan.id,
        count: scan.findingCount,
      });
    }
    if (scan.status === 'FAILED') {
      return t('security.invest.active.failedOutcome', { id: scan.id });
    }
    return t('security.invest.active.cancelledOutcome', { id: scan.id });
  };

  return (
    <section
      className="security-activity-strip"
      aria-label={t('security.invest.active.sectionLabel')}
      data-testid="security-activity-strip"
    >
      {activeScans.length > 0 && (
        <div className="security-active-block" data-testid="security-active-investigations">
          <div className="security-active-header">
            <Typography.Text strong>
              {t('security.invest.active.activeTitle', { count: activeScans.length })}
            </Typography.Text>
            {hiddenActiveCount > 0 && (
              <Button
                size="small"
                type="link"
                onClick={() => setExpanded((current) => !current)}
                data-testid="security-active-toggle"
              >
                {expanded
                  ? t('security.invest.active.collapse')
                  : t('security.invest.active.expandMore', { count: hiddenActiveCount })}
              </Button>
            )}
          </div>

          <div className="security-active-list">
            {visibleActive.map((scan) => {
              const statusInfo = resolveScanStatusPresentation(scan);
              const targetsSummary = summarizeScanTargets(scan.targets, scan.targetCount, 2);
              const canExplicitStart =
                scan.canStart === true && scan.launchState !== 'UNKNOWN';

              return (
                <div
                  key={scan.id}
                  className="security-active-row"
                  data-tone={statusInfo.tone}
                  data-testid={`security-active-scan-${scan.id}`}
                >
                  <div className="security-active-main">
                    <div className="security-active-top">
                      <button
                        type="button"
                        className="security-run-id"
                        onClick={() => navigate(securityScanDetailPath(scan.id))}
                      >
                        #{scan.id}
                      </button>
                      <Tag color={statusInfo.tagColor}>{t(statusInfo.labelKey)}</Tag>
                      <span className="security-active-targets">
                        {targetsSummary.hasTargets ? (
                          <>
                            {targetsSummary.visible.map((host) => (
                              <HostIdentity key={host.agentId} identity={host} compact />
                            ))}
                            {targetsSummary.remainingCount > 0 && (
                              <Tag>
                                {t('security.invest.host.moreHosts', {
                                  count: targetsSummary.remainingCount,
                                })}
                              </Tag>
                            )}
                          </>
                        ) : (
                          <Typography.Text type="secondary">
                            {t('security.invest.host.targetCountFallback', {
                              count: scan.targetCount,
                            })}
                          </Typography.Text>
                        )}
                      </span>
                    </div>

                    <div className="security-active-desc">
                      <span>{t(statusInfo.descKey)}</span>
                      {scan.status === 'WAITING' && scan.waitingSummary ? (
                        <strong className="security-active-waiting">
                          {t('security.invest.active.waitingReason', {
                            summary: scan.waitingSummary,
                          })}
                        </strong>
                      ) : scan.latestStep ? (
                        <span className="security-active-step">
                          {t('security.invest.active.latestStep', { step: scan.latestStep })}
                        </span>
                      ) : null}
                    </div>
                  </div>

                  <div className="security-active-actions">
                    <Button
                      size="small"
                      type={scan.status === 'WAITING' ? 'primary' : 'default'}
                      onClick={() => navigate(securityScanDetailPath(scan.id))}
                    >
                      {scan.status === 'WAITING'
                        ? t('security.invest.active.handleWaiting')
                        : canExplicitStart
                          ? t('security.invest.active.explicitStart')
                          : t('security.invest.active.viewDetail')}
                    </Button>
                  </div>
                </div>
              );
            })}
          </div>
        </div>
      )}

      {unreadTerminalScans.length > 0 && (
        <div className="security-recent-feedback" data-testid="security-recent-feedback">
          <div className="security-recent-header">
            <Typography.Text type="secondary" style={{ fontSize: 13 }}>
              {t('security.invest.active.recentTitle')}
            </Typography.Text>
            {unreadTerminalScans.length > 1 && (
              <Button size="small" type="link" onClick={dismissAllVisible}>
                {t('security.invest.active.dismissAll')}
              </Button>
            )}
          </div>
          <div className="security-recent-pills">
            {unreadTerminalScans.map((scan) => {
              const statusInfo = resolveScanStatusPresentation(scan, {
                expandZeroFindingsCompleted: true,
              });
              return (
                <div
                  key={feedbackKey(scan)}
                  className="security-feedback-pill"
                  data-tone={statusInfo.tone}
                  data-testid={`security-feedback-pill-${scan.id}`}
                >
                  <span className="security-feedback-text">{renderFeedbackText(scan)}</span>
                  <Space size={4}>
                    <Button
                      size="small"
                      type="link"
                      onClick={() => navigate(securityScanDetailPath(scan.id))}
                    >
                      {t('security.invest.active.viewDetail')}
                    </Button>
                    <Button
                      size="small"
                      type="text"
                      icon={<CloseOutlined />}
                      aria-label={`${t('security.invest.active.dismiss')} #${scan.id}`}
                      onClick={() => dismissOne(scan)}
                    />
                  </Space>
                </div>
              );
            })}
          </div>
        </div>
      )}
    </section>
  );
}
