ALTER TABLE conversation_turns ADD COLUMN library_json TEXT;
ALTER TABLE run_execution_commands ADD COLUMN library_selection TEXT;
CREATE TABLE library_documents (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL REFERENCES projects(id),
 enabled BOOLEAN NOT NULL, deleted BOOLEAN NOT NULL, version BIGINT NOT NULL,
 current_version_id VARCHAR(96), payload TEXT NOT NULL, UNIQUE(project_id,id)
);
CREATE INDEX idx_library_documents_project ON library_documents(project_id,deleted,enabled);
CREATE TABLE library_versions (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL,
 document_id VARCHAR(96) NOT NULL, version_number BIGINT NOT NULL, state VARCHAR(24) NOT NULL,
 original_sha256 VARCHAR(64) NOT NULL, original_bytes BIGINT NOT NULL, payload TEXT NOT NULL,
 UNIQUE(document_id,version_number), UNIQUE(project_id,id),
 FOREIGN KEY(project_id,document_id) REFERENCES library_documents(project_id,id)
);
CREATE TABLE library_chunks (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL, version_id VARCHAR(96) NOT NULL,
 payload TEXT NOT NULL, FOREIGN KEY(project_id,version_id) REFERENCES library_versions(project_id,id)
);
CREATE INDEX idx_library_chunks_version ON library_chunks(project_id,version_id);
CREATE TABLE library_jobs (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL, document_id VARCHAR(96) NOT NULL,
 version_id VARCHAR(96) NOT NULL, state VARCHAR(24) NOT NULL, attempts INTEGER NOT NULL,
 owner VARCHAR(128), lease_expires_at TIMESTAMP, payload TEXT NOT NULL,
 FOREIGN KEY(project_id,version_id) REFERENCES library_versions(project_id,id)
);
CREATE INDEX idx_library_jobs_claim ON library_jobs(state,lease_expires_at);
CREATE TABLE library_snapshots (
 owner_type VARCHAR(16) NOT NULL, owner_id VARCHAR(96) NOT NULL,
 project_id VARCHAR(96) NOT NULL REFERENCES projects(id), payload TEXT NOT NULL,
 PRIMARY KEY(owner_type,owner_id)
);
CREATE TABLE library_previews (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL REFERENCES projects(id),
 expires_at TIMESTAMP NOT NULL, payload TEXT NOT NULL
);
CREATE TABLE library_settings (
 project_id VARCHAR(96) PRIMARY KEY REFERENCES projects(id), enabled BOOLEAN NOT NULL,
 version BIGINT NOT NULL
);
CREATE TABLE library_requests (
 project_id VARCHAR(96) NOT NULL REFERENCES projects(id), request_key VARCHAR(128) NOT NULL,
 request_hash VARCHAR(64) NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(project_id,request_key)
);
CREATE TABLE library_events (
 id VARCHAR(96) PRIMARY KEY, project_id VARCHAR(96) NOT NULL REFERENCES projects(id),
 actor VARCHAR(256) NOT NULL, action VARCHAR(32) NOT NULL, target_id VARCHAR(96),
 created_at TIMESTAMP NOT NULL
);
