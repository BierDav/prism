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
    assert_eq!(apps[0]["url"], "https://dash.quickme.at");

    replica.shutdown().await.expect("shutdown");
}

#[tokio::test]
async fn spaces_list_with_micro_app_and_threads() {
    let dir = tempfile::tempdir().expect("temp dir");
    let path = dir.path().join("prism").to_string_lossy().into_owned();

    {
        let client = rocky_prism::PrismClient::open_or_create(path.clone(), None)
            .await
            .expect("open rocky-prism");
        client
            .create_space(
                rocky_prism::spaces::NewSpace {
                    id: "sp-prism".into(),
                    name: "prism".into(),
                    repo_url: "https://gitea.quickme.at/david/prism.git".into(),
                    branch: "main".into(),
                    host: "david-mb".into(),
                    work_path: String::new(),
                    flake_ref: String::new(),
                },
                1000,
            )
            .await
            .expect("create space");
        client
            .update_space_status("sp-prism", rocky_prism::spaces::SPACE_RUNNING, 1010)
            .await
            .expect("running space");
        client
            .register_micro_app(
                "david-mb",
                &rocky_prism::micro_apps::MicroAppConfig {
                    name: "prism-preview".into(),
                    kind: rocky_prism::micro_apps::MicroAppKind::Http,
                    port: 3000,
                    command: None,
                    auth: rocky_prism::micro_apps::MicroAppAuth::Owner,
                    card: rocky_prism::micro_apps::MicroAppCard {
                        title: "Prism Preview".into(),
                        subtitle: String::new(),
                        icon: String::new(),
                    },
                    space_id: Some("sp-prism".into()),
                    ephemeral: false,
                },
            )
            .await
            .expect("register micro-app");
        client
            .save_agent(&rocky_prism::phase3::AgentRow {
                thread_id: "thr-42".into(),
                kind: "task".into(),
                title: "Refactor Inbox & Garden".into(),
                target: "sp-prism".into(),
                host: "david-mb".into(),
                link: "https://t3.quickme.at/thread/thr-42".into(),
                state: "running".into(),
                run_status: "running".into(),
                updated_at: 1020,
                ..rocky_prism::phase3::AgentRow::default()
            })
            .await
            .expect("upsert agent");
        client.close().await.expect("close rocky-prism");
    }

    let replica = open_replica(path, false).await.expect("open ffi replica");
    let spaces: serde_json::Value =
        serde_json::from_str(&replica.list_spaces().await.expect("list spaces"))
            .expect("spaces json");
    let list = spaces.as_array().expect("spaces array");
    assert_eq!(list.len(), 1);
    assert_eq!(list[0]["id"], "sp-prism");
    assert_eq!(list[0]["name"], "prism");
    assert_eq!(list[0]["host"], "david-mb");
    assert_eq!(list[0]["status"], "running");
    assert_eq!(list[0]["workPath"], "/work/prism");
    assert_eq!(
        list[0]["repoUrl"],
        "https://gitea.quickme.at/david/prism.git"
    );
    assert_eq!(list[0]["branch"], "main");
    assert_eq!(list[0]["microAppUrl"], "https://prism-preview.quickme.at");
    let threads = list[0]["threads"].as_array().expect("threads array");
    assert_eq!(threads.len(), 1);
    assert_eq!(threads[0]["threadId"], "thr-42");
    assert_eq!(threads[0]["title"], "Refactor Inbox & Garden");
    assert_eq!(threads[0]["status"], "running");
    assert_eq!(threads[0]["link"], "https://t3.quickme.at/thread/thr-42");

    replica.shutdown().await.expect("shutdown");
}
