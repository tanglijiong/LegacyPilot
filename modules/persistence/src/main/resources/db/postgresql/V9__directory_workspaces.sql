ALTER TABLE projects ADD COLUMN workspace_mode VARCHAR(24) NOT NULL DEFAULT 'ISOLATED';
ALTER TABLE projects ADD COLUMN local_root VARCHAR(2048);
CREATE UNIQUE INDEX uq_projects_local_root ON projects(local_root);
CREATE TABLE directory_execution_lock (id INTEGER PRIMARY KEY);
INSERT INTO directory_execution_lock (id) VALUES (1);
