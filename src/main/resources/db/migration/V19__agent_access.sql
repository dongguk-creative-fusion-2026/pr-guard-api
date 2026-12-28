CREATE TABLE agent_project_members (
    github_user_id bigint NOT NULL CHECK (github_user_id > 0),
    project_id bigint NOT NULL REFERENCES projects(id) ON DELETE CASCADE,
    PRIMARY KEY (github_user_id, project_id)
);

CREATE TABLE agent_devices (
    device_hash text PRIMARY KEY,
    user_code text NOT NULL UNIQUE,
    github_user_id bigint,
    denied boolean NOT NULL DEFAULT false,
    expires_at timestamptz NOT NULL DEFAULT now() + interval '10 minutes'
);
CREATE INDEX agent_device_expiry ON agent_devices(expires_at);

CREATE TABLE agent_sessions (
    token_hash text PRIMARY KEY,
    grant_id text NOT NULL,
    github_user_id bigint NOT NULL,
    expires_at timestamptz NOT NULL DEFAULT now() + interval '7 days'
);
CREATE INDEX agent_session_expiry ON agent_sessions(expires_at);
CREATE INDEX agent_session_grant ON agent_sessions(grant_id);
