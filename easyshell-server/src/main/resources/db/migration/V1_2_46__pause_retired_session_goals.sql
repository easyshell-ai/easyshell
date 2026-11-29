-- The workspace automation UI was removed; never let historical ACTIVE goals keep auto-continuing.
UPDATE ai_session_goal
SET state = 'PAUSED', auto_continue = FALSE, reason = '功能已下线',
    version = version + 1, updated_at = CURRENT_TIMESTAMP(6)
WHERE state = 'ACTIVE';
