-- Local Prism data. Preserve opaque row IDs across imports.

CREATE TABLE IF NOT EXISTS profiles (
    id BLOB PRIMARY KEY NOT NULL,
    "slug" TEXT NOT NULL,
    "label" TEXT NOT NULL,
    "position" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS profile_entries (
    id BLOB PRIMARY KEY NOT NULL,
    "profile" TEXT NOT NULL,
    "position" INTEGER NOT NULL,
    "instance_id" TEXT NOT NULL,
    "model" TEXT NOT NULL,
    "reasoning" TEXT NOT NULL DEFAULT '',
    "enabled" INTEGER NOT NULL DEFAULT true,
    "session_share_of_weekly" REAL
);

CREATE TABLE IF NOT EXISTS actions (
    id BLOB PRIMARY KEY NOT NULL,
    "action" TEXT NOT NULL,
    "profile" TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS policy (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "value" TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS hosts (
    id BLOB PRIMARY KEY NOT NULL,
    "name" TEXT NOT NULL,
    "seen_at" INTEGER NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "models_json" TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS threads (
    id BLOB PRIMARY KEY NOT NULL,
    "host" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "profile" TEXT NOT NULL,
    "selection_json" TEXT NOT NULL,
    "model" TEXT NOT NULL,
    "running" INTEGER NOT NULL DEFAULT false,
    "updated_at" INTEGER NOT NULL,
    "report" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS instructions (
    id BLOB PRIMARY KEY NOT NULL,
    "instruction_id" TEXT NOT NULL,
    "host" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "kind" TEXT NOT NULL,
    "from_selection_json" TEXT NOT NULL,
    "selection_json" TEXT NOT NULL,
    "reason" TEXT NOT NULL,
    "state" TEXT NOT NULL,
    "created_at" INTEGER NOT NULL,
    "done_at" INTEGER
);

CREATE TABLE IF NOT EXISTS move_acks (
    id BLOB PRIMARY KEY NOT NULL,
    "instruction_id" TEXT NOT NULL,
    "host" TEXT NOT NULL,
    "state" TEXT NOT NULL,
    "at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS samples (
    id BLOB PRIMARY KEY NOT NULL,
    "account" TEXT NOT NULL,
    "at" INTEGER NOT NULL,
    "used" REAL NOT NULL,
    "running" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS alerts (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "fingerprint" TEXT NOT NULL,
    "episode" TEXT NOT NULL,
    "payload" TEXT NOT NULL,
    "name" TEXT NOT NULL DEFAULT '',
    "check_name" TEXT NOT NULL DEFAULT '',
    "severity" TEXT NOT NULL DEFAULT '',
    "machine" TEXT NOT NULL DEFAULT '',
    "summary" TEXT NOT NULL DEFAULT '',
    "state" TEXT NOT NULL,
    "received_at" INTEGER NOT NULL,
    "resolved_at" INTEGER,
    "missing_since" INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS alert_numbers (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "number" INTEGER NOT NULL,
    "at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS alert_actions (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "alert" TEXT NOT NULL,
    "kind" TEXT NOT NULL,
    "instruction" TEXT NOT NULL DEFAULT '',
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "thread_id" TEXT NOT NULL DEFAULT '',
    "link" TEXT NOT NULL DEFAULT '',
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS pushes (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS t3_sessions (
    id BLOB PRIMARY KEY NOT NULL,
    "machine" TEXT NOT NULL,
    "origin" TEXT NOT NULL,
    "token" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "label" TEXT NOT NULL DEFAULT '',
    "access" TEXT NOT NULL DEFAULT '',
    "paired_at" INTEGER NOT NULL,
    "expires_at" INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS t3_client_sessions (
    id BLOB PRIMARY KEY NOT NULL,
    "machine" TEXT NOT NULL,
    "origin" TEXT NOT NULL,
    "token" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "expires_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS approvals (
    id BLOB PRIMARY KEY NOT NULL,
    "approval_id" TEXT NOT NULL,
    "machine" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "request_id" TEXT NOT NULL,
    "payload" TEXT NOT NULL,
    "state" TEXT NOT NULL,
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS approval_answers (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "approval_id" TEXT NOT NULL,
    "message" TEXT NOT NULL,
    "signature" TEXT NOT NULL DEFAULT '',
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS questions (
    id BLOB PRIMARY KEY NOT NULL,
    "question_id" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL,
    "client" TEXT NOT NULL,
    "via" TEXT NOT NULL DEFAULT '',
    "title" TEXT NOT NULL DEFAULT '',
    "payload" TEXT NOT NULL,
    "state" TEXT NOT NULL,
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS question_answers (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "question_id" TEXT NOT NULL,
    "answers_json" TEXT NOT NULL,
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS agents (
    id BLOB PRIMARY KEY NOT NULL,
    "thread_id" TEXT NOT NULL,
    "kind" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "alert_id" INTEGER NOT NULL DEFAULT 0,
    "target" TEXT NOT NULL,
    "client" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL,
    "link" TEXT NOT NULL DEFAULT '',
    "request_text" TEXT NOT NULL DEFAULT '',
    "state" TEXT NOT NULL,
    "run_status" TEXT NOT NULL DEFAULT '',
    "question_pending" INTEGER NOT NULL DEFAULT false,
    "last_message" TEXT NOT NULL DEFAULT '',
    "requested_by" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "next_check" INTEGER NOT NULL DEFAULT 0,
    "reported_run" TEXT NOT NULL DEFAULT '',
    "terminal_run" TEXT NOT NULL DEFAULT '',
    "terminal_seen" INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS agent_requests (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "task" TEXT NOT NULL,
    "target" TEXT NOT NULL DEFAULT '',
    "request_text" TEXT NOT NULL,
    "model_json" TEXT NOT NULL DEFAULT '',
    "project_id" TEXT NOT NULL DEFAULT '',
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "thread_id" TEXT NOT NULL DEFAULT '',
    "link" TEXT NOT NULL DEFAULT '',
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS agent_messages (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "agent_id" TEXT NOT NULL,
    "kind" TEXT NOT NULL DEFAULT 'message',
    "text" TEXT NOT NULL,
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS agent_activity (
    id BLOB PRIMARY KEY NOT NULL,
    "agent_id" TEXT NOT NULL,
    "status" TEXT NOT NULL DEFAULT '',
    "items_json" TEXT NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS machines (
    id BLOB PRIMARY KEY NOT NULL,
    "name" TEXT NOT NULL,
    "status_json" TEXT NOT NULL DEFAULT '{}',
    "metrics_json" TEXT NOT NULL DEFAULT '',
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS projects (
    id BLOB PRIMARY KEY NOT NULL,
    "project_id" TEXT NOT NULL,
    "name" TEXT NOT NULL,
    "icon_json" TEXT NOT NULL DEFAULT '',
    "machines_json" TEXT NOT NULL DEFAULT '[]',
    "repository" INTEGER NOT NULL DEFAULT false,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS settings (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "value" TEXT NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS android_releases (
    id BLOB PRIMARY KEY NOT NULL,
    "package" TEXT NOT NULL,
    "version_code" INTEGER NOT NULL,
    "version_name" TEXT NOT NULL,
    "sha256" TEXT NOT NULL,
    "size" INTEGER NOT NULL,
    "uploaded_at" INTEGER NOT NULL,
    "uploaded_by" TEXT NOT NULL,
    "stored_on" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS assistant_conversations (
    id BLOB PRIMARY KEY NOT NULL,
    "conversation_id" TEXT NOT NULL,
    "device" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "revision" INTEGER NOT NULL DEFAULT 0,
    "entry_count" INTEGER NOT NULL DEFAULT 0,
    "history_from" INTEGER NOT NULL DEFAULT 0,
    "history_to" INTEGER NOT NULL DEFAULT 0,
    "save_id" TEXT NOT NULL DEFAULT '',
    "deleted" INTEGER NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS assistant_entries (
    id BLOB PRIMARY KEY NOT NULL,
    "conversation_id" TEXT NOT NULL,
    "position" INTEGER NOT NULL,
    "revision" INTEGER NOT NULL,
    "entry_id" TEXT NOT NULL,
    "body" TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS assistant_history (
    id BLOB PRIMARY KEY NOT NULL,
    "conversation_id" TEXT NOT NULL,
    "seq" INTEGER NOT NULL,
    "revision" INTEGER NOT NULL,
    "body" TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS call_requests (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "number" TEXT NOT NULL,
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "done_at" INTEGER,
    "error" TEXT
);

CREATE TABLE IF NOT EXISTS presence (
    id BLOB PRIMARY KEY NOT NULL,
    "device" TEXT NOT NULL,
    "present" INTEGER NOT NULL DEFAULT false,
    "reason" TEXT NOT NULL DEFAULT '',
    "last_input_at" INTEGER NOT NULL DEFAULT 0,
    "changed_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS thread_finishes (
    id BLOB PRIMARY KEY NOT NULL,
    "thread_id" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL DEFAULT '',
    "client" TEXT NOT NULL DEFAULT '',
    "via" TEXT NOT NULL DEFAULT '',
    "title" TEXT NOT NULL DEFAULT '',
    "run_id" TEXT NOT NULL DEFAULT '',
    "state" TEXT NOT NULL,
    "status" TEXT NOT NULL DEFAULT '',
    "body" TEXT NOT NULL DEFAULT '',
    "finished_at" INTEGER NOT NULL DEFAULT 0,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS publications (
    id BLOB PRIMARY KEY NOT NULL,
    "publication_id" TEXT NOT NULL,
    "machine" TEXT NOT NULL,
    "name" TEXT NOT NULL,
    "code" TEXT NOT NULL,
    "address" TEXT NOT NULL,
    "port" INTEGER NOT NULL,
    "target" TEXT NOT NULL DEFAULT '',
    "title" TEXT NOT NULL DEFAULT '',
    "keep_host" INTEGER NOT NULL DEFAULT false,
    "created_at" INTEGER NOT NULL,
    "renewed_at" INTEGER NOT NULL,
    "expires_at" INTEGER NOT NULL,
    "deadline" INTEGER NOT NULL DEFAULT 0,
    "verified_at" INTEGER NOT NULL DEFAULT 0,
    "ended_at" INTEGER NOT NULL DEFAULT 0,
    "end_reason" TEXT NOT NULL DEFAULT '',
    "ended_by" TEXT NOT NULL DEFAULT '',
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS subscriptions (
    id BLOB PRIMARY KEY NOT NULL,
    "subscription_id" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "description" TEXT NOT NULL DEFAULT '',
    "script" TEXT NOT NULL DEFAULT '',
    "schedule" TEXT NOT NULL DEFAULT '',
    "timezone" TEXT NOT NULL DEFAULT '',
    "urgency" TEXT NOT NULL DEFAULT 'normal',
    "enabled" INTEGER NOT NULL DEFAULT true,
    "created_by" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "run_requested_at" INTEGER NOT NULL DEFAULT 0,
    "deleted" INTEGER NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS subscription_state (
    id BLOB PRIMARY KEY NOT NULL,
    "subscription_id" TEXT NOT NULL,
    "state_json" TEXT NOT NULL DEFAULT '{}',
    "last_run_at" INTEGER NOT NULL DEFAULT 0,
    "last_status" TEXT NOT NULL DEFAULT '',
    "last_error" TEXT NOT NULL DEFAULT '',
    "last_log" TEXT NOT NULL DEFAULT '',
    "next_run_at" INTEGER NOT NULL DEFAULT 0,
    "schedule_key" TEXT NOT NULL DEFAULT '',
    "handled_run_request" INTEGER NOT NULL DEFAULT 0,
    "runs" INTEGER NOT NULL DEFAULT 0,
    "failures" INTEGER NOT NULL DEFAULT 0,
    "fired" INTEGER NOT NULL DEFAULT 0,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS subscription_events (
    id BLOB PRIMARY KEY NOT NULL,
    "event_id" TEXT NOT NULL,
    "subscription_id" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "body" TEXT NOT NULL DEFAULT '',
    "url" TEXT NOT NULL DEFAULT '',
    "urgency" TEXT NOT NULL DEFAULT 'normal',
    "source" TEXT NOT NULL DEFAULT '',
    "at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS subscription_tests (
    id BLOB PRIMARY KEY NOT NULL,
    "request_id" TEXT NOT NULL,
    "script" TEXT NOT NULL,
    "state_json" TEXT NOT NULL DEFAULT '{}',
    "requested_by" TEXT NOT NULL,
    "requested_at" INTEGER NOT NULL,
    "claimed_by" TEXT,
    "claimed_at" INTEGER,
    "done_at" INTEGER,
    "result_json" TEXT NOT NULL DEFAULT '',
    "error" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS subscription_options (
    id BLOB PRIMARY KEY NOT NULL,
    "subscription_id" TEXT NOT NULL,
    "config_json" TEXT NOT NULL DEFAULT '{}',
    "access_json" TEXT NOT NULL DEFAULT '[]',
    "allowed_json" TEXT NOT NULL DEFAULT '[]',
    "allowed_for" TEXT NOT NULL DEFAULT '',
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS subscription_actions (
    id BLOB PRIMARY KEY NOT NULL,
    "action_id" TEXT NOT NULL,
    "subscription_id" TEXT NOT NULL,
    "action_key" TEXT NOT NULL,
    "kind" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "detail" TEXT NOT NULL DEFAULT '',
    "tool" TEXT NOT NULL DEFAULT '',
    "arguments_json" TEXT NOT NULL DEFAULT '{}',
    "run_at" INTEGER NOT NULL DEFAULT 0,
    "expires_at" INTEGER NOT NULL DEFAULT 0,
    "revision" TEXT NOT NULL DEFAULT '',
    "state" TEXT NOT NULL,
    "approved_by" TEXT NOT NULL DEFAULT '',
    "claimed_by" TEXT NOT NULL DEFAULT '',
    "result_json" TEXT NOT NULL DEFAULT 'null',
    "error" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "seen_at" INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS memories (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "content" TEXT NOT NULL DEFAULT '',
    "tags" TEXT NOT NULL DEFAULT '[]',
    "verified_at" INTEGER NOT NULL DEFAULT 0,
    "updated_at" INTEGER NOT NULL,
    "source_agent" TEXT NOT NULL DEFAULT '',
    "version" INTEGER NOT NULL,
    "deleted" INTEGER NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS saved_tools (
    id BLOB PRIMARY KEY NOT NULL,
    "name" TEXT NOT NULL,
    "version" INTEGER NOT NULL,
    "description" TEXT NOT NULL DEFAULT '',
    "tags" TEXT NOT NULL DEFAULT '[]',
    "signature" TEXT NOT NULL,
    "scopes" TEXT NOT NULL DEFAULT '[]',
    "source" TEXT NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "updated_by" TEXT NOT NULL DEFAULT '',
    "deleted" INTEGER NOT NULL DEFAULT false
);

CREATE TABLE IF NOT EXISTS saved_tool_revisions (
    id BLOB PRIMARY KEY NOT NULL,
    "name" TEXT NOT NULL,
    "version" INTEGER NOT NULL,
    "description" TEXT NOT NULL DEFAULT '',
    "tags" TEXT NOT NULL DEFAULT '[]',
    "signature" TEXT NOT NULL,
    "scopes" TEXT NOT NULL DEFAULT '[]',
    "source" TEXT NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "updated_by" TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS automations (
    id BLOB PRIMARY KEY NOT NULL,
    "automation_id" TEXT NOT NULL,
    "name" TEXT NOT NULL,
    "description" TEXT NOT NULL DEFAULT '',
    "source" TEXT NOT NULL DEFAULT '',
    "trigger_kind" TEXT NOT NULL DEFAULT 'daemon',
    "interval_secs" INTEGER NOT NULL DEFAULT 0,
    "micro_app_json" TEXT NOT NULL DEFAULT '',
    "enabled" INTEGER NOT NULL DEFAULT true,
    "host" TEXT NOT NULL DEFAULT '',
    "status" TEXT NOT NULL DEFAULT 'stopped',
    "last_error" TEXT NOT NULL DEFAULT '',
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS spaces (
    id BLOB PRIMARY KEY NOT NULL,
    "space_id" TEXT NOT NULL,
    "name" TEXT NOT NULL,
    "repo_url" TEXT NOT NULL DEFAULT '',
    "branch" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL,
    "work_path" TEXT NOT NULL,
    "status" TEXT NOT NULL,
    "flake_ref" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS micro_apps (
    id BLOB PRIMARY KEY NOT NULL,
    "name" TEXT NOT NULL,
    "machine" TEXT NOT NULL,
    "config" TEXT NOT NULL,
    "revision" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS micro_app_spaces (
    id BLOB PRIMARY KEY NOT NULL,
    "machine" TEXT NOT NULL,
    "space_id" TEXT NOT NULL,
    "revision" INTEGER NOT NULL,
    "suspended" INTEGER NOT NULL,
    "wake_requested" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS running_threads (
    id BLOB PRIMARY KEY NOT NULL,
    "thread_id" TEXT NOT NULL,
    "environment_id" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL DEFAULT '',
    "client" TEXT NOT NULL DEFAULT '',
    "via" TEXT NOT NULL DEFAULT '',
    "project_id" TEXT NOT NULL DEFAULT '',
    "project_name" TEXT NOT NULL DEFAULT '',
    "project_icon" TEXT NOT NULL DEFAULT '',
    "title" TEXT NOT NULL DEFAULT '',
    "status" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL DEFAULT 0,
    "updated_at" INTEGER NOT NULL DEFAULT 0,
    "seen_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS project_icons (
    id BLOB PRIMARY KEY NOT NULL,
    "project_id" TEXT NOT NULL,
    "revision" TEXT NOT NULL DEFAULT '',
    "mime" TEXT NOT NULL DEFAULT '',
    "data" TEXT NOT NULL DEFAULT '',
    "checked_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS space_threads (
    id BLOB PRIMARY KEY NOT NULL,
    "thread_id" TEXT NOT NULL,
    "space_id" TEXT NOT NULL,
    "host" TEXT NOT NULL DEFAULT '',
    "environment_id" TEXT NOT NULL DEFAULT '',
    "title" TEXT NOT NULL DEFAULT '',
    "attached_by" TEXT NOT NULL DEFAULT '',
    "attached_at" INTEGER NOT NULL,
    "detached" INTEGER NOT NULL DEFAULT false,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS agent_status (
    id BLOB PRIMARY KEY NOT NULL,
    "thread_id" TEXT NOT NULL,
    "machine" TEXT NOT NULL DEFAULT '',
    "surface_json" TEXT NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS live_watches (
    id BLOB PRIMARY KEY NOT NULL,
    "watch_id" TEXT NOT NULL,
    "device" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "host" TEXT NOT NULL DEFAULT '',
    "client" TEXT NOT NULL DEFAULT '',
    "via" TEXT NOT NULL DEFAULT '',
    "condition" TEXT NOT NULL,
    "announce" INTEGER NOT NULL DEFAULT false,
    "mode" TEXT NOT NULL DEFAULT 'auto',
    "state" TEXT NOT NULL,
    "detail" TEXT NOT NULL DEFAULT '',
    "delivery" TEXT NOT NULL DEFAULT '',
    "run_id" TEXT NOT NULL DEFAULT '',
    "attempts" INTEGER NOT NULL DEFAULT 0,
    "report_count" INTEGER NOT NULL DEFAULT 0,
    "first_settled_at" INTEGER NOT NULL DEFAULT 0,
    "settle_run" TEXT NOT NULL DEFAULT '',
    "settle_due_at" INTEGER NOT NULL DEFAULT 0,
    "settle_reconstructed" INTEGER NOT NULL DEFAULT false,
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "expires_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS live_inbox (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "device" TEXT NOT NULL,
    "watch_id" TEXT NOT NULL,
    "thread_id" TEXT NOT NULL,
    "title" TEXT NOT NULL DEFAULT '',
    "kind" TEXT NOT NULL,
    "summary" TEXT NOT NULL DEFAULT '',
    "announce" INTEGER NOT NULL DEFAULT false,
    "source" TEXT NOT NULL DEFAULT '',
    "report_key" TEXT NOT NULL DEFAULT '',
    "version" INTEGER NOT NULL DEFAULT 1,
    "reconstructed" INTEGER NOT NULL DEFAULT false,
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS live_inbox_acks (
    id BLOB PRIMARY KEY NOT NULL,
    "key" TEXT NOT NULL,
    "device" TEXT NOT NULL,
    "version" INTEGER NOT NULL,
    "at" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS outbound_messages (
    id BLOB PRIMARY KEY NOT NULL,
    "message_id" TEXT NOT NULL,
    "machine" TEXT NOT NULL DEFAULT '',
    "thread_id" TEXT NOT NULL DEFAULT '',
    "thread_title" TEXT NOT NULL DEFAULT '',
    "environment_id" TEXT NOT NULL DEFAULT '',
    "network" TEXT NOT NULL,
    "recipient" TEXT NOT NULL,
    "text" TEXT NOT NULL,
    "state" TEXT NOT NULL,
    "approval_id" TEXT NOT NULL DEFAULT '',
    "room_id" TEXT NOT NULL DEFAULT '',
    "room_name" TEXT NOT NULL DEFAULT '',
    "account" TEXT NOT NULL DEFAULT '',
    "resolved_by" TEXT NOT NULL DEFAULT '',
    "decided_by" TEXT NOT NULL DEFAULT '',
    "delivered_by" TEXT NOT NULL DEFAULT '',
    "claimed_at" INTEGER NOT NULL DEFAULT 0,
    "txn_id" TEXT NOT NULL DEFAULT '',
    "event_id" TEXT NOT NULL DEFAULT '',
    "error" TEXT NOT NULL DEFAULT '',
    "created_at" INTEGER NOT NULL,
    "updated_at" INTEGER NOT NULL,
    "expires_at" INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS recordings (
    id BLOB PRIMARY KEY NOT NULL,
    "recording_id" TEXT NOT NULL,
    "kind" TEXT NOT NULL,
    "device" TEXT NOT NULL,
    "conversation_id" TEXT NOT NULL DEFAULT '',
    "started_ms" INTEGER NOT NULL,
    "duration_ms" INTEGER NOT NULL,
    "object" TEXT NOT NULL,
    "bytes" INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS local_metadata (key TEXT PRIMARY KEY, value TEXT NOT NULL);

INSERT OR IGNORE INTO local_metadata VALUES ('instance',lower(hex(randomblob(32))));

CREATE INDEX IF NOT EXISTS settings_key ON settings(key);

CREATE INDEX IF NOT EXISTS agents_thread ON agents(thread_id);

CREATE INDEX IF NOT EXISTS actions_request ON alert_actions(request_id);

CREATE INDEX IF NOT EXISTS alerts_key ON alerts(key);

CREATE INDEX IF NOT EXISTS alerts_fingerprint ON alerts(fingerprint);
