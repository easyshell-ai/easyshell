-- H-2 structured security result. The payload is an independent, bounded JSON object;
-- job.output keeps its existing text semantics and never supplies the business result.
ALTER TABLE job ADD COLUMN result_payload MEDIUMTEXT NULL;
ALTER TABLE job_send_attempt ADD COLUMN result_payload MEDIUMTEXT NULL;
