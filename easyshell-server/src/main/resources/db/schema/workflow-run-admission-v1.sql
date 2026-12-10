CREATE TABLE workflow_run_admission (
    id INT NOT NULL PRIMARY KEY,
    CONSTRAINT ck_workflow_run_admission_singleton CHECK (id = 1)
) ENGINE=InnoDB;

INSERT INTO workflow_run_admission (id) VALUES (1);
