//! The prism worker as a library: the binary (`main.rs`) serves Prism, and
//! the apps' replica (`rocky-prism-ffi`) runs the same request handling with
//! a device's own T3 sessions when the workers are unreachable (`direct`).

pub mod activate;
pub mod admin;
mod agent_attachments;
pub mod agent_status;
pub mod agents;
pub mod android;
pub mod android_settings;
pub mod approvals;
mod assistant_routes;
pub mod auth;
mod authorize;
pub mod automations;
mod ci_watch;
pub mod config;
pub mod contacts;
mod credential_proxy;
pub mod direct;
mod fork_kit;
pub mod health;
pub mod host;
pub mod host_api;
pub mod host_load;
pub mod http;
pub mod launches;
pub mod leader;
pub mod lease;
pub mod machines;
pub mod magic;
pub mod mail_api;
pub mod memories;
pub mod mesh;
pub mod metrics;
pub mod micro_apps;
mod net;
pub mod pairing;
pub mod placement_log;
pub mod placement_stream;
pub mod provision;
pub mod publications;
pub mod push;
pub mod questions;
pub mod quickme;
pub mod rocky_route;
pub mod rocky_status;
pub mod run_records;
pub mod spaces;
#[cfg(feature = "scripts")]
pub mod subscriptions;
pub mod t3;
pub mod telemetry;
#[cfg(test)]
mod testutil;
pub mod thread_reporting;
pub mod threads;
pub mod usage;
pub mod workloads;
