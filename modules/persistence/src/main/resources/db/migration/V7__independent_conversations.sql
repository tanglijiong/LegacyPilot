CREATE TABLE conversations (
  id VARCHAR(96) PRIMARY KEY,
  title VARCHAR(256) NOT NULL,
  project_id VARCHAR(96),
  created_at TIMESTAMP NOT NULL,
  updated_at TIMESTAMP NOT NULL,
  CONSTRAINT fk_conversation_project FOREIGN KEY (project_id) REFERENCES projects(id)
);
INSERT INTO conversations (id, title, project_id, created_at, updated_at)
SELECT conversation_id, SUBSTRING(MIN(requirement_text) FROM 1 FOR 200), project_id, MIN(created_at), MAX(created_at)
FROM tasks GROUP BY conversation_id, project_id;
CREATE TABLE conversation_turns (
  id VARCHAR(96) PRIMARY KEY,
  conversation_id VARCHAR(96) NOT NULL,
  sequence_number BIGINT NOT NULL,
  preference VARCHAR(24) NOT NULL,
  actor VARCHAR(256) NOT NULL,
  content CLOB NOT NULL,
  status VARCHAR(24) NOT NULL,
  result_json CLOB,
  task_id VARCHAR(96),
  run_id VARCHAR(96),
  error_text VARCHAR(2048) NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  attempts INTEGER NOT NULL,
  owner VARCHAR(128),
  lease_expires_at TIMESTAMP,
  created_at TIMESTAMP NOT NULL,
  updated_at TIMESTAMP NOT NULL,
  CONSTRAINT fk_turn_conversation FOREIGN KEY (conversation_id) REFERENCES conversations(id),
  CONSTRAINT uq_turn_sequence UNIQUE (conversation_id, sequence_number),
  CONSTRAINT uq_turn_key UNIQUE (conversation_id, idempotency_key),
  CONSTRAINT uq_turn_task UNIQUE (task_id)
);
CREATE INDEX idx_turn_claim ON conversation_turns(status, lease_expires_at, created_at);
