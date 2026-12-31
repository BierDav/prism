//! The prism worker as a library: the binary (`main.rs`) serves Prism, and
//! the apps' replica (`rocky-prism-ffi`) runs the same request handling with
//! a device's own T3 sessions when the workers are unreachable (`direct`).

// First: the modules below get its `eprintln!`.
#[macro_use]
pub mod log;

pub mod admin;
mod agent_attachments;
pub mod agent_status;
pub mod agents;
pub mod android;
pub mod android_settings;
mod assistant_routes;
pub mod auth;
mod authorize;
mod chats;
mod ci_watch;
mod clickhouse;
pub mod config;
mod credential_proxy;
pub mod device_api;
pub mod direct;
mod fork_kit;
pub mod health;
mod health_data;
pub mod host;
pub mod host_api;
pub mod host_load;
pub mod html_embeds;
pub mod http;
pub mod launches;
pub mod leader;
pub mod lease;
pub mod live_threads;
pub mod live_watch;
pub mod machines;
pub mod magic;
pub mod mcp;
pub mod memories;
pub mod mesh;
pub mod metrics;
mod net;
pub mod pairing;
pub mod provision;
pub mod push;
pub mod questions;
mod recordings;
pub mod rocky_route;
pub mod rocky_status;
pub mod run_records;
mod s3;
pub mod shizuku;
pub mod spaces;
#[cfg(feature = "scripts")]
pub mod subscriptions;
pub mod t3;
pub mod t3_rpc;
pub mod telemetry;
#[cfg(test)]
mod testutil;
mod thread_reach;
pub mod threads;
pub mod workloads;
