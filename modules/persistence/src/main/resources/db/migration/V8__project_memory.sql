CREATE TABLE memory_settings (
 project_id VARCHAR(96) PRIMARY KEY REFERENCES projects(id), enabled BOOLEAN NOT NULL,
 automatic_candidates BOOLEAN NOT NULL, version BIGINT NOT NULL, candidate_since TIMESTAMP
);
CREATE TABLE memory_entries (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL REFERENCES projects(id),
 status VARCHAR(24) NOT NULL, current_version BIGINT NOT NULL, kind VARCHAR(32) NOT NULL,
 topic VARCHAR(160) NOT NULL, source_id VARCHAR(96), content_hash VARCHAR(64) NOT NULL,
 created_by VARCHAR(256) NOT NULL, confirmed_by VARCHAR(256) NOT NULL,
 created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL, expires_at TIMESTAMP
);
CREATE INDEX idx_memory_project ON memory_entries(project_id,status);
CREATE TABLE memory_versions (
 entry_id VARCHAR(96) NOT NULL REFERENCES memory_entries(id), version BIGINT NOT NULL,
 payload TEXT NOT NULL, PRIMARY KEY(entry_id,version)
);
CREATE TABLE memory_sources (
 entry_id VARCHAR(96) NOT NULL, version BIGINT NOT NULL, ordinal INTEGER NOT NULL,
 payload TEXT NOT NULL, PRIMARY KEY(entry_id,version,ordinal),
 FOREIGN KEY(entry_id,version) REFERENCES memory_versions(entry_id,version)
);
CREATE TABLE memory_requests (
 project_id VARCHAR(96) NOT NULL, request_key VARCHAR(128) NOT NULL,
 request_hash VARCHAR(64) NOT NULL, response_json TEXT NOT NULL,
 PRIMARY KEY(project_id,request_key)
);
CREATE TABLE memory_snapshots (
 turn_id VARCHAR(96) PRIMARY KEY REFERENCES conversation_turns(id),
 project_id VARCHAR(96) NOT NULL REFERENCES projects(id), payload TEXT NOT NULL
);
CREATE TABLE memory_events (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL, entry_id VARCHAR(96),
 version BIGINT NOT NULL, actor VARCHAR(256) NOT NULL, action VARCHAR(32) NOT NULL,
 created_at TIMESTAMP NOT NULL
);
CREATE TABLE memory_jobs (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL REFERENCES projects(id),
 source_id VARCHAR(96) NOT NULL, extractor_version INTEGER NOT NULL,
 state VARCHAR(24) NOT NULL, attempts INTEGER NOT NULL, calls INTEGER NOT NULL,
 elapsed_millis BIGINT NOT NULL, tokens BIGINT NOT NULL, owner VARCHAR(128),
 lease_expires_at TIMESTAMP, reason VARCHAR(256) NOT NULL,
 created_at TIMESTAMP NOT NULL, updated_at TIMESTAMP NOT NULL,
 CONSTRAINT uq_memory_job UNIQUE(project_id,source_id,extractor_version)
);
CREATE INDEX idx_memory_job_claim ON memory_jobs(state,lease_expires_at);
CREATE TABLE memory_model_budget (
 id INTEGER PRIMARY KEY, usage_day VARCHAR(10) NOT NULL, calls BIGINT NOT NULL, tokens BIGINT NOT NULL
);
INSERT INTO memory_model_budget VALUES (1,'1970-01-01',0,0);
