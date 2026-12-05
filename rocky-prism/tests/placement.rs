use chrono::{DateTime, Duration, TimeZone, Utc};
use chrono_tz::Tz;
use rocky_prism::{
    ALERT_OPEN, ALERT_RESOLVED, AlertFilter, DELEGATE_RESTART_ALERT_NAME, INSTRUCTION_KIND_RESTART,
    PlacementAccountLimit, PlacementActiveHours, PlacementEntryInput, PlacementEntryRow,
    PlacementHostModel, PlacementLoad, PlacementMoveAck, PlacementPolicy, PlacementProfileRow,
    PlacementSample, PlacementSelection, PlacementSyncCapabilities, PlacementSyncModel,
    PlacementSyncReasoning, PlacementSyncRequest, PlacementSyncThread, PlacementWindow,
    PrismClient, PrismError, PutPlacementEntryInput, PutPlacementProfileRequest,
    SetPlacementActionsRequest, compute_burn_rate, decide_entry, expand_profile_references,
    model_key, placement_drain_target, placement_move_target, placement_waits_for_reset,
    rank_placement_profile, restart_instruction_id, same_placement_entry, usable_hours,
};
use std::collections::BTreeMap;

/// The tests' own profiles (Prism builds none in): Default, also the
/// alert-fix profile, Review, the review role's, and Minor.
async fn default_profile(client: &PrismClient) {
    let entry = |instance_id: &str, model: &str, share: Option<f64>| PutPlacementEntryInput {
        instance_id: instance_id.into(),
        model: model.into(),
        reasoning: String::new(),
        enabled: true,
        session_share_of_weekly: share,
    };
    let profiles = [
        (
            "default",
            "Default",
            vec![
                entry("agy-pooled", "agy/gemini-4-neon", None),
                entry("claudeAgent", "claude-david/claude-opus-5-5", Some(13.7)),
                entry("claudeAgent", "claude-1/claude-opus-5-5", Some(13.2)),
                entry("claudeAgent", "claude-alex/claude-opus-5-5", Some(25.9)),
                entry("codex", "codex-david/gpt-6.2-sol", Some(15.5)),
                entry("codex", "codex-2/gpt-6.2-sol", Some(15.2)),
            ],
        ),
        (
            "review",
            "Review",
            vec![
                entry("codex", "make/gpt-6.1-sol", None),
                entry("agy-pooled", "agy/claude-opus-5-5", None),
                entry("codex", "jetbrains/gpt-6.2-sol", None),
                entry("codex", "codex-david/gpt-6.2-sol", Some(15.5)),
                entry("codex", "codex-2/gpt-6.2-sol", Some(15.2)),
                entry("claudeAgent", "claude-david/claude-opus-5-5", Some(13.7)),
                entry("claudeAgent", "claude-1/claude-opus-5-5", Some(13.2)),
                entry("claudeAgent", "claude-alex/claude-opus-5-5", Some(25.9)),
            ],
        ),
        (
            "minor",
            "Minor",
            vec![
                entry("agy-pooled", "agy/gemini-3.8-flash-high", None),
                entry("agy-pooled", "agy/claude-opus-4-6-thinking", None),
                entry("codex", "gh/auto", None),
            ],
        ),
    ];
    for (id, label, entries) in profiles {
        client
            .put_placement_profile(
                id.into(),
                PutPlacementProfileRequest {
                    label: label.into(),
                    entries,
                },
                0,
            )
            .await
            .expect("profile");
    }
    client
        .set_placement_actions(SetPlacementActionsRequest {
            alert_fix: Some("default".into()),
            text_generation: None,
            role_profiles: Some(BTreeMap::from([("review".into(), Some("review".into()))])),
        })
        .await
        .expect("actions");
}

fn sel(instance_id: &str, model: &str) -> PlacementSelection {
    PlacementSelection {
        instance_id: instance_id.into(),
        model: model.into(),
        options: Vec::new(),
    }
}

fn utc_dt(y: i32, m: u32, d: u32, hh: u32, mm: u32, ss: u32) -> DateTime<Utc> {
    Utc.with_ymd_and_hms(y, m, d, hh, mm, ss)
        .single()
        .expect("valid test timestamp")
}

#[test]
fn test_placement_ranking() {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let hours = |h: f64| -> String {
        (now + Duration::milliseconds((h * 3_600_000.0) as i64))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };
    let david = sel("claudeAgent", "claude-david/claude-opus-5-5");
    let one = sel("claudeAgent", "claude-1/claude-opus-5-5");
    let alex = sel("claudeAgent", "claude-alex/claude-opus-5-5");

    let host_model = |session: f64, weekly: f64, weekly_reset_hours: f64| PlacementHostModel {
        blocked: None,
        session: Some(PlacementWindow {
            used_percent: session,
            resets_at: hours(3.0),
        }),
        weekly: Some(PlacementWindow {
            used_percent: weekly,
            resets_at: hours(weekly_reset_hours),
        }),
    };
    let zero_loads = BTreeMap::new();
    let policy = PlacementPolicy::default();

    // 1. keeps profile order while every account has room
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(10.0, 20.0, 72.0),
        );
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(5.0, 10.0, 72.0),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &one))
        );
        assert_eq!(dec.ranked[0].state, "ok");
        assert_eq!(dec.ranked[1].state, "ok");
    }

    // 2. skips account over switch threshold
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(97.0, 50.0, 72.0),
        );
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(10.0, 20.0, 72.0),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &one))
        );
        assert_eq!(dec.ranked[1].state, "over_threshold");
        assert_eq!(
            dec.ranked[0].session.as_ref().map(|s| s.used_percent),
            Some(10.0)
        );
    }

    // 2b. the weekly window has no switch point: past 95% it is still
    // spent, whenever it resets, and only a spent window stops: 100%, or
    // the sliver Antigravity leaves when it stops serving (99.768% on
    // 2026-12-04).
    for (weekly, reset, want_david) in [
        (97.0, 1.0, true),
        (97.0, 72.0, true),
        (99.4, 72.0, true),
        (99.768, 72.0, false),
        (100.0, 1.0, false),
    ] {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(10.0, 20.0, 72.0),
        );
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(10.0, weekly, reset),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.2),
                },
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.7),
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        let state = &dec
            .ranked
            .iter()
            .find(|r| same_placement_entry(&r.selection, &david))
            .unwrap()
            .state;
        assert_eq!(
            state != "over_threshold" && state != "exhausted",
            want_david,
            "weekly {weekly}% resetting in {reset}h: david is {state}"
        );
    }

    // 3. promotes account when weekly allowance needs nearly every window left
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(0.0, 65.0, 34.5),
        );
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(9.0, 74.0, 19.5),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.2),
                },
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.7),
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &david))
        );
        assert_eq!(dec.ranked[0].state, "promoted");
        assert_eq!(dec.ranked[0].weekly_slack_sessions, Some(2.0));
        assert_eq!(dec.ranked[1].state, "ok");
        assert_eq!(dec.ranked[1].weekly_slack_sessions, Some(4.2));
    }

    // 4. usableHours respects activeHours
    {
        assert_eq!(
            usable_hours(now, now + Duration::hours(24), None, Tz::UTC),
            24.0
        );
        let midnight = utc_dt(2026, 11, 21, 0, 0, 0);
        let day = midnight + Duration::hours(24);
        assert_eq!(
            usable_hours(
                midnight,
                day,
                Some(&PlacementActiveHours { start: 7, end: 24 }),
                Tz::UTC
            ),
            17.0
        );
        assert_eq!(
            usable_hours(
                midnight,
                day,
                Some(&PlacementActiveHours { start: 22, end: 6 }),
                Tz::UTC
            ),
            8.0
        );
    }

    // 5. marks account full when running threads plus one more would exceed threshold
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(50.0, 20.0, 72.0),
        );
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(10.0, 20.0, 72.0),
        );
        let mut loads = BTreeMap::new();
        loads.insert(
            david.model.clone(),
            PlacementLoad {
                running: 2,
                burn_per_thread_per_hour: Some(6.0),
            },
        );
        loads.insert(
            one.model.clone(),
            PlacementLoad {
                running: 0,
                burn_per_thread_per_hour: Some(6.0),
            },
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
            ],
            &policy,
            &hm,
            &loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &one))
        );
        assert_eq!(dec.ranked[1].state, "full");
        let pred = dec.ranked[1]
            .predicted_session_percent
            .expect("predicted session percent");
        assert!((pred - 104.0).abs() < 0.01);
    }

    // 6. falls back to full account rather than none
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(80.0, 20.0, 72.0),
        );
        let mut loads = BTreeMap::new();
        loads.insert(
            david.model.clone(),
            PlacementLoad {
                running: 3,
                burn_per_thread_per_hour: Some(10.0),
            },
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[PlacementEntryInput {
                selection: david.clone(),
                enabled: true,
                session_share_of_weekly: None,
            }],
            &policy,
            &hm,
            &loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &david))
        );
    }

    // 7. skips disabled and exhausted entries
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(0.0, 0.0, 72.0),
        );
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(100.0, 40.0, 72.0),
        );
        hm.insert(
            model_key(&alex.instance_id, &alex.model),
            host_model(30.0, 4.0, 72.0),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: false,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: alex.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        assert!(
            dec.next
                .as_ref()
                .is_some_and(|n| same_placement_entry(n, &alex))
        );
        assert_eq!(dec.ranked[0].state, "ok");
        assert_eq!(dec.ranked[1].state, "disabled");
        assert_eq!(dec.ranked[2].state, "exhausted");
    }

    // 8. reads expired reset window as unused
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            PlacementHostModel {
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 100.0,
                    resets_at: hours(-1.0),
                }),
                weekly: None,
            },
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[PlacementEntryInput {
                selection: david.clone(),
                enabled: true,
                session_share_of_weekly: None,
            }],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        assert_eq!(dec.ranked[0].state, "ok");
        assert_eq!(
            dec.ranked[0].session.as_ref().map(|s| s.used_percent),
            Some(0.0)
        );
    }

    // 9. placementMoveTarget
    {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&david.instance_id, &david.model),
            host_model(96.0, 50.0, 72.0),
        );
        hm.insert(
            model_key(&one.instance_id, &one.model),
            host_model(10.0, 20.0, 72.0),
        );
        let dec = rank_placement_profile(
            "coding",
            "Coding",
            &[
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: None,
                },
            ],
            &policy,
            &hm,
            &zero_loads,
            now,
            Tz::UTC,
        );
        let m = placement_move_target(&dec, &david).expect("move david");
        assert!(same_placement_entry(&m.to, &one));
        assert!(placement_move_target(&dec, &one).is_none());
        let m_alex = placement_move_target(&dec, &alex).expect("move alex");
        assert!(!m_alex.reason.is_empty());
    }

    // 10. computeBurnRate handles window reset
    {
        let base = now.timestamp();
        let samples = vec![
            PlacementSample {
                account: david.model.clone(),
                at: base - 1800,
                used: 80.0,
                running: 2,
            },
            PlacementSample {
                account: david.model.clone(),
                at: base - 1200,
                used: 10.0,
                running: 2,
            },
            PlacementSample {
                account: david.model.clone(),
                at: base,
                used: 22.0,
                running: 2,
            },
        ];
        let burn = compute_burn_rate(&samples, base).expect("burn rate");
        assert!((burn - 18.0).abs() < 0.01);
    }
}

#[test]
fn test_session_switch_point_skips_a_close_reset() {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let entry = PlacementEntryInput {
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        enabled: true,
        session_share_of_weekly: None,
    };
    for (reset_minutes, want) in [(24, "ok"), (36, "over_threshold")] {
        let host_model = PlacementHostModel {
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 97.0,
                resets_at: (now + Duration::minutes(reset_minutes))
                    .to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
            }),
            weekly: Some(PlacementWindow {
                used_percent: 97.0,
                resets_at: (now + Duration::hours(72))
                    .to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
            }),
        };
        let dec = decide_entry(
            &entry,
            &PlacementPolicy::default(),
            Some(&host_model),
            &PlacementLoad::default(),
            now,
            Tz::UTC,
        );
        assert_eq!(dec.state, want, "session reset in {reset_minutes} min");
        let decision = rank_placement_profile(
            "default",
            "Default",
            std::slice::from_ref(&entry),
            &PlacementPolicy::default(),
            &[(
                model_key(&entry.selection.instance_id, &entry.selection.model),
                host_model,
            )]
            .into(),
            &BTreeMap::new(),
            now,
            Tz::UTC,
        );
        assert_eq!(
            decision.next, None,
            "even near reset the entry cannot take new work"
        );
        let exhausted = sel("codex", "codex-2/gpt-6.2-sol");
        assert!(placement_move_target(&decision, &exhausted).is_none());
    }
}

fn paced_state(
    session: (f64, i64),
    weekly: (f64, i64),
    share: f64,
    load: PlacementLoad,
) -> rocky_prism::PlacementEntryDecision {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let window = |(used_percent, minutes): (f64, i64)| PlacementWindow {
        used_percent,
        resets_at: (now + Duration::minutes(minutes))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
    };
    let entry = PlacementEntryInput {
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        enabled: true,
        session_share_of_weekly: Some(share),
    };
    let host_model = PlacementHostModel {
        blocked: None,
        session: Some(window(session)),
        weekly: Some(window(weekly)),
    };
    decide_entry(
        &entry,
        &PlacementPolicy::default(),
        Some(&host_model),
        &load,
        now,
        Tz::UTC,
    )
}

#[test]
fn test_pace_interrupts_before_a_limit_runs_out() {
    // Two threads at 30% per hour each spend 60% of the session per hour.
    let load = PlacementLoad {
        running: 2,
        burn_per_thread_per_hour: Some(30.0),
    };
    // 20% left lasts 20 minutes: keep going.
    let dec = paced_state((80.0, 180), (20.0, 72 * 60), 10.0, load.clone());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
    // 8% left lasts 8 minutes, still over the 5-minute lead: keep going.
    let dec = paced_state((92.0, 180), (20.0, 72 * 60), 10.0, load.clone());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
    // 3% left lasts 3 minutes, under the lead time: interrupt and compact.
    let dec = paced_state((97.0, 180), (20.0, 72 * 60), 10.0, load.clone());
    assert_eq!(dec.state, "over_threshold");
    assert!(
        dec.reason.contains("session limit is at 97%"),
        "{}",
        dec.reason
    );
    // The same pace near a session reset runs into the limit and waits.
    let dec = paced_state((92.0, 20), (20.0, 72 * 60), 10.0, load.clone());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
    // Weekly: 12% per hour (a 20% share) leaves 1.6% for 8 minutes, 0.8%
    // for 4.
    let dec = paced_state((20.0, 180), (98.4, 72 * 60), 20.0, load.clone());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
    let dec = paced_state((20.0, 180), (99.2, 72 * 60), 20.0, load.clone());
    assert_eq!(dec.state, "over_threshold");
    assert!(dec.reason.contains("weekly limit is at"), "{}", dec.reason);
    // Past the spent threshold the window is out, whatever the pace.
    let dec = paced_state((20.0, 180), (99.7, 72 * 60), 10.0, load.clone());
    assert_eq!(dec.state, "exhausted", "{}", dec.reason);
    // Without a known pace only the session switch point applies.
    let dec = paced_state((92.0, 180), (99.2, 72 * 60), 10.0, PlacementLoad::default());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
}

#[test]
fn test_burn_rate_detects_a_quota_spike_after_a_quiet_stretch() {
    let samples: Vec<_> = [(0, 18.0), (20, 24.0), (27, 49.0), (34, 68.0)]
        .into_iter()
        .map(|(minute, used)| PlacementSample {
            account: "codex-2".into(),
            at: minute * 60,
            used,
            running: 2,
        })
        .collect();
    let burn = compute_burn_rate(&samples, 34 * 60).expect("burst rate");
    assert!((burn - (44.0 * 60.0) / (14.0 * 2.0)).abs() < 0.01);
    // 14% left at about 189% per hour lasts under 5 minutes.
    let dec = paced_state(
        (86.0, 150),
        (18.0, 72 * 60),
        10.0,
        PlacementLoad {
            running: 2,
            burn_per_thread_per_hour: Some(burn),
        },
    );
    assert_eq!(dec.state, "over_threshold");
}

#[test]
fn test_a_monthly_quota_is_not_full_while_used() {
    // gh, make and jetbrains report a monthly quota as their session window.
    // One thread at 0.5% per hour stays far from the switch point for weeks;
    // predicting to the reset 28 days away would call the entry full.
    let load = PlacementLoad {
        running: 1,
        burn_per_thread_per_hour: Some(0.5),
    };
    let dec = paced_state((10.0, 28 * 24 * 60), (0.0, 72 * 60), 10.0, load);
    assert_eq!(dec.state, "ok", "{}", dec.reason);
    assert!(
        dec.predicted_session_percent
            .is_some_and(|p| (p - 15.0).abs() < 1e-9),
        "{:?}",
        dec.predicted_session_percent
    );
}

#[test]
fn test_weekly_to_spend_runs_into_the_limit() {
    // Half the weekly allowance is left four hours before its reset: it cannot all
    // be spent, so the thread keeps going past the switch point until the limit.
    let load = PlacementLoad {
        running: 1,
        burn_per_thread_per_hour: Some(30.0),
    };
    let dec = paced_state((97.0, 180), (50.0, 240), 10.0, load.clone());
    assert_ne!(dec.state, "over_threshold", "{}", dec.reason);
    assert!(dec.weekly_slack_sessions.is_some_and(|s| s < 0.0));
    // It compacts in place at the point it would otherwise have moved, so the move
    // at the limit hands over a short context.
    assert!(
        dec.compact_before_limit
            .as_deref()
            .is_some_and(|r| r.contains("session limit is at 97%")),
        "{:?}",
        dec.compact_before_limit
    );
    // Far from the limit it does not.
    let dec = paced_state((50.0, 180), (50.0, 240), 10.0, load);
    assert_eq!(dec.compact_before_limit, None);
    // An entry that moves before its limit compacts as part of the move instead.
    let dec = paced_state(
        (97.0, 180),
        (20.0, 72 * 60),
        10.0,
        PlacementLoad {
            running: 1,
            burn_per_thread_per_hour: Some(30.0),
        },
    );
    assert_eq!(dec.state, "over_threshold");
    assert_eq!(dec.compact_before_limit, None);
}

#[test]
fn test_implausible_weekly_reset_is_unknown() {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let policy = PlacementPolicy {
        active_hours: Some(PlacementActiveHours { start: 8, end: 20 }),
        ..PlacementPolicy::default()
    };
    let host_model = PlacementHostModel {
        blocked: None,
        session: None,
        weekly: Some(PlacementWindow {
            used_percent: 40.0,
            resets_at: "9999-01-01T00:00:00Z".into(),
        }),
    };
    let entry = PlacementEntryInput {
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        enabled: true,
        session_share_of_weekly: Some(13.7),
    };
    let started = std::time::Instant::now();
    let dec = decide_entry(
        &entry,
        &policy,
        Some(&host_model),
        &PlacementLoad::default(),
        now,
        chrono_tz::Europe::Vienna,
    );
    assert_eq!(dec.weekly_slack_sessions, None);
    assert!(started.elapsed() < std::time::Duration::from_secs(1));
}

#[test]
fn test_a_temporary_account_limit_counts_as_the_window_end() {
    // claude-alex: stop with 30% of the session and 10% of the week left.
    let now = utc_dt(2026, 11, 25, 12, 0, 0);
    let limit = PlacementAccountLimit {
        session_percent: Some(70.0),
        weekly_percent: Some(90.0),
        until: "2026-11-28T00:00:00Z".into(),
    };
    let policy = PlacementPolicy {
        account_limits: BTreeMap::from([("claude-alex".to_string(), limit)]),
        ..PlacementPolicy::default()
    };
    let window = |used: f64, hours: i64| PlacementWindow {
        used_percent: used,
        resets_at: (now + Duration::hours(hours))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
    };
    let decide = |model: &str, session: f64, weekly: f64, at: DateTime<Utc>| {
        decide_entry(
            &PlacementEntryInput {
                selection: sel("claudeAgent", model),
                enabled: true,
                session_share_of_weekly: None,
            },
            &policy,
            Some(&PlacementHostModel {
                blocked: None,
                session: Some(window(session, 3)),
                weekly: Some(window(weekly, 48)),
            }),
            &PlacementLoad::default(),
            at,
            chrono_tz::Europe::Vienna,
        )
    };
    const ALEX: &str = "claude-alex/claude-opus-5-5";
    // Well inside both limits.
    let dec = decide(ALEX, 40.0, 50.0, now);
    assert_eq!(dec.state, "ok", "{}", dec.reason);
    assert!(dec.reason.contains("temporary limit"), "{}", dec.reason);
    // 70% of the session is used up: out, and the real reading shows.
    let dec = decide(ALEX, 70.0, 50.0, now);
    assert_eq!(dec.state, "exhausted", "{}", dec.reason);
    assert_eq!(dec.session.as_ref().map(|w| w.used_percent), Some(70.0));
    assert!(
        dec.reason
            .starts_with("A temporary limit counts the session window at 70%")
    );
    // Close to the session limit: switch before it, as at 95% without one.
    let dec = decide(ALEX, 67.0, 50.0, now);
    assert_eq!(dec.state, "over_threshold", "{}", dec.reason);
    // 90% of the week.
    assert_eq!(decide(ALEX, 10.0, 90.0, now).state, "exhausted");
    // Another account, and the same account once the limit ended, run on.
    assert_eq!(
        decide("claude-david/claude-opus-5-5", 70.0, 90.0, now).state,
        "ok"
    );
    assert_eq!(
        decide(ALEX, 70.0, 90.0, utc_dt(2026, 11, 28, 0, 0, 1)).state,
        "ok"
    );
}

#[tokio::test]
async fn test_account_limits_are_stored_apart_from_the_policy() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 11, 25, 12, 0, 0).timestamp();
    let limit = PlacementAccountLimit {
        session_percent: Some(70.0),
        weekly_percent: Some(90.0),
        until: String::new(),
    };
    client
        .set_account_limit("claude-alex", Some(limit.clone()), now)
        .await
        .expect("set");
    // An app that saves the policy without knowing limits keeps them.
    client
        .set_placement_policy(PlacementPolicy::default())
        .await
        .expect("policy");
    let view = client
        .placement_view("host".into(), now)
        .await
        .expect("view");
    assert_eq!(view.policy.account_limits["claude-alex"], limit);
    // Out of range, a past end, or a model instead of an account: refused.
    for bad in [
        PlacementAccountLimit {
            session_percent: Some(0.0),
            ..limit.clone()
        },
        PlacementAccountLimit {
            until: "2026-11-24T00:00:00Z".into(),
            ..limit.clone()
        },
    ] {
        assert!(matches!(
            client
                .set_account_limit("claude-alex", Some(bad), now)
                .await,
            Err(PrismError::InvalidInput(_))
        ));
    }
    assert!(
        client
            .set_account_limit("claude-alex/claude-opus-5-5", Some(limit.clone()), now)
            .await
            .is_err()
    );
    client
        .set_account_limit("claude-alex", None, now)
        .await
        .expect("clear");
    let view = client
        .placement_view("host".into(), now)
        .await
        .expect("view");
    assert!(view.policy.account_limits.is_empty());
    client.close().await.expect("close");
}

fn row(profile: &str, entries: &[(&str, &str, bool)]) -> PlacementProfileRow {
    PlacementProfileRow {
        id: profile.into(),
        label: profile.into(),
        position: 0,
        entries: entries
            .iter()
            .enumerate()
            .map(|(i, (instance_id, model, enabled))| PlacementEntryRow {
                profile_id: profile.into(),
                position: i as i32,
                instance_id: (*instance_id).into(),
                model: (*model).into(),
                reasoning: String::new(),
                enabled: *enabled,
                session_share_of_weekly: None,
            })
            .collect(),
    }
}

#[test]
fn test_profile_entries_expand_in_place() {
    let profiles = [
        row(
            "default",
            &[
                ("placement", "anthropic", true),
                ("codex", "codex-2/gpt-6.2-sol", true),
                ("placement", "openai", false),
            ],
        ),
        row(
            "anthropic",
            &[
                ("claudeAgent", "claude-alex/claude-opus-5-5", true),
                ("claudeAgent", "claude-1/claude-opus-5-5", false),
                ("codex", "codex-2/gpt-6.2-sol", true),
            ],
        ),
        row("openai", &[("codex", "codex-david/gpt-6.2-sol", true)]),
        // A cycle saving refuses; expanding it still ends.
        row("a", &[("placement", "b", true), ("codex", "x/m", true)]),
        row("b", &[("placement", "a", true), ("codex", "y/m", true)]),
    ];
    let expanded = expand_profile_references(&profiles);
    let models = |i: usize| {
        expanded[i]
            .entries
            .iter()
            .map(|e| (e.model.as_str(), e.enabled, e.position))
            .collect::<Vec<_>>()
    };
    // anthropic's enabled models at the reference's place, codex-2 once, the
    // disabled reference adds nothing.
    assert_eq!(
        models(0),
        [
            ("claude-alex/claude-opus-5-5", true, 0),
            ("codex-2/gpt-6.2-sol", true, 1)
        ]
    );
    // A profile without references keeps its disabled entries for display.
    assert_eq!(models(1).len(), 3);
    assert_eq!(models(3), [("y/m", true, 0), ("x/m", true, 1)]);
    assert!(
        expanded
            .iter()
            .all(|p| p.entries.iter().all(|e| e.profile_id == p.id))
    );
}

#[tokio::test]
async fn test_profile_entries_save_rank_and_block_deletion() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 11, 25, 12, 0, 0).timestamp();
    let entry = |instance_id: &str, model: &str, enabled: bool| PutPlacementEntryInput {
        instance_id: instance_id.into(),
        model: model.into(),
        reasoning: String::new(),
        enabled,
        session_share_of_weekly: None,
    };
    let put = |id: &'static str, entries: Vec<PutPlacementEntryInput>| {
        let client = &client;
        async move {
            client
                .put_placement_profile(
                    id.into(),
                    PutPlacementProfileRequest {
                        label: id.to_uppercase(),
                        entries,
                    },
                    now,
                )
                .await
        }
    };
    const ALEX: &str = "claude-alex/claude-opus-5-5";
    put("anthropic", vec![entry("claudeAgent", ALEX, true)])
        .await
        .expect("anthropic");
    put("openai", vec![entry("codex", "codex-2/gpt-6.2-sol", true)])
        .await
        .expect("openai");
    // A disabled reference at the end is kept, not dropped as padding.
    put(
        "default",
        vec![
            entry("placement", "anthropic", true),
            entry("placement", "openai", false),
        ],
    )
    .await
    .expect("default");
    // Itself, a cycle, or a missing profile: refused.
    for (id, entries) in [
        ("default", vec![entry("placement", "default", true)]),
        ("anthropic", vec![entry("placement", "default", true)]),
        ("default", vec![entry("placement", "nope", true)]),
    ] {
        assert!(
            matches!(put(id, entries).await, Err(PrismError::InvalidInput(_))),
            "{id}"
        );
    }
    // Deleting a profile another one names: refused.
    assert!(matches!(
        client.delete_placement_profile("anthropic".into()).await,
        Err(PrismError::Conflict(msg)) if msg.contains("DEFAULT")
    ));

    // T3 sees anthropic's model in default, never the reference.
    let window = PlacementWindow {
        used_percent: 10.0,
        resets_at: (utc_dt(2026, 11, 25, 14, 0, 0))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true),
    };
    let model = |instance_id: &str, model: &str| PlacementSyncModel {
        instance_id: instance_id.into(),
        model: model.into(),
        label: model.into(),
        driver: String::new(),
        hidden: false,
        provider: String::new(),
        reasoning: None,
        blocked: None,
        session: Some(window.clone()),
        weekly: None,
    };
    let resp = client
        .sync_placement(
            "host".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env".into(),
                models: vec![
                    model("claudeAgent", ALEX),
                    model("codex", "codex-2/gpt-6.2-sol"),
                ],
                threads: Vec::new(),
                moves: Vec::new(),
            },
            now,
        )
        .await
        .expect("sync");
    let default = resp
        .profiles
        .iter()
        .find(|p| p.id == "default")
        .expect("default");
    let models: Vec<&str> = default
        .entries
        .iter()
        .map(|e| e.selection.model.as_str())
        .collect();
    assert_eq!(models, [ALEX]);
    assert_eq!(default.next.as_ref().map(|s| s.model.as_str()), Some(ALEX));

    // The apps see the reference, named and summarised.
    let view = client
        .placement_view("host".into(), now)
        .await
        .expect("view");
    let default = view
        .profiles
        .iter()
        .find(|p| p.id == "default")
        .expect("default");
    assert_eq!(default.configured_entry_count, 2);
    let reference = &default.entries[0];
    assert_eq!(
        (
            reference.instance_id.as_str(),
            reference.label.as_str(),
            reference.driver.as_str()
        ),
        ("placement", "ANTHROPIC", "placement")
    );
    assert_eq!(reference.state, "ok", "{}", reference.reason);
    assert!(
        reference.reason.starts_with("Best of ANTHROPIC: "),
        "{}",
        reference.reason
    );
    assert!(!default.entries[1].enabled);
    client.close().await.expect("close");
}

#[tokio::test]
async fn test_placement_sync_and_moves() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    default_profile(&client).await;
    let now = utc_dt(2026, 11, 21, 18, 0, 0).timestamp();
    let resets_at = (utc_dt(2026, 11, 21, 18, 0, 0) + Duration::hours(2))
        .to_rfc3339_opts(chrono::SecondsFormat::Secs, true);

    let models = vec![
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-david/claude-opus-5-5".into(),
            label: "Opus 5.5 · claude-david".into(),
            driver: String::new(),
            hidden: false,
            provider: String::new(),
            reasoning: Some(PlacementSyncReasoning {
                option_id: "effort".into(),
                levels: vec!["low".into(), "medium".into(), "high".into(), "max".into()],
                default: "high".into(),
            }),
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 96.0,
                resets_at: resets_at.clone(),
            }),
            weekly: None,
        },
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-1/claude-opus-5-5".into(),
            label: "Opus 5.5 · claude-1".into(),
            driver: String::new(),
            hidden: false,
            provider: String::new(),
            reasoning: None,
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 10.0,
                resets_at,
            }),
            weekly: None,
        },
    ];

    let mut req_a = PlacementSyncRequest {
        v: 1,
        environment_id: "env-a".into(),
        models: models.clone(),
        threads: vec![PlacementSyncThread {
            thread_id: "thr-1".into(),
            title: "Fix something".into(),
            profile: "default".into(),
            selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
            running: true,
            ..PlacementSyncThread::default()
        }],
        moves: Vec::new(),
    };

    let resp_a = client
        .sync_placement("david-mb".into(), req_a.clone(), now)
        .await
        .expect("sync A");
    assert_eq!(resp_a.moves.len(), 1);
    let move_id = resp_a.moves[0].id.clone();
    assert_eq!(resp_a.moves[0].to.model, "claude-1/claude-opus-5-5");

    // Host B also reports a running thread on claude-david -> fleet-wide runningThreads == 2.
    let mut req_b = PlacementSyncRequest {
        v: 1,
        environment_id: "env-b".into(),
        models,
        threads: vec![PlacementSyncThread {
            thread_id: "thr-2".into(),
            title: "Other task".into(),
            profile: "default".into(),
            selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
            running: true,
            ..PlacementSyncThread::default()
        }],
        moves: Vec::new(),
    };
    let resp_b = client
        .sync_placement("david-server".into(), req_b.clone(), now)
        .await
        .expect("sync B");
    assert_eq!(resp_b.moves.len(), 1);
    let move_b = resp_b.moves[0].id.clone();
    let david_ranked = resp_b.profiles[0]
        .ranked
        .iter()
        .find(|r| r.selection.model == "claude-david/claude-opus-5-5")
        .expect("claude-david in ranked");
    assert_eq!(david_ranked.running_threads, 2);

    // Host A acknowledges the move as failed; Prism must not ask again within 2 minutes.
    req_a.moves = vec![PlacementMoveAck {
        id: move_id,
        state: "failed".into(),
        detail: "busy".into(),
    }];
    let resp_a2 = client
        .sync_placement("david-mb".into(), req_a, now)
        .await
        .expect("sync A2");
    assert!(resp_a2.moves.is_empty());

    // An unanswered move is asked again, with its original id, until the thread
    // moves, also after the cooldown; once the host stops reporting the thread,
    // it is dropped rather than left asked.
    for (i, later) in [30, 90, 300].into_iter().enumerate() {
        let resp = client
            .sync_placement("david-server".into(), req_b.clone(), now + later)
            .await
            .unwrap_or_else(|err| panic!("sync B{}: {err}", i + 2));
        let ids: Vec<&str> = resp.moves.iter().map(|m| m.id.as_str()).collect();
        assert_eq!(ids, [move_b.as_str()], "resend at +{later}s");
    }

    req_b.threads.clear();
    client
        .sync_placement("david-server".into(), req_b, now + 330)
        .await
        .expect("sync B4");
    let rows = client
        .machine_placement_moves("david-server".into(), 0)
        .await
        .expect("machine_placement_moves");
    assert!(rows.iter().all(|m| m.state != "asked"));

    client.close().await.expect("close");
}

#[tokio::test]
async fn test_placement_compacts_in_place_before_a_limit_it_runs_into() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let start = utc_dt(2026, 11, 21, 18, 0, 0);
    let now = start.timestamp();
    let at = |minutes: i64| {
        (start + Duration::minutes(minutes)).to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };
    let entry = |model: &str| PutPlacementEntryInput {
        instance_id: "claudeAgent".into(),
        model: model.into(),
        reasoning: String::new(),
        enabled: true,
        session_share_of_weekly: Some(10.0),
    };
    client
        .put_placement_profile(
            "drain".into(),
            PutPlacementProfileRequest {
                label: "Drain".into(),
                entries: vec![
                    entry("claude-david/claude-opus-5-5"),
                    entry("claude-1/claude-opus-5-5"),
                ],
            },
            now,
        )
        .await
        .expect("put profile");
    let model = |name: &str, session: f64, weekly: f64, weekly_reset: i64| PlacementSyncModel {
        instance_id: "claudeAgent".into(),
        model: name.into(),
        label: name.into(),
        driver: String::new(),
        hidden: false,
        provider: String::new(),
        reasoning: None,
        blocked: None,
        session: Some(PlacementWindow {
            used_percent: session,
            resets_at: at(120),
        }),
        weekly: Some(PlacementWindow {
            used_percent: weekly,
            resets_at: at(weekly_reset),
        }),
    };
    // claude-david is past the switch point, but half its weekly allowance is
    // left four hours before the weekly reset: it runs into the limit.
    let req = |running: bool| PlacementSyncRequest {
        v: 1,
        environment_id: "env-a".into(),
        models: vec![
            model("claude-david/claude-opus-5-5", 97.0, 50.0, 240),
            model("claude-1/claude-opus-5-5", 10.0, 20.0, 72 * 60),
        ],
        threads: vec![PlacementSyncThread {
            thread_id: "thr-1".into(),
            title: "Long task".into(),
            profile: "drain".into(),
            selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
            running,
            ..PlacementSyncThread::default()
        }],
        moves: Vec::new(),
    };

    // An idle thread is left alone.
    let resp = client
        .sync_placement("david-mb".into(), req(false), now)
        .await
        .expect("sync idle");
    assert!(resp.moves.is_empty());

    // A running one compacts in place: a move whose `to` is its `from`.
    let resp = client
        .sync_placement("david-mb".into(), req(true), now)
        .await
        .expect("sync running");
    assert_eq!(resp.moves.len(), 1, "{:?}", resp.moves);
    assert!(same_placement_entry(&resp.moves[0].from, &resp.moves[0].to));
    assert_eq!(resp.moves[0].to.model, "claude-david/claude-opus-5-5");
    assert!(
        resp.moves[0]
            .reason
            .starts_with("Compacting before the limit"),
        "{}",
        resp.moves[0].reason
    );

    let mut ack = req(true);
    ack.moves.push(rocky_prism::PlacementMoveAck {
        id: resp.moves[0].id.clone(),
        state: "continued".into(),
        detail: String::new(),
    });
    let acked = client
        .sync_placement("david-mb".into(), ack, now + 1)
        .await
        .expect("ack compaction");
    assert!(acked.moves.is_empty());

    // Once per session window: later syncs, past the move cooldown, ask no more.
    for later in [300, 900, 3600] {
        let resp = client
            .sync_placement("david-mb".into(), req(true), now + later)
            .await
            .expect("sync later");
        assert!(resp.moves.is_empty(), "at +{later}s: {:?}", resp.moves);
    }
    client.close().await.expect("close");
}

#[tokio::test]
async fn test_placement_phone_api() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 11, 21, 18, 0, 0).timestamp();

    let mut report = PlacementSyncRequest {
        v: 1,
        environment_id: String::new(),
        models: vec![PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-david/claude-opus-5-5".into(),
            label: "Opus 5.5 · claude-david".into(),
            driver: String::new(),
            hidden: false,
            provider: String::new(),
            reasoning: Some(PlacementSyncReasoning {
                option_id: "effort".into(),
                levels: vec!["low".into(), "medium".into(), "high".into(), "max".into()],
                default: "high".into(),
            }),
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 25.0,
                resets_at: String::new(),
            }),
            weekly: None,
        }],
        threads: Vec::new(),
        moves: Vec::new(),
    };
    client
        .sync_placement("david-server".into(), report.clone(), now)
        .await
        .expect("sync");

    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    // Nothing is built in.
    assert_eq!(view.alert_fix_profile, "");
    assert!(view.profiles.is_empty());
    default_profile(&client).await;

    // Reject invalid reasoning level.
    let err = client
        .put_placement_profile(
            "custom".into(),
            PutPlacementProfileRequest {
                label: "Custom".into(),
                entries: vec![PutPlacementEntryInput {
                    instance_id: "claudeAgent".into(),
                    model: "claude-david/claude-opus-5-5".into(),
                    reasoning: "bogus".into(),
                    enabled: true,
                    session_share_of_weekly: None,
                }],
            },
            now,
        )
        .await
        .expect_err("invalid reasoning");
    assert!(matches!(err, PrismError::InvalidInput(_)));

    // Create valid profile.
    client
        .put_placement_profile(
            "custom".into(),
            PutPlacementProfileRequest {
                label: "Custom".into(),
                entries: vec![PutPlacementEntryInput {
                    instance_id: "claudeAgent".into(),
                    model: "claude-david/claude-opus-5-5".into(),
                    reasoning: "high".into(),
                    enabled: true,
                    session_share_of_weekly: None,
                }],
            },
            now,
        )
        .await
        .expect("put custom");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.profiles.len(), 4);
    let custom = view.profiles.iter().find(|p| p.id == "custom").unwrap();
    assert_eq!(custom.configured_entry_count, 1);

    // Saving the list the view shows, padded with a disabled model the
    // profile doesn't name, stores only what the profile names.
    let padded = |reasoning: &str| PutPlacementProfileRequest {
        label: "Custom".into(),
        entries: vec![
            PutPlacementEntryInput {
                instance_id: "claudeAgent".into(),
                model: "claude-david/claude-opus-5-5".into(),
                reasoning: "high".into(),
                enabled: true,
                session_share_of_weekly: None,
            },
            PutPlacementEntryInput {
                instance_id: "codex".into(),
                model: "codex-david/gpt-6.2-sol".into(),
                reasoning: reasoning.into(),
                enabled: false,
                session_share_of_weekly: None,
            },
        ],
    };
    client
        .put_placement_profile("custom".into(), padded(""), now)
        .await
        .expect("save padded");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    let custom = view.profiles.iter().find(|p| p.id == "custom").unwrap();
    assert_eq!(custom.configured_entry_count, 1);
    assert_eq!(
        client.trim_profile_padding(now).await.expect("trim"),
        Vec::<String>::new()
    );

    // Keep the selected level when a hidden model's reported options change.
    report.models[0].hidden = true;
    report.models[0].reasoning.as_mut().unwrap().levels = vec!["low".into()];
    client
        .sync_placement("david-server".into(), report, now + 1)
        .await
        .expect("refresh model options");
    let rename = PutPlacementProfileRequest {
        label: "Renamed".into(),
        entries: vec![PutPlacementEntryInput {
            instance_id: "claudeAgent".into(),
            model: "claude-david/claude-opus-5-5".into(),
            reasoning: "high".into(),
            enabled: true,
            session_share_of_weekly: None,
        }],
    };
    client
        .put_placement_profile("custom".into(), rename.clone(), now + 1)
        .await
        .expect("rename keeps the existing level");
    assert!(matches!(
        client
            .put_placement_profile("other".into(), rename, now + 1)
            .await,
        Err(PrismError::InvalidInput(_))
    ));

    // Cannot delete alert-fix profile -> Conflict.
    let err = client
        .delete_placement_profile("default".into())
        .await
        .expect_err("delete coding");
    assert!(matches!(err, PrismError::Conflict(_)));

    // Change alert-fix profile to custom.
    client
        .set_alert_fix_profile("custom".into())
        .await
        .expect("set alert fix");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.alert_fix_profile, "custom");

    // Reorder profiles.
    client
        .order_placement_profiles(vec![
            "custom".into(),
            "default".into(),
            "review".into(),
            "minor".into(),
        ])
        .await
        .expect("order");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.profiles[0].id, "custom");

    // Update policy.
    let mut role_profiles = BTreeMap::new();
    role_profiles.insert("review".into(), "review".into());
    client
        .set_placement_policy(PlacementPolicy {
            switch_at_percent: 90.0,
            weekly_slack_sessions: 2.0,
            weekly_move_slack_sessions: None,
            active_hours: Some(PlacementActiveHours { start: 8, end: 23 }),
            role_profiles,
            account_limits: Default::default(),
        })
        .await
        .expect("set policy");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.policy.switch_at_percent, 90.0);

    // Delete minor.
    client
        .delete_placement_profile("minor".into())
        .await
        .expect("delete minor");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.profiles.len(), 3);

    client.close().await.expect("close");
}

#[tokio::test]
async fn test_placement_full_selection_and_actions() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    default_profile(&client).await;
    let now = utc_dt(2026, 11, 21, 18, 0, 0).timestamp();

    let report = PlacementSyncRequest {
        v: 1,
        environment_id: String::new(),
        models: vec![
            PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: "claude-david/claude-opus-5-5".into(),
                label: "Opus 5.5 · claude-david".into(),
                driver: "claudeAgent".into(),
                hidden: true,
                provider: "Claude".into(),
                reasoning: None,
                blocked: None,
                session: None,
                weekly: None,
            },
            PlacementSyncModel {
                instance_id: "agy-pooled".into(),
                model: "agy/gemini-4-neon".into(),
                label: "Gemini 4 Neon".into(),
                driver: String::new(),
                hidden: false,
                provider: String::new(),
                reasoning: None,
                blocked: None,
                session: None,
                weekly: None,
            },
        ],
        threads: Vec::new(),
        moves: Vec::new(),
    };
    client
        .sync_placement("david-server".into(), report.clone(), now)
        .await
        .expect("sync");

    // A new profile with no entries lists every known model, switched off,
    // with its provider (reported, or guessed from the instance).
    client
        .put_placement_profile(
            "fresh".into(),
            PutPlacementProfileRequest {
                label: "Fresh".into(),
                entries: Vec::new(),
            },
            now,
        )
        .await
        .expect("put fresh");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert!(
        view.models
            .iter()
            .find(|m| m.instance_id == "claudeAgent")
            .unwrap()
            .hidden
    );
    assert!(
        !view
            .models
            .iter()
            .find(|m| m.instance_id == "agy-pooled")
            .unwrap()
            .hidden
    );
    let fresh = view
        .profiles
        .iter()
        .find(|p| p.id == "fresh")
        .expect("fresh profile");
    assert_eq!(fresh.entries.len(), 2);
    for e in &fresh.entries {
        assert!(!e.enabled);
        assert!(e.reasoning.is_empty());
    }
    let claude = fresh
        .entries
        .iter()
        .find(|e| e.model == "claude-david/claude-opus-5-5")
        .expect("claude entry");
    assert_eq!(claude.driver, "claudeAgent");
    assert_eq!(claude.provider, "Claude");
    let gemini = fresh
        .entries
        .iter()
        .find(|e| e.model == "agy/gemini-4-neon")
        .expect("gemini entry");
    assert_eq!(gemini.driver, "antigravity");
    assert_eq!(gemini.provider, "agy-pooled");

    // Stored profile keeps its order.
    let coding = view
        .profiles
        .iter()
        .find(|p| p.id == "default")
        .expect("default profile");
    assert_eq!(coding.entries[0].model, "agy/gemini-4-neon");
    assert_ne!(
        coding.entries.last().expect("last").model,
        "agy/gemini-4-neon"
    );

    // Actions: text generation and a role get profiles; sync tells T3.
    let mut role_profiles = BTreeMap::new();
    role_profiles.insert("research".into(), Some("fresh".into()));
    role_profiles.insert("review".into(), None);
    client
        .set_placement_actions(SetPlacementActionsRequest {
            alert_fix: None,
            text_generation: Some("minor".into()),
            role_profiles: Some(role_profiles),
        })
        .await
        .expect("set actions");
    let view = client
        .placement_view("david-server".into(), now)
        .await
        .expect("view");
    assert_eq!(view.actions.text_generation, "minor");
    assert_eq!(view.actions.alert_fix, "default");
    assert_eq!(
        view.policy
            .role_profiles
            .get("research")
            .map(String::as_str),
        Some("fresh")
    );
    assert!(!view.policy.role_profiles.contains_key("review"));
    assert_eq!(view.roles.len(), 6);

    // Unknown profile rejected.
    let err = client
        .set_placement_actions(SetPlacementActionsRequest {
            alert_fix: None,
            text_generation: Some("nope".into()),
            role_profiles: None,
        })
        .await
        .expect_err("unknown profile");
    assert!(matches!(err, PrismError::InvalidInput(_)));

    let sync_resp = client
        .sync_placement("david-server".into(), report, now)
        .await
        .expect("sync");
    assert_eq!(sync_resp.actions.text_generation, "minor");

    // Profiles in use cannot go; clearing text generation frees minor.
    for id in ["minor", "fresh"] {
        let err = client
            .delete_placement_profile(id.into())
            .await
            .expect_err("in use");
        assert!(matches!(err, PrismError::Conflict(_)));
    }
    client
        .set_placement_actions(SetPlacementActionsRequest {
            alert_fix: None,
            text_generation: Some(String::new()),
            role_profiles: None,
        })
        .await
        .expect("clear text gen");
    client
        .delete_placement_profile("minor".into())
        .await
        .expect("delete minor");

    // Reopen existing database and verify persistence.
    client.close().await.expect("close");
    let reopened = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("reopen");
    let view2 = reopened
        .placement_view("david-server".into(), now)
        .await
        .expect("view after reopen");
    assert!(view2.profiles.iter().any(|p| p.id == "fresh"));
    assert!(!view2.profiles.iter().any(|p| p.id == "minor"));
    reopened.close().await.expect("close reopened");
}

#[test]
fn test_placement_drain_target() {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let hours = |h: f64| -> String {
        (now + Duration::milliseconds((h * 3_600_000.0) as i64))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };
    let david = sel("claudeAgent", "claude-david/claude-opus-5-5");
    let one = sel("claudeAgent", "claude-1/claude-opus-5-5");
    let window = |used: f64, reset: f64| PlacementWindow {
        used_percent: used,
        resets_at: hours(reset),
    };
    let policy = PlacementPolicy::default();
    let rank = |david_reset: f64| {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&one.instance_id, &one.model),
            PlacementHostModel {
                blocked: None,
                session: Some(window(10.0, 3.0)),
                weekly: Some(window(20.0, 72.0)),
            },
        );
        hm.insert(
            model_key(&david.instance_id, &david.model),
            PlacementHostModel {
                blocked: None,
                session: Some(window(10.0, 3.0)),
                weekly: Some(window(80.0, david_reset)),
            },
        );
        rank_placement_profile(
            "default",
            "Default",
            &[
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.2),
                },
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.7),
                },
            ],
            &policy,
            &hm,
            &BTreeMap::new(),
            now,
            Tz::UTC,
        )
    };
    // 20% left at 13.7% per window needs 1.5 windows; 12 hours hold 2.4: slack 0.9.
    let urgent = rank(12.0);
    assert!(
        placement_drain_target(&urgent, &one, &policy)
            .is_some_and(|t| same_placement_entry(&t.to, &david))
    );
    assert!(placement_drain_target(&urgent, &david, &policy).is_none());
    // 19.5 hours hold 3.9 windows: slack 2.4, preferred for new threads but no move.
    let preferred = rank(19.5);
    assert_eq!(preferred.ranked[0].state, "promoted");
    assert!(placement_drain_target(&preferred, &one, &policy).is_none());
    let wider = PlacementPolicy {
        weekly_move_slack_sessions: Some(3.0),
        ..PlacementPolicy::default()
    };
    assert!(placement_drain_target(&preferred, &one, &wider).is_some());
}

#[test]
fn test_placement_waits_for_reset() {
    let now = utc_dt(2026, 11, 21, 14, 30, 0);
    let at = |h: f64| -> String {
        (now + Duration::milliseconds((h * 3_600_000.0) as i64))
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };
    let david = sel("claudeAgent", "claude-david/claude-opus-5-5");
    let one = sel("claudeAgent", "claude-1/claude-opus-5-5");
    let policy = PlacementPolicy::default();
    let rank = |one_session: f64, david_weekly: f64, david_reset: f64| {
        let mut hm = BTreeMap::new();
        hm.insert(
            model_key(&one.instance_id, &one.model),
            PlacementHostModel {
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: one_session,
                    resets_at: at(0.25),
                }),
                weekly: Some(PlacementWindow {
                    used_percent: 20.0,
                    resets_at: at(72.0),
                }),
            },
        );
        hm.insert(
            model_key(&david.instance_id, &david.model),
            PlacementHostModel {
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 10.0,
                    resets_at: at(3.0),
                }),
                weekly: Some(PlacementWindow {
                    used_percent: david_weekly,
                    resets_at: at(david_reset),
                }),
            },
        );
        rank_placement_profile(
            "default",
            "Default",
            &[
                PlacementEntryInput {
                    selection: one.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.2),
                },
                PlacementEntryInput {
                    selection: david.clone(),
                    enabled: true,
                    session_share_of_weekly: Some(13.7),
                },
            ],
            &policy,
            &hm,
            &BTreeMap::new(),
            now,
            Tz::UTC,
        )
    };
    assert!(placement_waits_for_reset(
        &rank(100.0, 50.0, 72.0),
        &one,
        &policy,
        now
    ));
    // claude-david at slack 0.9 must take work now.
    assert!(!placement_waits_for_reset(
        &rank(100.0, 80.0, 12.0),
        &one,
        &policy,
        now
    ));
    assert!(!placement_waits_for_reset(
        &rank(50.0, 50.0, 72.0),
        &one,
        &policy,
        now
    ));
    let earlier = now - Duration::minutes(20);
    assert!(!placement_waits_for_reset(
        &rank(100.0, 50.0, 72.0),
        &one,
        &policy,
        earlier
    ));
}

/// A host with hundreds of idle profile threads on an account past its switch
/// point is asked to move them all at once, and acknowledges them all in its
/// next request (T3 keeps every acknowledgement until a sync succeeds). That
/// sync, and every later one, must still go through: one transaction holding
/// every acknowledgement outgrew Rocky's statement quota and write timeout,
/// and the host never synced again (2026-11-27, david-mb, 255 moves).
#[tokio::test]
async fn test_placement_sync_takes_hundreds_of_acknowledgements() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    default_profile(&client).await;
    let now = utc_dt(2026, 11, 27, 12, 10, 0).timestamp();
    let resets_at = (utc_dt(2026, 11, 27, 12, 10, 0) + Duration::hours(2))
        .to_rfc3339_opts(chrono::SecondsFormat::Secs, true);
    let model = |name: &str, used: f64| PlacementSyncModel {
        instance_id: "claudeAgent".into(),
        model: name.into(),
        label: name.into(),
        driver: String::new(),
        hidden: false,
        provider: String::new(),
        reasoning: None,
        blocked: None,
        session: Some(PlacementWindow {
            used_percent: used,
            resets_at: resets_at.clone(),
        }),
        weekly: None,
    };
    let threads: Vec<PlacementSyncThread> = (0..300)
        .map(|i| PlacementSyncThread {
            thread_id: format!("thr-{i:03}"),
            title: format!("Idle {i}"),
            profile: "default".into(),
            selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
            running: false,
            ..PlacementSyncThread::default()
        })
        .collect();
    let mut req = PlacementSyncRequest {
        v: 1,
        environment_id: "env-mb".into(),
        models: vec![
            model("claude-david/claude-opus-5-5", 99.0),
            model("claude-1/claude-opus-5-5", 10.0),
        ],
        threads,
        moves: Vec::new(),
    };
    let first = client
        .sync_placement("david-mb".into(), req.clone(), now)
        .await
        .expect("first sync");
    assert!(
        first.moves.len() > 256 / 2,
        "the host is asked to move most threads: {}",
        first.moves.len()
    );

    // The host carried out every move but could not report back for a while,
    // so its next request acknowledges all of them, some twice.
    req.moves = first
        .moves
        .iter()
        .chain(first.moves.iter().take(20))
        .map(|m| PlacementMoveAck {
            id: m.id.clone(),
            state: "failed".into(),
            detail: "the thread is idle".into(),
        })
        .collect();
    let started = std::time::Instant::now();
    let second = client
        .sync_placement("david-mb".into(), req.clone(), now + 30)
        .await
        .expect("a sync acknowledging every move goes through");
    assert!(
        second.moves.is_empty(),
        "acknowledged moves are not asked again"
    );
    eprintln!(
        "acknowledging {} moves took {:?}",
        req.moves.len(),
        started.elapsed()
    );

    let rows = client
        .machine_placement_moves("david-mb".into(), 0)
        .await
        .expect("moves");
    assert_eq!(rows.len(), first.moves.len());
    assert!(rows.iter().all(|m| m.state == "failed"));

    // The host sends the same acknowledgements again (its sync answer got
    // lost): nothing new to store, and the sync still answers.
    client
        .sync_placement("david-mb".into(), req, now + 60)
        .await
        .expect("a repeated acknowledgement goes through");

    client.close().await.expect("close");
}

#[tokio::test]
async fn test_delegate_restart_backoff_cap_alert_and_auto_resolve() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 12, 1, 10, 0, 0).timestamp();
    let iso = |ts: i64| {
        DateTime::from_timestamp(ts, 0)
            .unwrap()
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };

    client
        .put_placement_profile(
            "coding".into(),
            PutPlacementProfileRequest {
                label: "Coding".into(),
                entries: vec![
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-david/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-1/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                ],
            },
            now,
        )
        .await
        .expect("profile");

    let models = vec![
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-david/claude-opus-5-5".into(),
            label: "Opus · david".into(),
            driver: "claudeAgent".into(),
            provider: "Claude".into(),
            hidden: false,
            reasoning: None,
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 20.0,
                resets_at: iso(now + 4 * 3600),
            }),
            weekly: None,
        },
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-1/claude-opus-5-5".into(),
            label: "Opus · 1".into(),
            driver: "claudeAgent".into(),
            provider: "Claude".into(),
            hidden: false,
            reasoning: None,
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 10.0,
                resets_at: iso(now + 4 * 3600),
            }),
            weekly: None,
        },
    ];

    let make_req =
        |thread: PlacementSyncThread, moves: Vec<PlacementMoveAck>| PlacementSyncRequest {
            v: 1,
            environment_id: "env-mb".into(),
            models: models.clone(),
            threads: vec![thread],
            moves,
        };

    let failed_delegate = |run_id: &str, completed_at: i64| PlacementSyncThread {
        thread_id: "thr:child-1".into(),
        title: "Implement feature".into(),
        profile: "coding".into(),
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        running: false,
        delegate: true,
        status: "failed".into(),
        latest_run_id: run_id.into(),
        latest_run_completed_at: iso(completed_at),
        last_error_class: "provider_error".into(),
        last_error: "upstream 503 service unavailable".into(),
        ..PlacementSyncThread::default()
    };

    // 1. Just failed at `now`: inside 60s backoff -> no restart yet.
    let resp = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-1", now), vec![]),
            now + 30,
        )
        .await
        .expect("backoff sync");
    assert!(resp.moves.is_empty());

    // 2. At +60s: 1st restart issued on healthy same entry with prompt and expectedRunId.
    let resp = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-1", now), vec![]),
            now + 60,
        )
        .await
        .expect("attempt 1");
    assert_eq!(
        resp.capabilities,
        Some(PlacementSyncCapabilities {
            delegate_restart: true
        })
    );
    assert_eq!(resp.moves.len(), 1);
    let r1 = &resp.moves[0];
    assert_eq!(
        r1.id,
        restart_instruction_id("david-mb", "thr:child-1", "run-1", 1)
    );
    assert_eq!(r1.kind.as_deref(), Some(INSTRUCTION_KIND_RESTART));
    assert_eq!(r1.expected_run_id.as_deref(), Some("run-1"));
    assert_eq!(r1.to.model, "claude-david/claude-opus-5-5");
    assert!(
        r1.prompt
            .as_deref()
            .unwrap_or("")
            .contains("continue where you left off")
    );

    // Re-syncing before ack re-emits the same open restart, never a second one.
    let dup = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-1", now), vec![]),
            now + 75,
        )
        .await
        .expect("re-emit");
    assert_eq!(dup.moves.len(), 1);
    assert_eq!(dup.moves[0].id, r1.id);
    assert_eq!(dup.moves[0].expected_run_id.as_deref(), Some("run-1"));

    // Ack attempt 1 as continued; while still reporting run-1, never double-restart.
    let acked = client
        .sync_placement(
            "david-mb".into(),
            make_req(
                failed_delegate("run-1", now),
                vec![PlacementMoveAck {
                    id: r1.id.clone(),
                    state: "continued".into(),
                    detail: String::new(),
                }],
            ),
            now + 80,
        )
        .await
        .expect("ack 1");
    assert!(acked.moves.is_empty());

    // 3. New run-2 fails at now+90 -> 2nd restart waits 5m (until now+390).
    let wait2 = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-2", now + 90), vec![]),
            now + 380,
        )
        .await
        .expect("backoff 2");
    assert!(wait2.moves.is_empty());

    let resp2 = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-2", now + 90), vec![]),
            now + 390,
        )
        .await
        .expect("attempt 2");
    assert_eq!(resp2.moves.len(), 1);
    let r2_id = resp2.moves[0].id.clone();

    // Even if ack is lost, reporting the thread running auto-marks the open restart continued.
    let running_thread = PlacementSyncThread {
        running: true,
        status: "running".into(),
        latest_run_id: "run-3".into(),
        ..failed_delegate("run-2", now + 90)
    };
    let running_resp = client
        .sync_placement(
            "david-mb".into(),
            make_req(running_thread, vec![]),
            now + 400,
        )
        .await
        .expect("auto continued");
    assert!(running_resp.moves.is_empty());
    let rows = client
        .machine_placement_moves("david-mb".into(), 0)
        .await
        .expect("rows");
    assert_eq!(
        rows.iter()
            .find(|m| m.id == r2_id)
            .map(|m| m.state.as_str()),
        Some("continued")
    );

    // 4. run-3 fails at now+420 -> 3rd restart waits 15m (until now+1320).
    let resp3 = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-3", now + 420), vec![]),
            now + 1320,
        )
        .await
        .expect("attempt 3");
    assert_eq!(resp3.moves.len(), 1);
    let r3_id = resp3.moves[0].id.clone();

    // Ack attempt 3 and report run-4 failed at now+1350 -> cap (3/hour) exhausted!
    // Fire two concurrent syncs at once: only the sync whose conditional insert actually
    // recorded the `gave_up` row may emit `restart_gave_up`, preventing duplicate ClickHouse
    // events from racing syncs on the same replica.
    let (res_a, res_b) = tokio::join!(
        client.sync_placement(
            "david-mb".into(),
            make_req(
                failed_delegate("run-4", now + 1350),
                vec![PlacementMoveAck {
                    id: r3_id.clone(),
                    state: "continued".into(),
                    detail: String::new(),
                }],
            ),
            now + 1360,
        ),
        client.sync_placement(
            "david-mb".into(),
            make_req(
                failed_delegate("run-4", now + 1350),
                vec![PlacementMoveAck {
                    id: r3_id,
                    state: "continued".into(),
                    detail: String::new(),
                }],
            ),
            now + 1360,
        ),
    );
    let gave_up_a = res_a.expect("give up a");
    let gave_up_b = res_b.expect("give up b");
    assert!(gave_up_a.moves.is_empty());
    assert!(gave_up_b.moves.is_empty());
    assert_eq!(
        gave_up_a.restart_gave_up.len() + gave_up_b.restart_gave_up.len(),
        1,
        "concurrent gave_up syncs must emit restart_gave_up exactly once: a={:?}, b={:?}",
        gave_up_a.restart_gave_up,
        gave_up_b.restart_gave_up
    );
    let gave_up = if !gave_up_a.restart_gave_up.is_empty() {
        gave_up_a
    } else {
        gave_up_b
    };
    assert_eq!(gave_up.restart_gave_up[0].thread_id, "thr:child-1");

    // Appears in GET /v1/placement moves AND as an open DelegateRestartGaveUp alert.
    let view = client
        .placement_view("david-mb".into(), now + 1360)
        .await
        .expect("view");
    assert!(
        view.moves.iter().any(|m| {
            m.thread_id == "thr:child-1"
                && m.kind.as_deref() == Some(INSTRUCTION_KIND_RESTART)
                && m.state == "gave_up"
        }),
        "expected gave_up row in placement view: {:?}",
        view.moves
    );
    let open_alerts = client.list_alerts(AlertFilter::Open).await.expect("alerts");
    assert_eq!(open_alerts.len(), 1);
    assert_eq!(open_alerts[0].name, DELEGATE_RESTART_ALERT_NAME);
    assert_eq!(open_alerts[0].state, ALERT_OPEN);
    assert_eq!(open_alerts[0].host, "david-mb");

    // Syncing again later (even >1h later) never restarts run-4, does not re-emit
    // `restart_gave_up` (so ClickHouse cannot get duplicate rows across worker restarts),
    // and does not duplicate open alerts.
    let still_dead = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-4", now + 1350), vec![]),
            now + 1350 + 4000,
        )
        .await
        .expect("still dead");
    assert!(still_dead.moves.is_empty());
    assert!(still_dead.restart_gave_up.is_empty());
    assert_eq!(
        client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("open")
            .len(),
        1
    );

    // When the owner manually restarts or completes the delegate, the alert auto-resolves.
    let recovered = PlacementSyncThread {
        running: false,
        status: "completed".into(),
        latest_run_id: "run-5".into(),
        last_error_class: String::new(),
        last_error: String::new(),
        ..failed_delegate("run-4", now + 1350)
    };
    client
        .sync_placement("david-mb".into(), make_req(recovered, vec![]), now + 6000)
        .await
        .expect("recovered");
    assert!(
        client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("open")
            .is_empty()
    );
    let all_alerts = client.list_alerts(AlertFilter::All).await.expect("all");
    assert_eq!(all_alerts.len(), 1);
    assert_eq!(all_alerts[0].state, ALERT_RESOLVED);

    // A stale sync re-reporting the old gave_up run-4 must NOT resurrect the resolved episode.
    let stale_after_resolve = client
        .sync_placement(
            "david-mb".into(),
            make_req(failed_delegate("run-4", now + 1350), vec![]),
            now + 6100,
        )
        .await
        .expect("stale after resolve");
    assert!(stale_after_resolve.moves.is_empty());
    assert!(
        client
            .list_alerts(AlertFilter::Open)
            .await
            .expect("still resolved")
            .is_empty()
    );

    client.close().await.expect("close");
}

#[tokio::test]
async fn test_delegate_restart_drops_stale_open_restart_and_never_falls_back_to_idle_move() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 12, 1, 12, 0, 0).timestamp();
    let iso = |ts: i64| {
        DateTime::from_timestamp(ts, 0)
            .unwrap()
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };

    client
        .put_placement_profile(
            "coding".into(),
            PutPlacementProfileRequest {
                label: "Coding".into(),
                entries: vec![
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-david/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-1/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                ],
            },
            now,
        )
        .await
        .expect("profile");

    let exhausted_models = vec![
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-david/claude-opus-5-5".into(),
            label: "Opus · david".into(),
            driver: "claudeAgent".into(),
            provider: "Claude".into(),
            hidden: false,
            reasoning: None,
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 100.0,
                resets_at: iso(now + 3 * 3600),
            }),
            weekly: None,
        },
        PlacementSyncModel {
            instance_id: "claudeAgent".into(),
            model: "claude-1/claude-opus-5-5".into(),
            label: "Opus · 1".into(),
            driver: "claudeAgent".into(),
            provider: "Claude".into(),
            hidden: false,
            reasoning: None,
            blocked: None,
            session: Some(PlacementWindow {
                used_percent: 10.0,
                resets_at: iso(now + 3 * 3600),
            }),
            weekly: None,
        },
    ];

    // 1. A NotEligible stopped delegate (e.g. user-stopped or bare cancelled) on an exhausted
    //    account must NEVER fall through to an ordinary idle move/continuation.
    let stopped_delegate = PlacementSyncThread {
        thread_id: "thr:stopped-del".into(),
        title: "Stopped delegate".into(),
        profile: "coding".into(),
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        running: false,
        delegate: true,
        status: "failed".into(),
        latest_run_id: "run-stop".into(),
        latest_run_completed_at: iso(now),
        stop_requested: true,
        last_error_class: "usage_limit".into(),
        last_error: "5-hour usage limit reached".into(),
        ..PlacementSyncThread::default()
    };
    let bare_cancelled = PlacementSyncThread {
        thread_id: "thr:bare-cancel".into(),
        title: "Cancelled delegate".into(),
        profile: "coding".into(),
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        running: false,
        delegate: true,
        status: "cancelled".into(),
        latest_run_id: "run-cancel".into(),
        latest_run_completed_at: iso(now),
        ..PlacementSyncThread::default()
    };
    let resp = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: exhausted_models.clone(),
                threads: vec![stopped_delegate, bare_cancelled],
                moves: Vec::new(),
            },
            now + 120,
        )
        .await
        .expect("not eligible sync");
    assert!(
        resp.moves.is_empty(),
        "NotEligible stopped delegates must never receive idle moves: {:?}",
        resp.moves
    );

    // 2. An open `asked` restart is dropped on replay when the thread becomes ineligible
    //    (e.g. non-retryable billing error or source model changed) instead of re-emitted.
    let retryable = PlacementSyncThread {
        thread_id: "thr:replay".into(),
        title: "Replay check".into(),
        profile: "coding".into(),
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        running: false,
        delegate: true,
        status: "failed".into(),
        latest_run_id: "run-r1".into(),
        latest_run_completed_at: iso(now),
        last_error_class: "provider_error".into(),
        last_error: "HTTP 503".into(),
        ..PlacementSyncThread::default()
    };
    let asked = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: exhausted_models.clone(),
                threads: vec![retryable.clone()],
                moves: Vec::new(),
            },
            now + 60,
        )
        .await
        .expect("ask restart");
    assert_eq!(asked.moves.len(), 1);
    let asked_id = asked.moves[0].id.clone();

    let now_billing_error = PlacementSyncThread {
        last_error: "HTTP 402 Payment Required".into(),
        ..retryable
    };
    let dropped_resp = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: exhausted_models,
                threads: vec![now_billing_error],
                moves: Vec::new(),
            },
            now + 75,
        )
        .await
        .expect("drop ineligible replay");
    assert!(dropped_resp.moves.is_empty());
    let rows = client
        .machine_placement_moves("david-mb".into(), 0)
        .await
        .expect("rows");
    assert_eq!(
        rows.iter()
            .find(|m| m.id == asked_id)
            .map(|m| m.state.as_str()),
        Some("dropped")
    );

    // 3. When an open restart is dropped because its target turns exhausted, recovering
    //    capacity issues a fresh instruction ID (`|2`) rather than reusing the dropped ID
    //    (which `move_acks` would keep shadowed as `dropped`) and keeps it open on replay.
    let thr_recover = PlacementSyncThread {
        thread_id: "thr:recover".into(),
        title: "Recover after drop".into(),
        profile: "coding".into(),
        selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
        running: false,
        delegate: true,
        status: "failed".into(),
        latest_run_id: "run-rec-1".into(),
        latest_run_completed_at: iso(now),
        last_error_class: "provider_error".into(),
        last_error: "HTTP 503".into(),
        ..PlacementSyncThread::default()
    };
    let models_with_pct = |david_pct: f64, one_pct: f64| {
        vec![
            PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: "claude-david/claude-opus-5-5".into(),
                label: "Opus · david".into(),
                driver: "claudeAgent".into(),
                provider: "Claude".into(),
                hidden: false,
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: david_pct,
                    resets_at: iso(now + 4 * 3600),
                }),
                weekly: None,
            },
            PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: "claude-1/claude-opus-5-5".into(),
                label: "Opus · 1".into(),
                driver: "claudeAgent".into(),
                provider: "Claude".into(),
                hidden: false,
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: one_pct,
                    resets_at: iso(now + 4 * 3600),
                }),
                weekly: None,
            },
        ]
    };
    let first_ask = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: models_with_pct(100.0, 20.0),
                threads: vec![thr_recover.clone()],
                moves: Vec::new(),
            },
            now + 60,
        )
        .await
        .expect("first ask");
    assert_eq!(first_ask.moves.len(), 1);
    let first_id = first_ask.moves[0].id.clone();
    assert!(first_id.ends_with("|run-rec-1|1"), "{first_id}");

    // Target turns exhausted before T3 acks -> first instruction is dropped.
    let dropped_capacity = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: models_with_pct(100.0, 100.0),
                threads: vec![thr_recover.clone()],
                moves: Vec::new(),
            },
            now + 75,
        )
        .await
        .expect("drop on exhausted target");
    assert!(dropped_capacity.moves.is_empty());

    // Capacity recovers within 60s -> Prism emits a NEW seq=2 ID, not shadowed by dropped seq=1.
    let recovered_ask = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: models_with_pct(100.0, 10.0),
                threads: vec![thr_recover.clone()],
                moves: Vec::new(),
            },
            now + 90,
        )
        .await
        .expect("recovered ask");
    assert_eq!(recovered_ask.moves.len(), 1);
    let second_id = recovered_ask.moves[0].id.clone();
    assert_ne!(second_id, first_id);
    assert!(second_id.ends_with("|run-rec-1|2"), "{second_id}");
    assert!(
        recovered_ask.moves[0].reason.contains("attempt 1 of 3"),
        "dropped instruction must not consume retry budget: {}",
        recovered_ask.moves[0].reason
    );

    // Replaying on the next sync keeps seq=2 open (not dropped as a lost race against seq=1).
    let replay_second = client
        .sync_placement(
            "david-mb".into(),
            PlacementSyncRequest {
                v: 1,
                environment_id: "env-mb".into(),
                models: models_with_pct(100.0, 10.0),
                threads: vec![thr_recover],
                moves: Vec::new(),
            },
            now + 100,
        )
        .await
        .expect("replay seq=2");
    assert_eq!(replay_second.moves.len(), 1);
    assert_eq!(replay_second.moves[0].id, second_id);

    client.close().await.expect("close");
}

#[tokio::test]
async fn test_delegate_restart_usage_limit_failover_and_old_client_compat() {
    let dir = tempfile::tempdir().expect("tempdir");
    let client = PrismClient::open_or_create(dir.path().display().to_string(), None)
        .await
        .expect("open_or_create");
    let now = utc_dt(2026, 12, 1, 12, 0, 0).timestamp();
    let iso = |ts: i64| {
        DateTime::from_timestamp(ts, 0)
            .unwrap()
            .to_rfc3339_opts(chrono::SecondsFormat::Secs, true)
    };

    client
        .put_placement_profile(
            "coding".into(),
            PutPlacementProfileRequest {
                label: "Coding".into(),
                entries: vec![
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-david/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                    PutPlacementEntryInput {
                        instance_id: "claudeAgent".into(),
                        model: "claude-1/claude-opus-5-5".into(),
                        reasoning: String::new(),
                        enabled: true,
                        session_share_of_weekly: None,
                    },
                ],
            },
            now,
        )
        .await
        .expect("profile");

    // Old T3 payload omitting all new optional fields still deserializes and produces no restarts.
    let legacy_json = serde_json::json!({
        "v": 1,
        "environmentId": "env-legacy",
        "models": [{
            "instanceId": "claudeAgent",
            "model": "claude-david/claude-opus-5-5",
            "label": "Opus · david",
            "blocked": null,
            "session": {"usedPercent": 10.0}
        }],
        "threads": [{
            "threadId": "thr-legacy",
            "title": "Legacy",
            "profile": "coding",
            "selection": {"instanceId": "claudeAgent", "model": "claude-david/claude-opus-5-5"},
            "running": false
        }]
    });
    let legacy_req: PlacementSyncRequest = serde_json::from_value(legacy_json).expect("legacy req");
    let legacy_resp = client
        .sync_placement("legacy-host".into(), legacy_req, now)
        .await
        .expect("legacy sync");
    assert!(legacy_resp.moves.is_empty());

    // Usage-limited delegate with far reset fails over to claude-1 and does not get stolen by idle move.
    let req = PlacementSyncRequest {
        v: 1,
        environment_id: "env-mb".into(),
        models: vec![
            PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: "claude-david/claude-opus-5-5".into(),
                label: "Opus · david".into(),
                driver: "claudeAgent".into(),
                provider: "Claude".into(),
                hidden: false,
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 100.0,
                    resets_at: iso(now + 3 * 3600),
                }),
                weekly: None,
            },
            PlacementSyncModel {
                instance_id: "claudeAgent".into(),
                model: "claude-1/claude-opus-5-5".into(),
                label: "Opus · 1".into(),
                driver: "claudeAgent".into(),
                provider: "Claude".into(),
                hidden: false,
                reasoning: None,
                blocked: None,
                session: Some(PlacementWindow {
                    used_percent: 15.0,
                    resets_at: iso(now + 3 * 3600),
                }),
                weekly: None,
            },
        ],
        threads: vec![PlacementSyncThread {
            thread_id: "thr:limited-del".into(),
            title: "Limited delegate".into(),
            profile: "coding".into(),
            selection: sel("claudeAgent", "claude-david/claude-opus-5-5"),
            running: false,
            delegate: true,
            status: "failed".into(),
            latest_run_id: "run-lim".into(),
            latest_run_completed_at: iso(now),
            last_error_class: "usage_limit".into(),
            last_error: "5-hour usage limit reached".into(),
            usage_limit_reset_at: iso(now + 3 * 3600),
            ..PlacementSyncThread::default()
        }],
        moves: Vec::new(),
    };

    // During backoff (+10s), idle move must NOT emit a normal move on this stopped delegate.
    let early = client
        .sync_placement("david-mb".into(), req.clone(), now + 10)
        .await
        .expect("early");
    assert!(early.moves.is_empty());

    // At +60s, Prism emits a `kind: "restart"` moving to claude-1.
    let restart = client
        .sync_placement("david-mb".into(), req, now + 60)
        .await
        .expect("restart");
    assert_eq!(restart.moves.len(), 1);
    assert_eq!(
        restart.moves[0].kind.as_deref(),
        Some(INSTRUCTION_KIND_RESTART)
    );
    assert_eq!(restart.moves[0].from.model, "claude-david/claude-opus-5-5");
    assert_eq!(restart.moves[0].to.model, "claude-1/claude-opus-5-5");
    assert!(
        restart.moves[0]
            .prompt
            .as_deref()
            .unwrap_or("")
            .contains("claude-1/claude-opus-5-5")
    );

    client.close().await.expect("close");
}
