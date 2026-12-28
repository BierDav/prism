use crate::types::PrismError;
use rocky_sdk::{Affinity, Column, Schema, Table};

/// The schema's version. Version 2 added the assistant's tables; version 3
/// added `call_requests` for placing outgoing phone calls from a Mac; version
/// 4 added `presence` and `thread_finishes` for the phone's notifications of
/// finished T3 threads while the owner is away from their Macs; version 5
/// added `publications`, the services machines publish for a while; version
/// 6 added the subscriptions' tables (`subscriptions`, `subscription_state`,
/// `subscription_events`, `subscription_tests`); version 7 added `memories`,
/// the agents' shared memory (rocky-prism/src/memories.rs). Version 8 added
/// `saved_tools` and `saved_tool_revisions`. Version 9 added `automations`.
/// Version 10 added `spaces` for isolated worktrees. Version 11 added
/// `micro_apps` and `micro_app_spaces` for registrations and wake requests.
/// Version 12 added `running_threads`, the top-level T3 threads running on
/// every host, and `project_icons`, their projects' favicons
/// (rocky-prism/src/running_threads.rs). Version 13 adds `space_threads`,
/// which T3 thread belongs to which Space. Version 14 adds `agent_status`
/// (what T3 threads publish through Prism MCP, rocky-prism/src/agent_status.rs)
/// and `outbound_messages`. `publications` (`prism publish`),
/// `micro_apps`/`micro_app_spaces`, `automations`, and `outbound_messages` are
/// retired: nothing reads or writes them, and they stay defined only so live
/// replicas still open. All are additive changes, which the first issuer
/// opening with them publishes as a `continue` seal and every other replica
/// follows (docs/worker.md, "Schema changes"). Version 15 adds Live's watch
/// tables, `live_watches`, `live_inbox` and `live_inbox_acks`
/// (rocky-prism/src/live.rs, docs/live-watches.md). Version 16 adds
/// `subscription_options` and `subscription_actions`: what a subscription is
/// configured with, may do without asking, and proposes
/// (rocky-prism/src/subscription_actions.rs, docs/automations.md). Version 17
/// adds `recordings`: where the audio of each dictation and Live conversation is
/// (rocky-prism/src/recordings.rs, docs/recordings.md).
pub const SCHEMA_VERSION: u32 = 17;

pub fn prism_schema() -> Result<Schema, PrismError> {
    Schema::builder("prism", SCHEMA_VERSION)
        // `profiles` through `samples`: the former placement tables. T3 owns
        // placement now (docs/placement.md); nothing reads or writes them,
        // and a later schema drops them. Kept so live replicas still open.
        .table(
            Table::replayed("profiles")
                .column(Column::new("slug", Affinity::Text).required())
                .column(Column::new("label", Affinity::Text).required())
                .column(Column::new("position", Affinity::Integer).required()),
        )
        .table(
            Table::replayed("profile_entries")
                .column(Column::new("profile", Affinity::Text).required())
                .column(Column::new("position", Affinity::Integer).required())
                .column(Column::new("instance_id", Affinity::Text).required())
                .column(Column::new("model", Affinity::Text).required())
                .column(
                    Column::new("reasoning", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("enabled", Affinity::Integer)
                        .required()
                        .default(true),
                )
                .column(Column::new("session_share_of_weekly", Affinity::Real)),
        )
        .table(
            Table::replayed("actions")
                .column(Column::new("action", Affinity::Text).required())
                .column(Column::new("profile", Affinity::Text).required()),
        )
        .table(
            Table::replayed("policy")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("value", Affinity::Text).required()),
        )
        .table(
            Table::replayed("hosts")
                .column(Column::new("name", Affinity::Text).required())
                .column(Column::new("seen_at", Affinity::Integer).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("models_json", Affinity::Text).required()),
        )
        .table(
            Table::replayed("threads")
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("profile", Affinity::Text).required())
                .column(Column::new("selection_json", Affinity::Text).required())
                .column(Column::new("model", Affinity::Text).required())
                .column(
                    Column::new("running", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(Column::new("updated_at", Affinity::Integer).required())
                // The `hosts` row id (hex) of the report this thread came in.
                .column(Column::new("report", Affinity::Text).required().default("")),
        )
        .table(
            Table::replayed("instructions")
                .column(Column::new("instruction_id", Affinity::Text).required())
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("kind", Affinity::Text).required())
                .column(Column::new("from_selection_json", Affinity::Text).required())
                .column(Column::new("selection_json", Affinity::Text).required())
                .column(Column::new("reason", Affinity::Text).required())
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("done_at", Affinity::Integer)),
        )
        .table(
            // One row per acknowledgement, keyed by the move's `instruction_id`.
            // Written even when the move row has not replicated here yet.
            Table::replayed("move_acks")
                .column(Column::new("instruction_id", Affinity::Text).required())
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("at", Affinity::Integer).required()),
        )
        .table(
            Table::replayed("samples")
                .column(Column::new("account", Affinity::Text).required())
                .column(Column::new("at", Affinity::Integer).required())
                .column(Column::new("used", Affinity::Real).required())
                .column(Column::new("running", Affinity::Integer).required()),
        )
        .table(
            // One row per alert episode (`key` = fingerprint and episode). Any
            // worker that receives the webhook may insert it, so reads keep the
            // row with the smallest Rocky id per key; updates name the key.
            Table::replayed("alerts")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("fingerprint", Affinity::Text).required())
                .column(Column::new("episode", Affinity::Text).required())
                .column(Column::new("payload", Affinity::Text).required())
                .column(Column::new("name", Affinity::Text).required().default(""))
                .column(
                    Column::new("check_name", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("severity", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("machine", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("summary", Affinity::Text)
                        .required()
                        .default(""),
                )
                // open, resolved or gone (no longer in Alertmanager); dismissed
                // on episodes from before alerts could only end by themselves.
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("received_at", Affinity::Integer).required())
                .column(Column::new("resolved_at", Affinity::Integer))
                .column(
                    Column::new("missing_since", Affinity::Integer)
                        .required()
                        .default(0),
                ),
        )
        .table(
            // The owner's `#42` per episode, given by the leader. A number two
            // keys were given in a leader handover belongs to the earlier row.
            Table::replayed("alert_numbers")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("number", Affinity::Integer).required())
                .column(Column::new("at", Affinity::Integer).required()),
        )
        .table(
            // fix (older apps also wrote dismiss and resolve, which now end with
            // an error): a device writes the request, the leader
            // claims it, runs it and marks it done.
            Table::replayed("alert_actions")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("alert", Affinity::Text).required())
                .column(Column::new("kind", Affinity::Text).required())
                .column(
                    Column::new("instruction", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(
                    Column::new("thread_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("link", Affinity::Text).required().default(""))
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // The ntfy wake-ups the leader posted, by notification key.
            Table::replayed("pushes")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("at", Affinity::Integer).required()),
        )
        .table(
            // Paired MCP sessions with a machine's T3 (`prism pair`).
            Table::replayed("t3_sessions")
                .column(Column::new("machine", Affinity::Text).required())
                .column(Column::new("origin", Affinity::Text).required())
                .column(Column::new("token", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("label", Affinity::Text).required().default(""))
                .column(Column::new("access", Affinity::Text).required().default(""))
                .column(Column::new("paired_at", Affinity::Integer).required())
                .column(
                    Column::new("expires_at", Affinity::Integer)
                        .required()
                        .default(0),
                ),
        )
        .table(
            // T3 client API sessions (`PUT /v1/t3/client-session`).
            Table::replayed("t3_client_sessions")
                .column(Column::new("machine", Affinity::Text).required())
                .column(Column::new("origin", Affinity::Text).required())
                .column(Column::new("token", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("expires_at", Affinity::Integer).required()),
        )
        .table(
            // Unused since Prism answers no T3 approvals; older versions still write it.
            Table::replayed("approvals")
                .column(Column::new("approval_id", Affinity::Text).required())
                .column(Column::new("machine", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("payload", Affinity::Text).required())
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Unused, as `approvals`.
            Table::replayed("approval_answers")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("approval_id", Affinity::Text).required())
                .column(Column::new("message", Affinity::Text).required())
                .column(
                    Column::new("signature", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // Pending/answered/closed T3 user questions across all reachable T3s.
            Table::replayed("questions")
                .column(Column::new("question_id", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("client", Affinity::Text).required())
                .column(Column::new("via", Affinity::Text).required().default(""))
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("payload", Affinity::Text).required())
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Owner's answer to a pending question, claimed and sent by the leader.
            Table::replayed("question_answers")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("question_id", Affinity::Text).required())
                .column(Column::new("answers_json", Affinity::Text).required())
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // Prism's own agents (started from alerts or agent_requests).
            Table::replayed("agents")
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("kind", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(
                    Column::new("alert_id", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("target", Affinity::Text).required())
                .column(Column::new("client", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("link", Affinity::Text).required().default(""))
                .column(
                    Column::new("request_text", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("state", Affinity::Text).required())
                .column(
                    Column::new("run_status", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("question_pending", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(
                    Column::new("last_message", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("requested_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("next_check", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("reported_run", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("terminal_run", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("terminal_seen", Affinity::Integer)
                        .required()
                        .default(0),
                ),
        )
        .table(
            // Device request to start a new agent, claimed and launched by the leader.
            Table::replayed("agent_requests")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("task", Affinity::Text).required())
                .column(Column::new("target", Affinity::Text).required().default(""))
                .column(Column::new("request_text", Affinity::Text).required())
                .column(
                    Column::new("model_json", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("project_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(
                    Column::new("thread_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("link", Affinity::Text).required().default(""))
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // Device request to send a follow-up message to an agent, or to stop it.
            // `kind` is `message` (send `text`) or `stop` (interrupt the run).
            Table::replayed("agent_messages")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("agent_id", Affinity::Text).required())
                .column(
                    Column::new("kind", Affinity::Text)
                        .required()
                        .default("message"),
                )
                .column(Column::new("text", Affinity::Text).required())
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // Latest activity items of an agent, refreshed by the leader.
            Table::replayed("agent_activity")
                .column(Column::new("agent_id", Affinity::Text).required())
                .column(Column::new("status", Affinity::Text).required().default(""))
                .column(Column::new("items_json", Affinity::Text).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Machine reachability and host metrics, refreshed by the leader.
            Table::replayed("machines")
                .column(Column::new("name", Affinity::Text).required())
                .column(
                    Column::new("status_json", Affinity::Text)
                        .required()
                        .default("{}"),
                )
                .column(
                    Column::new("metrics_json", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Project catalog across reachable T3s, refreshed by the leader.
            Table::replayed("projects")
                .column(Column::new("project_id", Affinity::Text).required())
                .column(Column::new("name", Affinity::Text).required())
                .column(
                    Column::new("icon_json", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("machines_json", Affinity::Text)
                        .required()
                        .default("[]"),
                )
                .column(
                    Column::new("repository", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Android/Mac settings and model/reasoning defaults.
            Table::replayed("settings")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("value", Affinity::Text).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Published Android APK release metadata per package.
            Table::replayed("android_releases")
                .column(Column::new("package", Affinity::Text).required())
                .column(Column::new("version_code", Affinity::Integer).required())
                .column(Column::new("version_name", Affinity::Text).required())
                .column(Column::new("sha256", Affinity::Text).required())
                .column(Column::new("size", Affinity::Integer).required())
                .column(Column::new("uploaded_at", Affinity::Integer).required())
                .column(Column::new("uploaded_by", Affinity::Text).required())
                .column(
                    Column::new("stored_on", Affinity::Text)
                        .required()
                        .default(""),
                ),
        )
        .table(
            // The phone assistant's conversations (rocky-prism/src/assistant.rs):
            // one row per conversation, naming its committed revision, how
            // many entries it has and which messages (`history_from` up to
            // `history_to`); `deleted` makes it a tombstone that refuses saves.
            Table::replayed("assistant_conversations")
                .column(Column::new("conversation_id", Affinity::Text).required())
                .column(Column::new("device", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("revision", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("entry_count", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("history_from", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("history_to", Affinity::Integer)
                        .required()
                        .default(0),
                )
                // The app's ID of the save that committed `revision`: its retry
                // is answered as the first time.
                .column(
                    Column::new("save_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("deleted", Affinity::Integer)
                        .required()
                        .default(false),
                ),
        )
        .table(
            // What a conversation shows, one row per transcript entry (the
            // owner's words, an answer, a tool's line or card) as the app's
            // JSON, by `position`, written under `revision`. Never image or
            // file bytes.
            Table::replayed("assistant_entries")
                .column(Column::new("conversation_id", Affinity::Text).required())
                .column(Column::new("position", Affinity::Integer).required())
                .column(Column::new("revision", Affinity::Integer).required())
                .column(Column::new("entry_id", Affinity::Text).required())
                .column(Column::new("body", Affinity::Text).required()),
        )
        .table(
            // The model's history that continues a conversation, one row per
            // message as the app's JSON, by `seq`, written under `revision`.
            Table::replayed("assistant_history")
                .column(Column::new("conversation_id", Affinity::Text).required())
                .column(Column::new("seq", Affinity::Integer).required())
                .column(Column::new("revision", Affinity::Integer).required())
                .column(Column::new("body", Affinity::Text).required()),
        )
        .table(
            // Outgoing phone call requests from a Mac (`tel://`, `callto://`,
            // `telprompt://`), picked up by the Android phone to place the call
            // and bridge audio back to the Mac.
            Table::replayed("call_requests")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("number", Affinity::Text).required())
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("done_at", Affinity::Integer))
                .column(Column::new("error", Affinity::Text)),
        )
        .table(
            // Whether the owner is at a Mac, one row per Mac, which only that
            // Mac writes (rocky-prism/src/presence.rs): on every change and
            // every `PRESENCE_HEARTBEAT_SECS` while present. `last_input_at`
            // is the Mac's last keyboard or mouse input; `reason` says why it
            // is or isn't present (`input`, `idle`, `lid`, `sleep`, `locked`,
            // `display`, `quit`).
            Table::replayed("presence")
                .column(Column::new("device", Affinity::Text).required())
                .column(
                    Column::new("present", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(Column::new("reason", Affinity::Text).required().default(""))
                .column(
                    Column::new("last_input_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("changed_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // The leader's view of every T3 thread it may notify the phone
            // about, one row per thread (worker/src/threads.rs): `active`
            // while it runs, `held` once its turn `run_id` ended while the
            // owner was at a Mac, then `sent`, `seen` (the owner was at a Mac
            // after it ended) or `skipped`.
            Table::replayed("thread_finishes")
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("host", Affinity::Text).required().default(""))
                .column(Column::new("client", Affinity::Text).required().default(""))
                .column(Column::new("via", Affinity::Text).required().default(""))
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("run_id", Affinity::Text).required().default(""))
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("status", Affinity::Text).required().default(""))
                .column(Column::new("body", Affinity::Text).required().default(""))
                .column(
                    Column::new("finished_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Retired with `prism publish` (T3's share replaces it): nothing
            // reads or writes it. Kept so live replicas still open; a later
            // schema version may drop it.
            Table::replayed("publications")
                .column(Column::new("publication_id", Affinity::Text).required())
                .column(Column::new("machine", Affinity::Text).required())
                .column(Column::new("name", Affinity::Text).required())
                .column(Column::new("code", Affinity::Text).required())
                .column(Column::new("address", Affinity::Text).required())
                .column(Column::new("port", Affinity::Integer).required())
                .column(Column::new("target", Affinity::Text).required().default(""))
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(
                    Column::new("keep_host", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("renewed_at", Affinity::Integer).required())
                .column(Column::new("expires_at", Affinity::Integer).required())
                .column(
                    Column::new("deadline", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("verified_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("ended_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("end_reason", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("ended_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // The owner's subscriptions (rocky-prism/src/subscriptions.rs): a
            // script the leader runs on `schedule` (cron, in `timezone`), one
            // row per subscription, which devices write (a save replaces it).
            // `deleted` makes it a tombstone; `run_requested_at` asks for a
            // run now.
            Table::replayed("subscriptions")
                .column(Column::new("subscription_id", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(
                    Column::new("description", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("script", Affinity::Text).required().default(""))
                .column(
                    Column::new("schedule", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("timezone", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("urgency", Affinity::Text)
                        .required()
                        .default("normal"),
                )
                .column(
                    Column::new("enabled", Affinity::Integer)
                        .required()
                        .default(true),
                )
                .column(
                    Column::new("created_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("run_requested_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("deleted", Affinity::Integer)
                        .required()
                        .default(false),
                ),
        )
        .table(
            // What the leader keeps of each subscription's runs, one row per
            // subscription, which only the leader writes: the script's state,
            // the last run's outcome and when it runs next. `schedule_key`
            // is the schedule `next_run_at` was computed for.
            Table::replayed("subscription_state")
                .column(Column::new("subscription_id", Affinity::Text).required())
                .column(
                    Column::new("state_json", Affinity::Text)
                        .required()
                        .default("{}"),
                )
                .column(
                    Column::new("last_run_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("last_status", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("last_error", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("last_log", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("next_run_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("schedule_key", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("handled_run_request", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("runs", Affinity::Integer).required().default(0))
                .column(
                    Column::new("failures", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("fired", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // The notifications subscriptions sent, written by the leader, and
            // those machines sent (`prism notify`, `source` the machine),
            // written by the worker that took them; pushed as
            // `subscription.fired` and kept a week.
            Table::replayed("subscription_events")
                .column(Column::new("event_id", Affinity::Text).required())
                .column(Column::new("subscription_id", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("body", Affinity::Text).required().default(""))
                .column(Column::new("url", Affinity::Text).required().default(""))
                .column(
                    Column::new("urgency", Affinity::Text)
                        .required()
                        .default("normal"),
                )
                .column(Column::new("source", Affinity::Text).required().default(""))
                .column(Column::new("at", Affinity::Integer).required()),
        )
        .table(
            // A device's dry run of a script, claimed and run by the leader;
            // `result_json` is what it did. Kept a day.
            Table::replayed("subscription_tests")
                .column(Column::new("request_id", Affinity::Text).required())
                .column(Column::new("script", Affinity::Text).required())
                .column(
                    Column::new("state_json", Affinity::Text)
                        .required()
                        .default("{}"),
                )
                .column(Column::new("requested_by", Affinity::Text).required())
                .column(Column::new("requested_at", Affinity::Integer).required())
                .column(Column::new("claimed_by", Affinity::Text))
                .column(Column::new("claimed_at", Affinity::Integer))
                .column(Column::new("done_at", Affinity::Integer))
                .column(
                    Column::new("result_json", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("error", Affinity::Text).required().default("")),
        )
        .table(
            // What the owner sets for a subscription, apart from its script:
            // its config, the access its author asks for and which of it
            // they allowed (`allowed_for`: a digest of script, config and
            // access). One row per subscription, written by devices and the
            // MCP server; only a device allows.
            Table::replayed("subscription_options")
                .column(Column::new("subscription_id", Affinity::Text).required())
                .column(
                    Column::new("config_json", Affinity::Text)
                        .required()
                        .default("{}"),
                )
                .column(
                    Column::new("access_json", Affinity::Text)
                        .required()
                        .default("[]"),
                )
                .column(
                    Column::new("allowed_json", Affinity::Text)
                        .required()
                        .default("[]"),
                )
                .column(
                    Column::new("allowed_for", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // The actions subscriptions propose and what became of them, one
            // row per subscription and key (`action_id` hashes both). A run
            // writes them, a device approves or dismisses, the leader
            // applies; each by an update guarded on the state it leaves.
            // Kept 60 days after the last run that proposed them.
            Table::replayed("subscription_actions")
                .column(Column::new("action_id", Affinity::Text).required())
                .column(Column::new("subscription_id", Affinity::Text).required())
                .column(Column::new("action_key", Affinity::Text).required())
                .column(Column::new("kind", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("detail", Affinity::Text).required().default(""))
                .column(Column::new("tool", Affinity::Text).required().default(""))
                .column(
                    Column::new("arguments_json", Affinity::Text)
                        .required()
                        .default("{}"),
                )
                .column(
                    Column::new("run_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("expires_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("revision", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("state", Affinity::Text).required())
                .column(
                    Column::new("approved_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("claimed_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("result_json", Affinity::Text)
                        .required()
                        .default("null"),
                )
                .column(Column::new("error", Affinity::Text).required().default(""))
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("seen_at", Affinity::Integer)
                        .required()
                        .default(0),
                ),
        )
        .table(
            // The owner's memory that every agent shares
            // (rocky-prism/src/memories.rs): one row per `key`, personal and
            // tied to no chat thread or harness session. Every write names
            // the `version` it read (verify first) and raises it by one;
            // `deleted` makes it a tombstone, so a deleted key's versions
            // keep counting up. `tags` is a JSON array of strings.
            Table::replayed("memories")
                .column(Column::new("key", Affinity::Text).required())
                .column(
                    Column::new("content", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("tags", Affinity::Text).required().default("[]"))
                .column(
                    Column::new("verified_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("source_agent", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("version", Affinity::Integer).required())
                .column(
                    Column::new("deleted", Affinity::Integer)
                        .required()
                        .default(false),
                ),
        )
        .table(
            // Legacy saved-tool heads. Keep both table definitions for
            // compatibility with existing v11 replicas.
            Table::replayed("saved_tools")
                .column(Column::new("name", Affinity::Text).required())
                .column(Column::new("version", Affinity::Integer).required())
                .column(
                    Column::new("description", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("tags", Affinity::Text).required().default("[]"))
                .column(Column::new("signature", Affinity::Text).required())
                .column(
                    Column::new("scopes", Affinity::Text)
                        .required()
                        .default("[]"),
                )
                .column(Column::new("source", Affinity::Text).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("updated_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("deleted", Affinity::Integer)
                        .required()
                        .default(false),
                ),
        )
        .table(
            // Legacy saved-tool revision history.
            Table::replayed("saved_tool_revisions")
                .column(Column::new("name", Affinity::Text).required())
                .column(Column::new("version", Affinity::Integer).required())
                .column(
                    Column::new("description", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("tags", Affinity::Text).required().default("[]"))
                .column(Column::new("signature", Affinity::Text).required())
                .column(
                    Column::new("scopes", Affinity::Text)
                        .required()
                        .default("[]"),
                )
                .column(Column::new("source", Affinity::Text).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("updated_by", Affinity::Text)
                        .required()
                        .default(""),
                ),
        )
        .table(
            // Retired with automations: nothing reads or writes it. Kept so
            // live replicas still open; a later schema version may drop it.
            Table::replayed("automations")
                .column(Column::new("automation_id", Affinity::Text).required())
                .column(Column::new("name", Affinity::Text).required())
                .column(
                    Column::new("description", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("source", Affinity::Text).required().default(""))
                .column(
                    Column::new("trigger_kind", Affinity::Text)
                        .required()
                        .default("daemon"),
                )
                .column(
                    Column::new("interval_secs", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("micro_app_json", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("enabled", Affinity::Integer)
                        .required()
                        .default(true),
                )
                .column(Column::new("host", Affinity::Text).required().default(""))
                .column(
                    Column::new("status", Affinity::Text)
                        .required()
                        .default("stopped"),
                )
                .column(
                    Column::new("last_error", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // Isolated agent & build workspaces (rocky-prism/src/spaces.rs):
            // one row per Space, keyed by `id`, with a worktree at `/work/<space>`
            // and an optional pinned Nix devshell (`flake_ref`).
            Table::replayed("spaces")
                .column(Column::new("space_id", Affinity::Text).required())
                .column(Column::new("name", Affinity::Text).required())
                .column(
                    Column::new("repo_url", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("branch", Affinity::Text).required().default(""))
                .column(Column::new("host", Affinity::Text).required())
                .column(Column::new("work_path", Affinity::Text).required())
                .column(Column::new("status", Affinity::Text).required())
                .column(
                    Column::new("flake_ref", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        // `micro_apps` and `micro_app_spaces`: retired with micro-apps;
        // nothing reads or writes them. Kept so live replicas still open.
        .table(
            Table::replayed("micro_apps")
                .column(Column::new("name", Affinity::Text).required())
                .column(Column::new("machine", Affinity::Text).required())
                // A whole registration or an empty tombstone.
                .column(Column::new("config", Affinity::Text).required())
                .column(Column::new("revision", Affinity::Integer).required()),
        )
        .table(
            Table::replayed("micro_app_spaces")
                .column(Column::new("machine", Affinity::Text).required())
                .column(Column::new("space_id", Affinity::Text).required())
                .column(Column::new("revision", Affinity::Integer).required())
                .column(Column::new("suspended", Affinity::Integer).required())
                .column(Column::new("wake_requested", Affinity::Integer).required()),
        )
        .table(
            // The top-level T3 threads running on every host, for the phone's
            // assistant overlay (rocky-prism/src/running_threads.rs): one row per
            // thread, written by the scans (worker/src/threads.rs) when what
            // the apps show changes or every few minutes to confirm it.
            Table::replayed("running_threads")
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("host", Affinity::Text).required().default(""))
                .column(Column::new("client", Affinity::Text).required().default(""))
                .column(Column::new("via", Affinity::Text).required().default(""))
                .column(
                    Column::new("project_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("project_name", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("project_icon", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("status", Affinity::Text).required().default(""))
                .column(
                    Column::new("created_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(
                    Column::new("updated_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("seen_at", Affinity::Integer).required()),
        )
        .table(
            // The favicon T3 shows for a project without a chosen icon, one
            // row per Prism project ID, base64 in `data` (empty: none, or too
            // large to keep), refreshed by the same scans.
            Table::replayed("project_icons")
                .column(Column::new("project_id", Affinity::Text).required())
                .column(
                    Column::new("revision", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("mime", Affinity::Text).required().default(""))
                .column(Column::new("data", Affinity::Text).required().default(""))
                .column(Column::new("checked_at", Affinity::Integer).required()),
        )
        .table(
            // Which T3 thread belongs to which Space (rocky-prism/src/space_threads.rs):
            // one row per thread, replaced on every attach, move or detach
            // (`detached` makes it a tombstone); reads keep the newest
            // `updated_at`.
            Table::replayed("space_threads")
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("space_id", Affinity::Text).required())
                .column(Column::new("host", Affinity::Text).required().default(""))
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(
                    Column::new("attached_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("attached_at", Affinity::Integer).required())
                .column(
                    Column::new("detached", Affinity::Integer)
                        .required()
                        .default(false),
                )
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // A T3 thread's own status, an A2UI surface it publishes with
            // Prism MCP (rocky-prism/src/agent_status.rs): one row per thread,
            // replaced on every change.
            Table::replayed("agent_status")
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(
                    Column::new("machine", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("surface_json", Affinity::Text).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // A Live watch (rocky-prism/src/live.rs): what the owner asked a
            // T3 thread to report on. The phone's request writes it before
            // anything reaches T3; its state changes only by guarded updates.
            Table::replayed("live_watches")
                .column(Column::new("watch_id", Affinity::Text).required())
                .column(Column::new("device", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("host", Affinity::Text).required().default(""))
                .column(Column::new("client", Affinity::Text).required().default(""))
                .column(Column::new("via", Affinity::Text).required().default(""))
                .column(Column::new("condition", Affinity::Text).required())
                .column(Column::new("announce", Affinity::Integer).required().default(false))
                .column(Column::new("mode", Affinity::Text).required().default("auto"))
                .column(Column::new("state", Affinity::Text).required())
                .column(Column::new("detail", Affinity::Text).required().default(""))
                .column(Column::new("delivery", Affinity::Text).required().default(""))
                .column(Column::new("run_id", Affinity::Text).required().default(""))
                .column(Column::new("attempts", Affinity::Integer).required().default(0))
                .column(Column::new("report_count", Affinity::Integer).required().default(0))
                .column(Column::new("first_settled_at", Affinity::Integer).required().default(0))
                .column(Column::new("settle_run", Affinity::Text).required().default(""))
                .column(Column::new("settle_due_at", Affinity::Integer).required().default(0))
                .column(Column::new("settle_reconstructed", Affinity::Integer).required().default(false))
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(Column::new("expires_at", Affinity::Integer).required()),
        )
        .table(
            // What reached Live about its watches: thread reports and what
            // Prism observed (a settled turn, a question). One row per
            // `key`, coalesced in place with a new `version`.
            Table::replayed("live_inbox")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("device", Affinity::Text).required())
                .column(Column::new("watch_id", Affinity::Text).required())
                .column(Column::new("thread_id", Affinity::Text).required())
                .column(Column::new("title", Affinity::Text).required().default(""))
                .column(Column::new("kind", Affinity::Text).required())
                .column(Column::new("summary", Affinity::Text).required().default(""))
                .column(Column::new("announce", Affinity::Integer).required().default(false))
                .column(Column::new("source", Affinity::Text).required().default(""))
                .column(Column::new("report_key", Affinity::Text).required().default(""))
                .column(Column::new("version", Affinity::Integer).required().default(1))
                .column(Column::new("reconstructed", Affinity::Integer).required().default(false))
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required()),
        )
        .table(
            // The phone's acknowledgements of `live_inbox` rows: insert-only,
            // so an ack never races the row it acknowledges.
            Table::replayed("live_inbox_acks")
                .column(Column::new("key", Affinity::Text).required())
                .column(Column::new("device", Affinity::Text).required())
                .column(Column::new("version", Affinity::Integer).required())
                .column(Column::new("at", Affinity::Integer).required()),
        )
        .table(
            // Retired with `@prism/sdk` (CLIProxy's Matrix MCP replaces it):
            // nothing reads or writes it. Kept so live replicas still open; a
            // later schema version may drop it.
            Table::replayed("outbound_messages")
                .column(Column::new("message_id", Affinity::Text).required())
                .column(
                    Column::new("machine", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("thread_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("thread_title", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("environment_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("network", Affinity::Text).required())
                .column(Column::new("recipient", Affinity::Text).required())
                .column(Column::new("text", Affinity::Text).required())
                .column(Column::new("state", Affinity::Text).required())
                .column(
                    Column::new("approval_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("room_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("room_name", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("account", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("resolved_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("decided_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("delivered_by", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(
                    Column::new("claimed_at", Affinity::Integer)
                        .required()
                        .default(0),
                )
                .column(Column::new("txn_id", Affinity::Text).required().default(""))
                .column(
                    Column::new("event_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("error", Affinity::Text).required().default(""))
                .column(Column::new("created_at", Affinity::Integer).required())
                .column(Column::new("updated_at", Affinity::Integer).required())
                .column(
                    Column::new("expires_at", Affinity::Integer)
                        .required()
                        .default(0),
                ),
        )
        .table(
            // Where a recording's audio is (rocky-prism/src/recordings.rs):
            // insert-only, one row per `recording_id`. Small on purpose, since
            // the audio and what was said stay in the bucket.
            Table::replayed("recordings")
                .column(Column::new("recording_id", Affinity::Text).required())
                .column(Column::new("kind", Affinity::Text).required())
                .column(Column::new("device", Affinity::Text).required())
                .column(
                    Column::new("conversation_id", Affinity::Text)
                        .required()
                        .default(""),
                )
                .column(Column::new("started_ms", Affinity::Integer).required())
                .column(Column::new("duration_ms", Affinity::Integer).required())
                .column(Column::new("object", Affinity::Text).required())
                .column(Column::new("bytes", Affinity::Integer).required()),
        )
        .build()
        .map_err(|err| PrismError::Storage(err.to_string()))
}
