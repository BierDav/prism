pub mod agent_status;
pub mod alerts;
pub mod assistant;
pub mod client;
mod sqlite;
pub use client::{PrismClient, retry_unavailable};
pub use sqlite::TableEvents;
pub const SCHEMA_VERSION: u32 = 1;
pub fn is_valid_device_name(name: &str) -> bool {
    (1..=63).contains(&name.len())
        && !name.starts_with('-')
        && !name.ends_with('-')
        && name
            .bytes()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'-')
}

pub mod events;
pub mod hosts;
pub mod launches;
pub mod live;
pub mod memories;
pub mod phase3;
pub mod presence;
pub mod recordings;
pub mod running_threads;
pub mod space_threads;
pub mod spaces;
pub mod subscription_actions;
pub mod subscriptions;
pub mod types;

pub use agent_status::*;
pub use alerts::*;
pub use assistant::*;
pub use events::*;
pub use hosts::*;
pub use launches::*;
pub use live::*;
pub use memories::*;
pub use phase3::*;
pub use presence::*;
pub use recordings::*;
pub use running_threads::*;
pub use space_threads::*;
pub use spaces::*;
pub use subscription_actions::*;
pub use subscriptions::*;
pub use types::*;
