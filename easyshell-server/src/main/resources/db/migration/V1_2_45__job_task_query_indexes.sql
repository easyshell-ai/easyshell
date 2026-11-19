-- Query indexes for job/task scans and list endpoints (SV-01).
CREATE INDEX idx_job_status_started ON job(status, started_at);
CREATE INDEX idx_job_agent_status ON job(agent_id, status);
CREATE INDEX idx_job_agent_created ON job(agent_id, created_at);
CREATE INDEX idx_task_created ON task(created_at, id);
CREATE INDEX idx_task_status_created ON task(status, created_at);
CREATE INDEX idx_agent_status ON agent(status);
