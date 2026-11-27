import { useState } from 'react';
import { Button, Spin } from 'antd';
import { ArrowRightOutlined, DownOutlined, ReloadOutlined, RightOutlined } from '@ant-design/icons';
import type { DashboardStats, Task } from '../../../types';
import type { OfficeKey } from '../officeKeys';
import { formatTime } from '../../../utils/format';

const TASK_STATES: Record<number, OfficeKey> = {
  0: 'taskPending',
  1: 'taskRunning',
  2: 'taskSuccess',
  3: 'taskPartial',
  4: 'taskFailed',
  5: 'taskTimeout',
  6: 'taskConfirmation',
};

const TASK_TONES: Record<number, string> = {
  0: 'pending',
  1: 'running',
  2: 'success',
  3: 'partial',
  4: 'failed',
  5: 'timeout',
  6: 'pending',
};

export interface OpsBulletinProps {
  hasSnapshot: boolean;
  pending: boolean;
  statsError: boolean;
  statsPending: boolean;
  missionStats: DashboardStats | null;
  recentTasks: Task[] | null;
  now: number;
  expanded: boolean;
  onToggleExpanded: () => void;
  onReload: () => void;
  onRetryStats: () => void;
  text: (key: OfficeKey, options?: Record<string, unknown>) => string;
}

export function OpsBulletin({
  hasSnapshot,
  pending,
  statsError,
  statsPending,
  missionStats,
  recentTasks,
  now,
  expanded,
  onToggleExpanded,
  onReload,
  onRetryStats,
  text,
}: OpsBulletinProps) {
  const [taskFilter, setTaskFilter] = useState<'all' | 'running' | 'failed'>('all');

  const taskMoment = (value: string) => {
    const parsed = Date.parse(value);
    if (!Number.isFinite(parsed)) return null;
    const elapsed = Math.max(0, now - parsed);
    const relative =
      elapsed < 60_000
        ? text('justNow')
        : elapsed < 3_600_000
          ? text('minutesAgo', { count: Math.floor(elapsed / 60_000) })
          : elapsed < 86_400_000
            ? text('hoursAgo', { count: Math.floor(elapsed / 3_600_000) })
            : text('daysAgo', { count: Math.floor(elapsed / 86_400_000) });
    return { relative, absolute: formatTime(new Date(parsed).toISOString()) };
  };

  const filteredTasks = (recentTasks ?? [])
    .filter(task => (taskFilter === 'running' ? task.status === 1 : taskFilter === 'failed' ? task.status === 4 : true))
    .slice(0, 8);

  return (
    <section className="studio-bulletin" id="studio-bulletin" data-testid="recent-tasks-card" data-expanded={expanded}>
      {!expanded ? (
        <div className="studio-bulletin-bar">
          <button
            type="button"
            className="studio-room-toggle"
            aria-expanded={false}
            aria-label={text('expandBulletin')}
            onClick={onToggleExpanded}
          >
            <RightOutlined />
          </button>
          <strong className="studio-bulletin-bar-title">{text('taskActivity')}</strong>
          {missionStats && recentTasks ? (
            filteredTasks.length > 0 ? (
              <ol className="studio-bulletin-inline-list">
                {filteredTasks.slice(0, 1).map(task => {
                  const tone = TASK_TONES[task.status] ?? 'unknown';
                  return (
                    <li
                      key={task.id}
                      className="studio-bulletin-inline-item"
                      data-tone={tone}
                      data-failed={task.status === 4}
                      data-testid={`task-event-${task.id}`}
                    >
                      <span className="office-event-chip">{text(TASK_STATES[task.status] ?? 'taskUnknown')}</span>
                      <a href={`/task?taskId=${encodeURIComponent(task.id)}`}>{task.name || task.id}</a>
                    </li>
                  );
                })}
              </ol>
            ) : (
              <span className="studio-bulletin-bar-muted">{text('noEvents')}</span>
            )
          ) : !hasSnapshot && pending ? (
            <span className="studio-bulletin-bar-muted">{text('loadingBase')}</span>
          ) : !hasSnapshot && !pending ? (
            <span className="studio-bulletin-bar-state" role="status">
              <span>{text('eventsUnavailable')}</span>
              <Button size="small" icon={<ReloadOutlined />} onClick={onReload} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </span>
          ) : statsError ? (
            <span className="studio-bulletin-bar-state" role="status">
              <span>{text('eventsFailed')}</span>
              <Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={onRetryStats} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </span>
          ) : (
            <span className="studio-bulletin-bar-state" role="status">
              <span>{text('eventsUnavailable')}</span>
              <Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={onRetryStats} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </span>
          )}
          {missionStats && recentTasks && missionStats.taskSuccessRate != null && (
            <span className="studio-bulletin-bar-rate">{Number(missionStats.taskSuccessRate.toFixed(1))}%</span>
          )}
          <a className="studio-bulletin-all" href="/task">
            <span>{text('allEvents')}</span>
            <ArrowRightOutlined />
          </a>
        </div>
      ) : (
        <>
      <header className="studio-bulletin-head">
        <div className="studio-bulletin-title">
          <button
            type="button"
            className="studio-room-toggle"
            aria-expanded={expanded}
            aria-label={expanded ? text('collapseBulletin') : text('expandBulletin')}
            onClick={onToggleExpanded}
          >
            {expanded ? <DownOutlined /> : <RightOutlined />}
          </button>
          <div>
            <span className="office-kicker">{text('eventsHint')}</span>
            <h2>{text('taskActivity')}</h2>
          </div>
          <span className="office-feed-live">
            <i aria-hidden="true" />
            {text('live')}
          </span>
        </div>

        <div className="studio-bulletin-right">
          {missionStats && recentTasks && (
            <div className="studio-bulletin-summary">
              <span>{text('todayMissions')}: <strong>{missionStats.todayTasks ?? '—'}</strong></span>
              <span>
                {text('successRate')}:{' '}
                <strong>{missionStats.taskSuccessRate == null ? '—' : `${Number(missionStats.taskSuccessRate.toFixed(1))}%`}</strong>
              </span>
            </div>
          )}

          {expanded && recentTasks && recentTasks.length > 0 && (
            <div className="studio-bulletin-filters" role="group" aria-label={text('filterStatus')}>
              {(['all', 'running', 'failed'] as const).map(key => (
                <button
                  key={key}
                  type="button"
                  aria-pressed={taskFilter === key}
                  onClick={() => setTaskFilter(key)}
                >
                  {text(key === 'all' ? 'allTasksFilter' : key === 'running' ? 'runningTasksFilter' : 'failedTasksFilter')}
                </button>
              ))}
            </div>
          )}

          <a className="studio-bulletin-all" href="/task">
            <span>{text('allEvents')}</span>
            <ArrowRightOutlined />
          </a>
        </div>
      </header>

      {expanded && (
        <div className="studio-bulletin-body">
          {missionStats && recentTasks ? (
            filteredTasks.length ? (
              <ol className="studio-bulletin-grid">
                {filteredTasks.map(task => {
                  const tone = TASK_TONES[task.status] ?? 'unknown';
                  const moment = taskMoment(task.createdAt);
                  return (
                    <li
                      key={task.id}
                      className="office-event studio-bulletin-card"
                      data-tone={tone}
                      data-failed={task.status === 4}
                      data-testid={`task-event-${task.id}`}
                    >
                      <span className="office-event-rail" aria-hidden="true" />
                      <div className="office-event-body">
                        <div className="office-event-top">
                          <span className="office-event-chip">{text(TASK_STATES[task.status] ?? 'taskUnknown')}</span>
                          <time dateTime={task.createdAt} title={moment?.absolute}>
                            {moment?.relative ?? text('unavailable')}
                          </time>
                        </div>
                        <a href={`/task?taskId=${encodeURIComponent(task.id)}`}>{task.name || task.id}</a>
                        <small className="office-event-absolute">{moment?.absolute ?? text('unavailable')}</small>
                      </div>
                    </li>
                  );
                })}
              </ol>
            ) : (
              <div className="office-feed-empty">
                <p>{text('noEvents')}</p>
              </div>
            )
          ) : null}

          {!hasSnapshot && pending ? (
            <div className="office-feed-loading">
              <Spin size="small" />
              <p>{text('loadingBase')}</p>
            </div>
          ) : null}

          {!hasSnapshot && !pending ? (
            <div className="office-feed-state" data-tone="error" role="status">
              <strong>{text('eventsUnavailable')}</strong>
              <Button size="small" icon={<ReloadOutlined />} onClick={onReload} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </div>
          ) : null}

          {statsError ? (
            <div className="office-feed-state" data-tone="error" role="status">
              <strong>{text('eventsFailed')}</strong>
              <Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={onRetryStats} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </div>
          ) : null}

          {hasSnapshot && !statsError && !recentTasks ? (
            <div className="office-feed-state" data-tone="warning" role="status">
              <strong>{text('eventsUnavailable')}</strong>
              <Button size="small" icon={<ReloadOutlined />} loading={statsPending} onClick={onRetryStats} data-testid="task-activity-retry">
                {text('retry')}
              </Button>
            </div>
          ) : null}
        </div>
      )}
        </>
      )}
    </section>
  );
}
