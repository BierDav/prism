//! The FFI surface from Rust: what the Kotlin bindings call, with the same
//! JSON bodies. shared/'s JVM check runs the same through JNA.

use rocky_prism_ffi::{ReplicaError, open_replica};

#[tokio::test]
async fn writes_read_back_and_survive_reopening() {
    let dir = tempfile::tempdir().expect("temp dir");
    let path = dir.path().join("prism").to_string_lossy().into_owned();

    let replica = open_replica(path.clone(), false).await.expect("open");
    let changes = replica
        .changes(Some(vec!["profiles".into()]))
        .await
        .expect("changes");
    replica
        .put_placement_profile(
            "night".into(),
            r#"{"label":"Night","entries":[{"instanceId":"claudeAgent","model":"claude-1/claude-opus-5-5","reasoning":"high","enabled":true}]}"#.into(),
        )
        .await
        .expect("put");
    let touched = tokio::time::timeout(std::time::Duration::from_secs(10), changes.next())
        .await
        .expect("a change within 10 s")
        .expect("next change");
    assert!(touched.iter().any(|t| t == "profiles"), "{touched:?}");

    let view: serde_json::Value =
        serde_json::from_str(&replica.placement(String::new()).await.expect("view")).expect("JSON");
    let night = view["profiles"]
        .as_array()
        .expect("profiles")
        .iter()
        .find(|p| p["id"] == "night")
        .expect("night profile");
    assert_eq!(night["label"], "Night");
    assert_eq!(night["entries"][0]["model"], "claude-1/claude-opus-5-5");

    assert!(matches!(
        replica
            .put_placement_profile("Bad Id".into(), r#"{"label":"x"}"#.into())
            .await,
        Err(ReplicaError::InvalidInput(_))
    ));
    assert!(matches!(
        replica.set_placement_policy("{".into()).await,
        Err(ReplicaError::Json(_))
    ));

    drop(changes);
    replica.shutdown().await.expect("shutdown");
    assert!(matches!(
        replica.placement(String::new()).await,
        Err(ReplicaError::Closed)
    ));

    let reopened = open_replica(path, false).await.expect("reopen");
    let view = reopened.placement(String::new()).await.expect("view");
    assert!(view.contains("\"night\""), "{view}");
    reopened.shutdown().await.expect("shutdown");
}

#[tokio::test]
async fn automations_and_micro_apps_round_trip() {
    let dir = tempfile::tempdir().expect("temp dir");
    let path = dir.path().join("prism").to_string_lossy().into_owned();

    // Seed an automation and a registered micro-app via rocky-prism directly.
    {
        let client = rocky_prism::PrismClient::open_or_create(path.clone(), None)
            .await
            .expect("open rocky-prism");
        client
            .upsert_automation(
                &rocky_prism::automations::UpsertAutomation {
                    id: "pr-digest".into(),
                    name: "PR Digest".into(),
                    description: "Hourly PR summary".into(),
                    source: "console.log('hi')".into(),
                    trigger_kind: rocky_prism::automations::TRIGGER_INTERVAL.into(),
                    interval_secs: 3600,
                    micro_app: Some(rocky_prism::automations::MicroAppCard {
                        title: "PR Digest".into(),
                        subtitle: "Hourly summary".into(),
                        url: "https://pr-digest.quickme.at".into(),
                        status: "running".into(),
                    }),
                    enabled: true,
                    host: "david-mb".into(),
                },
                1000,
            )
            .await
            .expect("upsert automation");
        client
            .register_micro_app(
                "david-mb",
                &rocky_prism::micro_apps::MicroAppConfig {
                    name: "dash".into(),
                    kind: rocky_prism::micro_apps::MicroAppKind::Http,
                    port: 8080,
                    command: None,
                    auth: rocky_prism::micro_apps::MicroAppAuth::Owner,
                    card: rocky_prism::micro_apps::MicroAppCard {
                        title: "Ops Dashboard".into(),
                        subtitle: "Cluster metrics".into(),
                        icon: "chart.bar".into(),
                    },
                    space_id: Some("ops".into()),
                    ephemeral: false,
                },
            )
            .await
            .expect("register micro-app");
        client.close().await.expect("close rocky-prism");
    }

    let replica = open_replica(path, false).await.expect("open ffi replica");

    let automations: serde_json::Value =
        serde_json::from_str(&replica.list_automations().await.expect("list automations"))
            .expect("automations json");
    let list = automations.as_array().expect("array");
    assert_eq!(list.len(), 1);
    assert_eq!(list[0]["id"], "pr-digest");
    assert_eq!(list[0]["enabled"], true);
    assert_eq!(list[0]["microApp"]["title"], "PR Digest");
    assert_eq!(list[0]["microApp"]["url"], "https://pr-digest.quickme.at");

    let toggled: serde_json::Value = serde_json::from_str(
        &replica
            .set_automation_enabled("pr-digest".into(), false)
            .await
            .expect("disable automation"),
    )
    .expect("toggled json");
    assert_eq!(toggled["enabled"], false);

    assert!(matches!(
        replica
            .set_automation_enabled("does-not-exist".into(), true)
            .await,
        Err(ReplicaError::NotFound)
    ));

    let micro_apps: serde_json::Value =
        serde_json::from_str(&replica.list_micro_apps().await.expect("list micro apps"))
            .expect("micro apps json");
    let apps = micro_apps.as_array().expect("apps array");
    assert_eq!(apps.len(), 1);
    assert_eq!(apps[0]["name"], "dash");
    assert_eq!(apps[0]["card"]["title"], "Ops Dashboard");
    assert_eq!(apps[0]["state"], "active");
    assert_eq!(apps[0]["url"], "https://dash.quickme.at/");

    replica.shutdown().await.expect("shutdown");
}

fn http_app(name: &str, space_id: Option<&str>) -> rocky_prism::micro_apps::MicroAppConfig {
    rocky_prism::micro_apps::MicroAppConfig {
        name: name.into(),
        kind: rocky_prism::micro_apps::MicroAppKind::Http,
        port: 3000,
        command: None,
        auth: rocky_prism::micro_apps::MicroAppAuth::Owner,
        card: rocky_prism::micro_apps::MicroAppCard {
            title: name.into(),
            subtitle: String::new(),
            icon: String::new(),
        },
        space_id: space_id.map(str::to_owned),
        ephemeral: false,
    }
}

async fn running_space(client: &rocky_prism::PrismClient, id: &str, name: &str, host: &str) {
    client
        .create_space(
            rocky_prism::spaces::NewSpace {
                id: id.into(),
                name: name.into(),
                repo_url: "https://gitea.quickme.at/david/prism.git".into(),
                branch: "main".into(),
                host: host.into(),
                work_path: String::new(),
                flake_ref: String::new(),
            },
            1000,
        )
        .await
        .expect("create space");
    client
        .update_space_status(id, rocky_prism::spaces::SPACE_RUNNING, 1010)
        .await
        .expect("running space");
}

/// Garden's Spaces: threads by the explicit `space_threads` association
/// (written the way `POST /v1/spaces/{id}/threads` writes it), micro-apps
/// by registering machine and `space_id`, URLs under the configured domain.
#[tokio::test]
async fn spaces_list_with_micro_app_and_threads() {
    let dir = tempfile::tempdir().expect("temp dir");
    let path = dir.path().join("prism").to_string_lossy().into_owned();

    {
        let client = rocky_prism::PrismClient::open_or_create(path.clone(), None)
            .await
            .expect("open rocky-prism");
        running_space(&client, "sp-preview", "preview", "dev-a").await;
        running_space(&client, "sp-preview-api", "preview-api", "dev-a").await;
        running_space(&client, "sp-gone", "gone", "dev-a").await;
        running_space(&client, "sp-other", "other", "dev-a").await;
        client
            .set_setting(
                prism_worker::publications::PUBLISH_LINKS_SETTING,
                r#"{"domain":"apps.example.org","shortHost":"example.org"}"#,
                1000,
            )
            .await
            .expect("publish links");

        // `preview`'s own app, registered by its host for its id.
        client
            .register_micro_app("dev-a", &http_app("preview-app", Some("sp-preview")))
            .await
            .expect("register preview app");
        // Another machine's app for the same id: not `preview`'s.
        client
            .register_micro_app("dev-b", &http_app("intruder", Some("sp-preview-api")))
            .await
            .expect("register dev-b app");
        // An app named like a Space but for a deleted Space.
        client
            .register_micro_app("dev-a", &http_app("other", Some("sp-gone")))
            .await
            .expect("register gone app");
        client.delete_space("sp-gone", 1015).await.expect("delete");

        // Prism launched this one: the launcher's agent row names the
        // machine in `target` (worker/src/agents.rs) and the thread is
        // attached to `preview-api` explicitly.
        client
            .save_agent(&rocky_prism::phase3::AgentRow {
                thread_id: "thr-42".into(),
                kind: "task".into(),
                title: "Fix preview-api tests".into(),
                target: "dev-a".into(),
                host: "dev-a".into(),
                environment_id: "env-a".into(),
                link: "t3-thread://v2/env-a/thr-42".into(),
                state: "active".into(),
                run_status: "running".into(),
                updated_at: 1020,
                ..rocky_prism::phase3::AgentRow::default()
            })
            .await
            .expect("upsert agent");
        // A thread on the same host mentioning `preview` but never attached.
        client
            .save_agent(&rocky_prism::phase3::AgentRow {
                thread_id: "thr-stray".into(),
                kind: "task".into(),
                title: "preview cleanup".into(),
                target: "dev-a".into(),
                host: "dev-a".into(),
                request_text: "cd /work/preview".into(),
                state: "active".into(),
                updated_at: 1021,
                ..rocky_prism::phase3::AgentRow::default()
            })
            .await
            .expect("upsert stray agent");
        client
            .attach_thread_to_space(
                rocky_prism::AttachSpaceThread {
                    space_id: "sp-preview-api".into(),
                    thread_id: "thr-42".into(),
                    attached_by: "dev-a".into(),
                    ..Default::default()
                },
                1022,
            )
            .await
            .expect("attach launched thread");
        // A thread started directly in T3 (no agent row), attached to `preview`.
        client
            .save_thread_finish(&rocky_prism::ThreadFinishRow {
                thread_id: "t3-direct".into(),
                environment_id: "env-a".into(),
                host: "dev-a".into(),
                title: "Polish the preview banner".into(),
                state: "sent".into(),
                status: "completed".into(),
                finished_at: 1030,
                updated_at: 1031,
                ..Default::default()
            })
            .await
            .expect("thread finish");
        client
            .attach_thread_to_space(
                rocky_prism::AttachSpaceThread {
                    space_id: "sp-preview".into(),
                    thread_id: "t3-direct".into(),
                    attached_by: "dev-a".into(),
                    ..Default::default()
                },
                1032,
            )
            .await
            .expect("attach direct thread");
        client.close().await.expect("close rocky-prism");
    }

    let replica = open_replica(path, false).await.expect("open ffi replica");
    let spaces: serde_json::Value =
        serde_json::from_str(&replica.list_spaces().await.expect("list spaces"))
            .expect("spaces json");
    let list = spaces.as_array().expect("spaces array");
    assert_eq!(list.len(), 3, "the deleted Space is gone: {list:?}");
    let by_name = |name: &str| {
        list.iter()
            .find(|s| s["name"] == name)
            .unwrap_or_else(|| panic!("{name} in {list:?}"))
    };

    let preview = by_name("preview");
    assert_eq!(preview["id"], "sp-preview");
    assert_eq!(preview["host"], "dev-a");
    assert_eq!(preview["status"], "running");
    assert_eq!(preview["workPath"], "/work/preview");
    assert_eq!(preview["branch"], "main");
    assert_eq!(preview["microAppName"], "preview-app");
    assert_eq!(
        preview["microAppUrl"],
        "https://preview-app.apps.example.org/"
    );
    let threads = preview["threads"].as_array().expect("threads array");
    assert_eq!(threads.len(), 1, "{threads:?}");
    assert_eq!(threads[0]["threadId"], "t3-direct");
    assert_eq!(threads[0]["title"], "Polish the preview banner");
    assert_eq!(threads[0]["status"], "completed");
    assert_eq!(threads[0]["host"], "dev-a");
    assert_eq!(threads[0]["environmentId"], "env-a");

    let api = by_name("preview-api");
    assert_eq!(api["microAppUrl"], "", "dev-b's app is not dev-a's Space's");
    let threads = api["threads"].as_array().expect("threads array");
    assert_eq!(threads.len(), 1, "{threads:?}");
    assert_eq!(threads[0]["threadId"], "thr-42");
    assert_eq!(threads[0]["title"], "Fix preview-api tests");
    assert_eq!(threads[0]["status"], "running");
    assert_eq!(threads[0]["environmentId"], "env-a");

    let other = by_name("other");
    assert_eq!(other["microAppUrl"], "", "no match by name");
    assert!(other["threads"].as_array().expect("threads").is_empty());

    let apps: serde_json::Value =
        serde_json::from_str(&replica.list_micro_apps().await.expect("micro-apps"))
            .expect("apps json");
    let urls: Vec<&str> = apps
        .as_array()
        .expect("apps")
        .iter()
        .filter_map(|a| a["url"].as_str())
        .collect();
    assert!(
        urls.contains(&"https://preview-app.apps.example.org/"),
        "{urls:?}"
    );

    replica.shutdown().await.expect("shutdown");
}
