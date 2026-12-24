//! The example automations (examples/automations/) end to end: the leader's
//! real schedule, store and approvals against a gateway that answers from the
//! fixtures and records every call. Nothing here reaches an account.

use super::actions::{self, Fixtures, preview};
use super::runtime::{Host, RunInput, RunOutput};
use super::{deliver, run_script, tick};
use crate::config::Config;
use crate::leader::LeaderWork;
use crate::t3::Secrets;
use crate::testutil::{FakeNtfy, serve};
use axum::{Json, Router, extract::State, http::StatusCode, response::IntoResponse, routing::post};
use rocky_prism::{Access, PrismClient, SubscriptionActionRow, SubscriptionRow};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex};

/// Sunday 10 January 2027, 17:05 in Vienna.
const SUNDAY: i64 = 1_799_597_100;
/// Monday 11 January 2027, 09:00 in Vienna.
const MONDAY_9: i64 = 1_799_654_400;
/// Tuesday 12 January 2027, 20:00 in Vienna: 3:59 h before 23:59.
const TUESDAY_20: i64 = 1_799_780_400;
/// The tools the gateway lists as read-only.
const READS: [&str; 6] = [
    "timetable__lessons",
    "google__get_events",
    "oebb__search_connections",
    "google__list_tasks",
    "hub__moodle_assignments",
    "matrix__read_recent_messages",
];

fn example(name: &str) -> String {
    let path = format!(
        "{}/../examples/automations/school/{name}",
        env!("CARGO_MANIFEST_DIR")
    );
    std::fs::read_to_string(&path).unwrap_or_else(|e| panic!("{path}: {e}"))
}

fn example_json(name: &str) -> Value {
    serde_json::from_str(&example(name)).expect("json")
}

fn fixtures(name: &str) -> Fixtures {
    serde_json::from_value(example_json(&format!("fixtures/{name}.json"))).expect("fixtures")
}

/// The gateway: `fixtures` answer, `down` tools answer HTTP 502.
#[derive(Clone, Default)]
struct Gateway {
    fixtures: Arc<Mutex<Fixtures>>,
    down: Arc<Mutex<Vec<String>>>,
    calls: Arc<Mutex<Vec<(String, Value)>>>,
    /// What the text model was given to go by.
    texts: Arc<Mutex<Vec<String>>>,
}

impl Gateway {
    async fn start(&self) -> String {
        let app = Router::new()
            .route("/mcp", post(answer))
            .route("/v1/chat/completions", post(write))
            .with_state(self.clone());
        serve(app).await
    }

    fn answers(&self, tool: &str, result: Value) {
        let case = serde_json::from_value(json!([{ "result": result }])).unwrap();
        self.fixtures
            .lock()
            .unwrap()
            .tools
            .insert(tool.into(), case);
    }

    /// The calls that weren't reads.
    fn writes(&self) -> Vec<(String, Value)> {
        let calls = self.calls.lock().unwrap();
        calls
            .iter()
            .filter(|(t, _)| !READS.contains(&t.as_str()))
            .cloned()
            .collect()
    }
}

async fn answer(
    State(g): State<Gateway>,
    headers: axum::http::HeaderMap,
    Json(body): Json<Value>,
) -> axum::response::Response {
    assert_eq!(headers["authorization"], "Bearer gateway-key");
    let tool = body["params"]["name"]
        .as_str()
        .unwrap_or_default()
        .to_string();
    assert_eq!(headers["mcp-name"], tool.as_str());
    let arguments = body["params"]["arguments"].clone();
    g.calls
        .lock()
        .unwrap()
        .push((tool.clone(), arguments.clone()));
    if g.down.lock().unwrap().contains(&tool) {
        return StatusCode::BAD_GATEWAY.into_response();
    }
    let result = match g.fixtures.lock().unwrap().tool(&tool, &arguments) {
        Ok(Value::String(text)) => json!({"content": [{"type": "text", "text": text}]}),
        Ok(value) => json!({"content": [], "structuredContent": value}),
        Err(err) => json!({"content": [{"type": "text", "text": err}], "isError": true}),
    };
    Json(json!({"jsonrpc": "2.0", "id": body["id"], "result": result})).into_response()
}

/// The text model: the fixtures' `write`.
async fn write(State(g): State<Gateway>, Json(body): Json<Value>) -> axum::response::Response {
    let said = |i: usize| body["messages"][i]["content"].as_str().unwrap().to_string();
    g.texts.lock().unwrap().push(said(1));
    let f = g.fixtures.lock().unwrap().clone();
    match Host::write(&f, &said(0), &said(1), std::time::Instant::now()) {
        Ok(text) => Json(json!({"choices": [{"message": {"role": "assistant", "content": text}}]}))
            .into_response(),
        Err(_) => StatusCode::BAD_GATEWAY.into_response(),
    }
}

struct Rig {
    client: Arc<PrismClient>,
    gateway: Gateway,
    ntfy: FakeNtfy,
    clock: Arc<AtomicI64>,
    work: LeaderWork,
    sub: SubscriptionRow,
    _dir: tempfile::TempDir,
}

impl Rig {
    /// The example `name`, saved but with nothing allowed yet.
    async fn new(name: &str, now: i64) -> Self {
        let dir = tempfile::tempdir().expect("tempdir");
        let client = Arc::new(
            PrismClient::open_or_create(dir.path().display().to_string(), None)
                .await
                .expect("open"),
        );
        let ntfy = FakeNtfy::default();
        let gateway = Gateway {
            fixtures: Arc::new(Mutex::new(fixtures(name))),
            ..Default::default()
        };
        gateway.answers("google__manage_event", json!("Successfully created event."));
        gateway.answers("matrix__send_text_message", json!({"event_id": "$m1"}));
        gateway.answers("google__manage_task", json!({"task": {"id": "t-new"}}));
        let url = gateway.start().await;
        let cfg = json!({
            "text_generation": {"url": format!("{url}/v1"), "model": "small"},
            "push": {"url": serve(ntfy.router()).await, "topic": "prism-test"},
            "tool_gateway": {"url": format!("{url}/mcp"), "secret": "GATEWAY", "read_tools": READS},
        });
        let secrets: Secrets = Arc::new(|name: &str| match name {
            "PRISM_PUSH_TOKEN" => Some("push-token".into()),
            "GATEWAY" => Some("gateway-key".into()),
            _ => None,
        });
        let cfg = Arc::new(Config::parse(&cfg.to_string()).expect("config"));
        let mut work = LeaderWork::new(Arc::clone(&client), cfg, "prism-worker-0".into(), secrets);
        let clock = Arc::new(AtomicI64::new(now));
        let c = Arc::clone(&clock);
        work.now = Arc::new(move || c.load(Ordering::SeqCst));

        let spec = example_json(&format!("{name}.json"));
        let text = |key: &str| spec[key].as_str().unwrap().to_string();
        let mut sub = SubscriptionRow {
            id: name.into(),
            title: text("title"),
            description: text("description"),
            script: example(&format!("{name}.js")),
            schedule: text("schedule"),
            timezone: text("timezone"),
            enabled: true,
            created_at: now,
            updated_at: now,
            ..Default::default()
        };
        rocky_prism::check_subscription(&mut sub).expect("a valid subscription");
        client.put_subscription(&sub).await.expect("save");
        let access: Vec<Access> = serde_json::from_value(spec["access"].clone()).expect("access");
        client
            .put_subscription_options(name, Some(spec["config"].clone()), Some(access), now)
            .await
            .expect("options");
        Self {
            client,
            gateway,
            ntfy,
            clock,
            work,
            sub,
            _dir: dir,
        }
    }

    fn now(&self) -> i64 {
        self.clock.load(Ordering::SeqCst)
    }

    fn at(&self, t: i64) {
        self.clock.store(t, Ordering::SeqCst);
    }

    /// The owner allows exactly the access `what` picks.
    async fn allow(&self, what: impl Fn(&Access) -> bool) {
        let options = self
            .client
            .subscription_options()
            .await
            .unwrap()
            .remove(&self.sub.id)
            .unwrap();
        let ids: Vec<String> = options
            .access
            .iter()
            .filter(|a| what(a))
            .map(Access::id)
            .collect();
        let digest = options.digest(&self.sub.script);
        self.client
            .allow_subscription_access(&self.sub.id, &ids, &digest, self.now())
            .await
            .expect("allow");
    }

    async fn allow_reads(&self) {
        self.allow(|a| a.kind == "read").await;
    }

    /// Runs it now, then does what is due; its last error.
    async fn run(&mut self) -> String {
        let states = self.client.subscription_states().await.unwrap();
        let runs = states.get(&self.sub.id).map_or(0, |s| s.runs);
        // Only a request later than the last one asks for another run.
        self.sub.run_requested_at = self.now().max(self.sub.run_requested_at + 1);
        self.client.put_subscription(&self.sub).await.unwrap();
        tick(&self.work).await.expect("tick");
        self.apply().await;
        let state = self
            .client
            .subscription_states()
            .await
            .unwrap()
            .remove(&self.sub.id)
            .unwrap();
        assert_eq!(state.runs, runs + 1, "it ran");
        state.last_error
    }

    async fn apply(&self) {
        actions::apply(&self.work).await.expect("apply");
        while actions::call_due(&self.work).await.expect("call") > 0 {}
        deliver(&self.work, self.now()).await.expect("deliver");
    }

    async fn actions(&self) -> BTreeMap<String, SubscriptionActionRow> {
        let mut all = self
            .client
            .actions_of_subscription(&self.sub.id)
            .await
            .unwrap();
        all.retain(|k, _| !k.starts_with("notify:"));
        all
    }

    async fn states(&self) -> Vec<String> {
        self.actions()
            .await
            .iter()
            .map(|(k, a)| format!("{k} {}", a.state))
            .collect()
    }

    async fn approve(&self, keys: &[&str]) {
        let all = self.actions().await;
        let approve: Vec<_> = keys
            .iter()
            .map(|k| (all[*k].id.clone(), all[*k].revision.clone()))
            .collect();
        let d = self
            .client
            .decide_subscription_actions(&approve, &[], "phone", self.now())
            .await
            .unwrap();
        assert_eq!((d.approved.len(), d.changed.len()), (keys.len(), 0));
    }

    /// `urgency title` of every notification pushed so far.
    fn pushed(&self) -> Vec<String> {
        let posts = self.ntfy.posts.lock().unwrap();
        posts
            .iter()
            .map(|(_, body)| {
                serde_json::from_str::<Value>(body["message"].as_str().unwrap()).unwrap()
            })
            .map(|m| {
                format!(
                    "{} {}",
                    m["urgency"].as_str().unwrap(),
                    m["title"].as_str().unwrap()
                )
            })
            .collect()
    }

    fn change_lessons(&self, change: impl Fn(&mut Value)) {
        let mut f = self.gateway.fixtures.lock().unwrap();
        change(&mut f.tools.get_mut("timetable__lessons").unwrap()[0].result);
    }
}

#[tokio::test]
async fn the_week_is_previewed_and_nothing_is_done() {
    let spec = example_json("week.json");
    let input = RunInput {
        script: example("week.js"),
        now: SUNDAY,
        config: spec["config"].clone(),
        timezone: "Europe/Vienna".into(),
        ..Default::default()
    };
    let out = run_script(input, Arc::new(fixtures("week"))).await;
    assert!(out.ok, "{}", out.error);
    let shown = preview(&out, &BTreeMap::new(), &[], SUNDAY);
    let lines: Vec<String> = shown["actions"]
        .as_array()
        .unwrap()
        .iter()
        .map(|a| {
            format!(
                "{} | {} | {}",
                a["key"].as_str().unwrap(),
                a["title"].as_str().unwrap(),
                a["outcome"].as_str().unwrap()
            )
        })
        .collect();
    assert_eq!(
        lines,
        [
            // The latest bus that is there ten minutes early, the first one home.
            "bus:2027-01-11:out:07:04 | 2027-01-11 07:04: Bus 311 to School stop | asks",
            "alarm:2027-01-11 | Get up: Bus 311 at 07:04 | asks",
            "bus:2027-01-11:back:12:18 | 2027-01-11 12:18: Bus 311 to Home stop | asks",
            "bus:2027-01-12:out:08:34 | 2027-01-12 08:34: Bus 311 to School stop | asks",
            "alarm:2027-01-12 | Get up: Bus 311 at 08:34 | asks",
            "bus:2027-01-12:back:12:48 | 2027-01-12 12:48: Bus 311 to Home stop | asks",
            // Wednesday is online, Thursday a ride with Alex (Tuesday's was cancelled).
            "bus:2027-01-15:out:12:04 | 2027-01-15 12:04: Bus 311 to School stop | asks",
            "alarm:2027-01-15 | Get up: Bus 311 at 12:04 | asks",
            // IoT is Tuesday's only class on site. Monday has another, and
            // that IoT is on two days of the week doesn't matter.
            "online:2027-01-12 | Ask whether IoT on 2027-01-12 can be online | asks",
            // Within 14 days; the exam on the 27th isn't.
            "study:ex1 | To-do: study for Networks | asks",
        ]
    );
    let alarm = &shown["actions"][1];
    // 06:04, an hour before the bus.
    assert_eq!(alarm["at"], json!(1_799_643_840));
    assert_eq!(shown["actions"][8]["at"], json!(MONDAY_9));
    assert_eq!(out.notifications.len(), 1);
    assert_eq!(
        out.notifications[0].title,
        "No bus home found for 2027-01-15"
    );
}

/// The school's export in a calendar, and no buses: what else the week needs
/// still works.
#[tokio::test]
async fn the_timetable_can_come_from_a_calendar() {
    let mut config = example_json("week.json")["config"].clone();
    config.as_object_mut().unwrap().remove("transit");
    config["timetable"] = json!({
        "calendar": "timetable@calendar.example", "days": 60, "maxAgeHours": 48, "updated": "Stand:",
        "ignore": "^Termintyp: (Vortrag|Besprechung)", "online": "^Raum: Online", "exam": "klausur|prüfung",
    });
    config["askOnline"]["subject"] = json!("^Internet of Things$");
    config["askOnline"]["tool"] = json!("matrix__send_text_message");
    config["askOnline"]["arguments"] = json!({"room_id": "!teacher:example.org"});
    config["askOnline"]["textArgument"] = json!("body");
    config["askOnline"]["text"] = json!("{subject} am {day}.{month}.{year} um {time} {unknown}");
    let run = |change: fn(String) -> String| {
        let mut f = fixtures("calendar");
        let answer = &mut f.tools.get_mut("google__get_events").unwrap()[0].result;
        *answer = json!(change(answer.as_str().unwrap().to_string()));
        let input = RunInput {
            script: example("week.js"),
            now: SUNDAY,
            config: config.clone(),
            timezone: "Europe/Vienna".into(),
            ..Default::default()
        };
        run_script(input, Arc::new(f))
    };

    let out = run(|text| text).await;
    assert!(out.ok, "{}", out.error);
    let shown = preview(&out, &BTreeMap::new(), &[], SUNDAY);
    let actions = shown["actions"].as_array().unwrap();
    let keys: Vec<&str> = actions.iter().map(|a| a["key"].as_str().unwrap()).collect();
    // Tuesday's other class is online and the talk is optional. Monday has
    // two on site, and Wednesday's is cancelled.
    assert_eq!(keys, ["online:2027-01-12", "study:Electronics 2027-01-20"]);
    assert_eq!(actions[0]["tool"], "matrix__send_text_message");
    assert_eq!(
        actions[0]["arguments"],
        json!({
            "room_id": "!teacher:example.org",
            "body": "Internet of Things am 12.01.2027 um 09:50 {unknown}",
        })
    );
    assert_eq!(actions[0]["at"], json!(MONDAY_9));

    // An export that stopped, one that doesn't say when it was made, an
    // answer cut short and one with another page.
    for (change, why) in [
        (
            (|t| t.replace("Stand: 10.", "Stand: 07.")) as fn(String) -> String,
            "The timetable is stale",
        ),
        (
            |t| t.replace("Stand:", "Version:"),
            "The timetable doesn't say how old it is",
        ),
        (
            |t| t.replace("retrieved 7", "retrieved 8"),
            "The calendar's answer wasn't readable",
        ),
        (
            |t| t + "\n\nNext page token: abc",
            "more matching events than fit",
        ),
    ] {
        let out = run(change).await;
        assert!(!out.ok && out.error.contains(why), "{why}: {}", out.error);
        assert!(out.actions.is_empty());
    }
}

/// Days far off are asked about again only after `refreshHours`, and a day
/// the bus timetable doesn't cover isn't one without buses.
#[tokio::test]
async fn far_days_are_asked_about_less_often() {
    let mut config = example_json("week.json")["config"].clone();
    config["transit"]["refreshHours"] = json!(12);
    let mut answers = fixtures("week");
    let buses = answers.tools.get_mut("oebb__search_connections").unwrap();
    let friday = buses
        .iter_mut()
        .find(|c| c.arguments.get("arrive_by") == Some(&json!("2027-01-15T12:50:00+01:00")))
        .unwrap();
    friday.result = json!({"status": "outside_timetable", "timetable": {"last_day": "2027-01-14"}});
    let run = |now: i64, state_json: &str, answers: Fixtures| {
        let input = RunInput {
            script: example("week.js"),
            now,
            state_json: state_json.into(),
            config: config.clone(),
            timezone: "Europe/Vienna".into(),
            ..Default::default()
        };
        run_script(input, Arc::new(answers))
    };
    let first = run(SUNDAY, "{}", answers.clone()).await;
    assert!(first.ok, "{}", first.error);
    let bodies: Vec<&str> = first
        .notifications
        .iter()
        .map(|n| n.body.as_str())
        .collect();
    assert_eq!(
        bodies,
        [
            "The bus timetable doesn't cover that day yet. Networks starts at 13:00.",
            "Nothing suitable runs. Networks ends at 15:30.",
        ]
    );

    // Only tomorrow's buses answer now: an hour later nothing else is asked.
    let mut tomorrow = answers.clone();
    tomorrow
        .tools
        .get_mut("oebb__search_connections")
        .unwrap()
        .truncate(2);
    let second = run(SUNDAY + 3600, &first.state_json, tomorrow.clone()).await;
    assert!(second.ok, "{}", second.error);
    let keys = |o: &RunOutput| o.actions.iter().map(|a| a.key.clone()).collect::<Vec<_>>();
    assert_eq!(keys(&second), keys(&first));
    let later = run(SUNDAY + 12 * 3600, &second.state_json, tomorrow).await;
    assert!(later.error.contains("no case for"), "{}", later.error);
}

#[tokio::test]
async fn approved_entries_and_alarms_are_applied_once_and_nothing_else() {
    let mut r = Rig::new("week", SUNDAY).await;
    // Not even reading, before the owner allows it.
    assert!(
        r.run()
            .await
            .contains("the owner hasn't allowed this subscription to read with it")
    );
    assert!(r.gateway.calls.lock().unwrap().is_empty());

    r.allow_reads().await;
    assert_eq!(r.run().await, "");
    let all = r.actions().await;
    assert_eq!(all.len(), 10);
    assert!(all.values().all(|a| a.state == "pending"));
    assert!(r.gateway.writes().is_empty());
    assert_eq!(
        r.pushed(),
        [
            "normal No bus home found for 2027-01-15",
            "normal School week: 10 actions to approve"
        ]
    );

    // An hour later nothing changed: nobody is asked or told again.
    r.at(SUNDAY + 3600);
    assert_eq!(r.run().await, "");
    assert_eq!(r.pushed().len(), 2);

    r.approve(&["bus:2027-01-11:out:07:04", "alarm:2027-01-11"])
        .await;
    let dismissed = all["bus:2027-01-11:back:12:18"].id.clone();
    r.client
        .decide_subscription_actions(&[], &[dismissed], "phone", r.now())
        .await
        .unwrap();
    r.apply().await;
    r.apply().await;
    r.run().await;
    let writes = r.gateway.writes();
    assert_eq!(writes.len(), 1, "{writes:?}");
    assert_eq!(writes[0].0, "google__manage_event");
    assert_eq!(writes[0].1["start_time"], "2027-01-11T07:04:00+01:00");
    assert_eq!(writes[0].1["send_updates"], "none");
    let after = r.actions().await;
    let state = |k: &str| after[k].state.as_str();
    assert_eq!(state("bus:2027-01-11:out:07:04"), "applied");
    assert_eq!(state("bus:2027-01-11:back:12:18"), "dismissed");
    assert_eq!(state("alarm:2027-01-11"), "approved");

    // The alarm rings at its time, through Prism's Ring, once.
    let alarm = after["alarm:2027-01-11"].action.at;
    r.at(alarm - 1);
    r.apply().await;
    assert_eq!(r.pushed().len(), 2);
    r.at(alarm);
    r.apply().await;
    r.at(alarm + 1);
    r.apply().await;
    assert_eq!(r.pushed()[2..], ["ring Get up: Bus 311 at 07:04"]);
}

#[tokio::test]
async fn a_plan_that_changed_is_withdrawn_or_asked_again() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow_reads().await;
    r.run().await;
    r.approve(&[
        "alarm:2027-01-11",
        "bus:2027-01-11:out:07:04",
        "alarm:2027-01-12",
        "online:2027-01-12",
    ])
    .await;
    r.apply().await;

    // Monday goes online after its bus is in the calendar; Tuesday's bus is earlier.
    r.change_lessons(|t| {
        for l in t["lessons"].as_array_mut().unwrap() {
            if l["start"].as_str().unwrap().starts_with("2027-01-11") {
                l["mode"] = json!("online");
            }
        }
    });
    {
        let mut f = r.gateway.fixtures.lock().unwrap();
        let tuesday =
            &mut f.tools.get_mut("oebb__search_connections").unwrap()[2].result["connections"][0];
        tuesday["departure"]["planned"] = json!("2027-01-12T08:14:00+01:00");
    }
    r.at(SUNDAY + 3600);
    assert_eq!(r.run().await, "");
    let after = r.actions().await;
    assert_eq!(after["alarm:2027-01-11"].state, "withdrawn");
    assert_eq!(after["bus:2027-01-12:out:08:34"].state, "withdrawn");
    assert_eq!(after["bus:2027-01-12:out:08:14"].state, "pending");
    // The approval was for 07:34; 07:14 needs its own.
    assert_eq!(after["alarm:2027-01-12"].state, "pending");
    let pushed = r.pushed();
    assert!(
        pushed.contains(&"normal The bus entry on 2027-01-11 no longer fits".to_string()),
        "{pushed:?}"
    );
    assert_eq!(
        pushed.last().unwrap(),
        "normal School week: 2 actions to approve"
    );
    r.at(1_799_643_840);
    r.apply().await;
    assert!(!r.pushed().iter().any(|p| p.starts_with("ring")));

    // The class to ask about goes online by itself before the message is due.
    r.change_lessons(|t| {
        t["lessons"]
            .as_array_mut()
            .unwrap()
            .retain(|l| l["subject"] != "IoT")
    });
    r.run().await;
    r.at(MONDAY_9);
    r.apply().await;
    assert!(
        !r.gateway
            .writes()
            .iter()
            .any(|(t, _)| t == "matrix__send_text_message")
    );
}

#[tokio::test]
async fn stale_or_missing_data_changes_nothing() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow(|_| true).await;
    r.run().await;
    let writes = r.gateway.writes().len();
    assert_eq!(r.actions().await["online:2027-01-12"].state, "approved");

    for (change, why) in [
        (
            json!({"generatedAt": "2027-01-08T08:00:00+01:00"}),
            "The timetable is stale",
        ),
        (
            json!({"generatedAt": null}),
            "The timetable doesn't say how old it is",
        ),
        (
            json!({"coversUntil": "2027-01-15"}),
            "doesn't cover next week",
        ),
        (
            json!({"lessons": [{"subject": "IoT", "start": "2027-01-12T09:50"}]}),
            "doesn't say whether it is in person",
        ),
    ] {
        let was = r.gateway.fixtures.lock().unwrap().clone();
        r.change_lessons(|t| {
            for (k, v) in change.as_object().unwrap() {
                t[k] = v.clone();
            }
        });
        // Past the time of the message nobody looked at: it stays here.
        r.at(MONDAY_9 + 60);
        let error = r.run().await;
        assert!(error.contains(why), "{error}");
        assert_eq!(r.gateway.writes().len(), writes);
        assert!(
            r.states()
                .await
                .contains(&"online:2027-01-12 approved".to_string())
        );
        *r.gateway.fixtures.lock().unwrap() = was;
        r.at(SUNDAY);
    }
    // The gateway answers with an error.
    let before = r.states().await;
    r.gateway
        .down
        .lock()
        .unwrap()
        .push("oebb__search_connections".into());
    assert!(
        r.run()
            .await
            .contains("tools.read oebb__search_connections: The tool gateway answered HTTP 502")
    );
    assert_eq!(r.states().await, before);

    // Current again: it goes out.
    r.gateway.down.lock().unwrap().clear();
    r.at(MONDAY_9);
    assert_eq!(r.run().await, "");
    let sent: Vec<_> = r
        .gateway
        .writes()
        .into_iter()
        .filter(|(t, _)| t == "matrix__send_text_message")
        .collect();
    assert_eq!(sent.len(), 1);
    assert_eq!(sent[0].1["room_id"], "!iot-teacher:school.example");
    assert!(
        sent[0].1["body"]
            .as_str()
            .unwrap()
            .contains("IoT on 2027-01-12 at 09:50 is my only class on site")
    );
}

#[tokio::test]
async fn an_opt_in_is_scoped_and_ends_with_a_change() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow(|a| a.kind == "read" || a.tool == "google__manage_task")
        .await;
    r.run().await;
    // Only the to-do went ahead.
    let writes = r.gateway.writes();
    assert_eq!(writes.len(), 1);
    assert_eq!(
        writes[0],
        (
            "google__manage_task".into(),
            json!({
                "action": "create", "task_list_id": "school-list", "title": "Study for Networks", "notes": "exam ex1", "due": "2027-01-22"
            })
        )
    );
    let all = r.actions().await;
    assert!(all["study:ex1"].automatic());
    assert_eq!(all["study:ex1"].result, json!({"task": {"id": "t-new"}}));
    assert_eq!(all.values().filter(|a| a.state == "pending").count(), 9);

    // Someone changes whom the message goes to: every opt-in is gone, reading too.
    r.allow(|_| true).await;
    r.run().await;
    assert_eq!(r.actions().await["online:2027-01-12"].state, "approved");
    let mut config = example_json("week.json")["config"].clone();
    config["askOnline"]["arguments"]["room_id"] = json!("!someone:else.example");
    r.client
        .put_subscription_options("week", Some(config), None, r.now())
        .await
        .unwrap();
    // The owner hears of it at once, not when the alarm should have rung.
    let before = r.pushed().len();
    r.apply().await;
    let all = r.actions().await;
    assert_eq!(all["online:2027-01-12"].state, "pending");
    assert_eq!(all["alarm:2027-01-11"].state, "pending");
    let asked = r.pushed().split_off(before);
    assert_eq!(asked.len(), 1, "{asked:?}");
    assert!(asked[0].ends_with("actions to approve"), "{asked:?}");
    r.at(MONDAY_9);
    r.apply().await;
    assert!(
        !r.gateway
            .writes()
            .iter()
            .any(|(t, _)| t == "matrix__send_text_message")
    );
    assert!(r.run().await.contains("hasn't allowed"));
}

#[tokio::test]
async fn the_phone_rings_only_for_what_is_surely_missing() {
    let mut r = Rig::new("coursework", TUESDAY_20 - 120).await;
    r.allow_reads().await;
    r.run().await;
    // More than four hours before: to-dos are proposed, nothing rings. The
    // reading log has one already, the quiz notes are handed in.
    assert_eq!(
        r.states().await,
        [
            "todo:1 pending",
            "todo:2 pending",
            "todo:5 pending",
            "todo:6 pending",
            "todo:7 pending",
            "todo:8 pending"
        ]
    );
    assert_eq!(r.pushed(), ["normal Coursework: 6 actions to approve"]);

    r.at(TUESDAY_20);
    assert_eq!(r.run().await, "");
    r.at(TUESDAY_20 + 600);
    r.run().await;
    let mut pushed = r.pushed().split_off(1);
    pushed.sort();
    assert_eq!(
        pushed,
        [
            // Moodle doesn't say. The class demo isn't handed in there at all.
            "normal Is Field notes handed in?",
            "ring Not handed in: Lab safety form",
            "ring Not handed in: Reading log",
            "ring Not handed in: Sensor report",
        ]
    );
    assert!(r.gateway.writes().is_empty());
}

#[tokio::test]
async fn nothing_rings_when_moodle_does_not_answer() {
    let mut r = Rig::new("coursework", TUESDAY_20).await;
    r.allow_reads().await;
    r.gateway
        .down
        .lock()
        .unwrap()
        .push("hub__moodle_assignments".into());
    assert!(r.run().await.contains("HTTP 502"));
    assert!(r.pushed().is_empty() && r.actions().await.is_empty());
}

#[tokio::test]
async fn without_to_dos_the_ring_needs_only_moodle() {
    let mut r = Rig::new("coursework", TUESDAY_20).await;
    r.gateway
        .down
        .lock()
        .unwrap()
        .push("google__list_tasks".into());
    r.allow_reads().await;
    assert!(r.run().await.contains("tools.read google__list_tasks"));
    assert!(r.pushed().is_empty());

    let mut config = example_json("coursework.json")["config"].clone();
    config.as_object_mut().unwrap().remove("todo");
    r.client
        .put_subscription_options("coursework", Some(config), None, r.now())
        .await
        .unwrap();
    r.allow_reads().await;
    assert_eq!(r.run().await, "");
    assert_eq!(
        r.pushed().iter().filter(|p| p.starts_with("ring ")).count(),
        3
    );
    assert!(r.actions().await.is_empty());
}

#[tokio::test]
async fn a_handed_in_assignment_ticks_off_its_to_do() {
    let mut r = Rig::new("coursework", TUESDAY_20 - 3600).await;
    r.allow(|a| a.kind == "read" || a.tool == "google__manage_task")
        .await;
    r.run().await;
    assert_eq!(r.actions().await["todo:1"].state, "applied");
    let created = r.gateway.writes().len();
    assert_eq!(created, 6);

    // It is in the list now, renamed by hand, and Moodle has the report. One
    // for another assignment has a URL that begins like the reading log's.
    r.gateway.answers(
        "google__list_tasks",
        json!({"next_page_token": null, "tasks": [
            {"id": "t-other", "title": "Essay", "notes": "https://moodle.example/mod/assign/view.php?id=10040", "completed": false},
            {"id": "t-new", "title": "Report!", "notes": "", "completed": false},
            {"id": "t-log", "title": "IoT reading log", "notes": "", "completed": false}
        ]}),
    );
    {
        let mut f = r.gateway.fixtures.lock().unwrap();
        let answer = &mut f.tools.get_mut("hub__moodle_assignments").unwrap()[0].result;
        for a in answer["assignments"].as_array_mut().unwrap() {
            // The reading log's to-do is the owner's own: not linked, left alone.
            if a["assignment_id"] == 1 || a["assignment_id"] == 4 {
                a["submission"]["status"] = json!("submitted");
            }
        }
    }
    r.at(TUESDAY_20);
    r.run().await;
    r.run().await;
    let done = r.gateway.writes().split_off(created);
    assert_eq!(
        done,
        [(
            "google__manage_task".to_string(),
            json!({"action": "update", "task_list_id": "school-list", "task_id": "t-new", "status": "completed"})
        )]
    );
    // Only the one Moodle still misses rings.
    let mut rings = r.pushed();
    rings.retain(|p| p.starts_with("ring"));
    assert_eq!(rings, ["ring Not handed in: Lab safety form"]);
}

#[tokio::test]
async fn an_outcome_nobody_knows_is_never_tried_again() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow_reads().await;
    r.run().await;
    let key = "bus:2027-01-11:out:07:04";
    r.gateway
        .down
        .lock()
        .unwrap()
        .push("google__manage_event".into());
    r.approve(&[key]).await;
    r.apply().await;
    r.gateway.down.lock().unwrap().clear();
    r.at(SUNDAY + 3600);
    r.apply().await;
    r.run().await;
    let action = r.actions().await.remove(key).unwrap();
    assert_eq!(action.state, "unknown");
    assert!(
        action.error.contains("Check whether it was done"),
        "{}",
        action.error
    );
    assert_eq!(r.gateway.writes().len(), 1);
    let told = r.pushed();
    let told: Vec<_> = told.iter().filter(|p| p.contains("Maybe not")).collect();
    assert_eq!(
        told,
        [&format!("normal Maybe not done: {}", action.action.title)]
    );
    // The owner looked, and has it sent again.
    r.approve(&[key]).await;
    r.apply().await;
    assert_eq!(r.actions().await[key].state, "applied");
    assert_eq!(r.gateway.writes().len(), 2);
}

#[tokio::test]
async fn a_gateway_that_is_away_is_tried_again() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow_reads().await;
    r.run().await;
    let key = "bus:2027-01-11:out:07:04";
    r.approve(&[key]).await;
    let cfg = Arc::clone(&r.work.cfg);
    let mut away = (*cfg).clone();
    away.tool_gateway.url = "http://127.0.0.1:9/mcp".into();
    r.work.cfg = Arc::new(away);
    r.apply().await;
    let action = r.actions().await.remove(key).unwrap();
    assert_eq!(
        (action.state.as_str(), action.error.as_str()),
        ("approved", "The tool gateway is unreachable.")
    );
    r.work.cfg = cfg;
    r.apply().await;
    assert!(r.gateway.writes().is_empty(), "not before a minute is over");
    r.at(SUNDAY + 60);
    r.apply().await;
    assert_eq!(r.actions().await[key].state, "applied");
    assert_eq!(r.gateway.writes().len(), 1);
}

#[tokio::test]
async fn pausing_holds_and_time_ends_what_was_approved() {
    let mut r = Rig::new("week", SUNDAY).await;
    r.allow_reads().await;
    r.run().await;
    r.approve(&["alarm:2027-01-11"]).await;
    let alarm = r.actions().await["alarm:2027-01-11"].action.at;
    r.sub.enabled = false;
    r.client.put_subscription(&r.sub).await.unwrap();
    r.at(alarm);
    r.apply().await;
    assert_eq!(r.actions().await["alarm:2027-01-11"].state, "approved");
    // A quarter of an hour late it is no alarm any more.
    r.sub.enabled = true;
    r.client.put_subscription(&r.sub).await.unwrap();
    r.at(alarm + 15 * 60);
    r.apply().await;
    let missed = r.actions().await.remove("alarm:2027-01-11").unwrap();
    assert_eq!(
        (missed.state.as_str(), missed.error.as_str()),
        ("expired", "Prism couldn't do it in time.")
    );
    let pushed = r.pushed();
    assert!(!pushed.iter().any(|p| p.starts_with("ring")));
    assert!(pushed.contains(&format!("urgent Didn't ring: {}", missed.action.title)));

    // Deleted: what waited goes with it.
    r.client.delete_subscription("week", r.now()).await.unwrap();
    super::prune(&r.work).await.unwrap();
    assert!(r.actions().await.is_empty());
    assert!(r.client.subscription_options().await.unwrap().is_empty());
}

#[tokio::test]
async fn calls_not_made_yet_still_heed_a_pause() {
    let mut r = Rig::new("coursework", TUESDAY_20 - 3600).await;
    r.allow_reads().await;
    r.run().await;
    let keys = ["todo:1", "todo:2", "todo:5", "todo:6", "todo:7", "todo:8"];
    r.approve(&keys).await;
    // Rings and ends wait for no tool.
    actions::apply(&r.work).await.unwrap();
    assert!(r.gateway.writes().is_empty());
    assert_eq!(actions::call_due(&r.work).await.unwrap(), 4);
    r.sub.enabled = false;
    r.client.put_subscription(&r.sub).await.unwrap();
    assert_eq!(actions::call_due(&r.work).await.unwrap(), 0);
    assert_eq!(r.gateway.writes().len(), 4);
}

const TEACHER: &str = "!iot-teacher:school.example";
const FRIEND: &str = "!friend:chat.example";

/// A chat in the shape of `matrix__read_recent_messages`, newest first.
fn chat_answer(messages: &[(&str, i64, &str)]) -> Value {
    let mut events: Vec<Value> = messages
        .iter()
        .map(|(sender, at, text)| {
            json!({
                "event_id": format!("$m{at}"), "sender": sender, "origin_server_ts": at * 1000, "status": "decrypted",
                "event": {"type": "m.room.message", "content": {"msgtype": "m.text", "body": text}},
            })
        })
        .collect();
    // What a bridge adds, and a message this account has no key for.
    events.push(json!({"event_id": "$x", "sender": "@bot:x", "origin_server_ts": 1, "event": {"type": "m.room.member", "content": {}}}));
    events.push(json!({"event_id": "$y", "sender": "@other:x", "origin_server_ts": 2, "event": null, "status": "unable_to_decrypt"}));
    events.reverse();
    json!({ "events": events })
}

impl Rig {
    /// The week with messages written from the chats, and a friend to ask.
    async fn with_chats(now: i64) -> Self {
        let r = Rig::new("week", now).await;
        let written = |room: &str, hours: i64, instructions: &str| {
            json!({
                "readTool": "matrix__read_recent_messages", "readArguments": {"room_id": room}, "me": "@me:chat.example",
                "draftHours": hours, "instructions": instructions,
            })
        };
        let mut config = example_json("week.json")["config"].clone();
        config["askOnline"]["write"] = written(TEACHER, 16, "Ask the teacher about {subject}.");
        config["transit"]["pickUp"] = json!({
            "who": "Sam", "waitMinutes": 15, "askAt": "18:00", "withinHours": 4, "rideMinutes": 40,
            "tool": "matrix__send_text_message", "arguments": {"room_id": FRIEND}, "textArgument": "body",
            "write": written(FRIEND, 10, "Ask Sam for a lift, {subject} starts at {time}."),
        });
        let mut access = example_json("week.json")["access"].clone();
        let more = access.as_array_mut().unwrap();
        more.push(json!({"kind": "read", "tool": "matrix__read_recent_messages"}));
        more.push(json!({"kind": "apply", "tool": "matrix__send_text_message", "arguments": {"room_id": FRIEND}}));
        r.client
            .put_subscription_options(
                "week",
                Some(config),
                Some(serde_json::from_value(access).unwrap()),
                now,
            )
            .await
            .unwrap();
        r.allow_reads().await;
        r.chat(
            TEACHER,
            &[("@teacher:x", SUNDAY - 900_000, "passt, dann online")],
        );
        r.chat(FRIEND, &[("@me:chat.example", SUNDAY - 900_000, "danke!")]);
        r.writes_text(&[
            (
                "Ask the teacher about IoT",
                "hi, wär iot morgen wieder online möglich?",
            ),
            ("Ask Sam", "nimmst mi morgen mit?"),
        ]);
        r
    }

    fn chat(&self, room: &str, messages: &[(&str, i64, &str)]) {
        let mut f = self.gateway.fixtures.lock().unwrap();
        let cases = f
            .tools
            .entry("matrix__read_recent_messages".into())
            .or_default();
        cases.retain(|c| c.arguments["room_id"] != room);
        cases.push(
            serde_json::from_value(
                json!({"arguments": {"room_id": room}, "result": chat_answer(messages)}),
            )
            .unwrap(),
        );
    }

    fn writes_text(&self, texts: &[(&str, &str)]) {
        self.gateway.fixtures.lock().unwrap().write = texts
            .iter()
            .map(|(contains, text)| actions::WriteCase {
                contains: contains.to_string(),
                text: text.to_string(),
            })
            .collect();
    }
}

#[tokio::test]
async fn a_message_is_written_from_the_chat_and_stays_until_they_write_again() {
    let mut r = Rig::with_chats(SUNDAY).await;
    assert_eq!(r.run().await, "");
    let key = "online:2027-01-12";
    let action = r.actions().await.remove(key).unwrap();
    assert_eq!(
        action.action.arguments,
        json!({"room_id": TEACHER, "body": "hi, wär iot morgen wieder online möglich?"})
    );
    let given = r.gateway.texts.lock().unwrap().clone();
    assert_eq!(given.len(), 1);
    assert!(
        given[0].contains("They: passt, dann online"),
        "{}",
        given[0]
    );
    r.approve(&[key]).await;

    // The model would write something else now: nobody asks it, and the approval holds.
    r.writes_text(&[("Ask the teacher", "servus, geht iot wieder online?")]);
    r.at(SUNDAY + 3600);
    assert_eq!(r.run().await, "");
    assert_eq!(r.gateway.texts.lock().unwrap().len(), 1);
    assert_eq!(r.actions().await[key].state, "approved");

    // The teacher writes: another text, which nobody has approved.
    r.chat(
        TEACHER,
        &[("@teacher:x", SUNDAY + 3700, "wer kommt am dienstag?")],
    );
    r.at(SUNDAY + 7200);
    assert_eq!(r.run().await, "");
    let action = r.actions().await.remove(key).unwrap();
    assert_eq!(
        (
            action.state.as_str(),
            action.action.arguments["body"].as_str()
        ),
        ("pending", Some("servus, geht iot wieder online?"))
    );

    // The chat settles it by itself: nothing to ask.
    r.chat(
        TEACHER,
        &[("@teacher:x", SUNDAY + 7300, "dienstag ist online")],
    );
    r.writes_text(&[("Ask the teacher", "SKIP")]);
    r.at(SUNDAY + 10_800);
    assert_eq!(r.run().await, "");
    assert_eq!(r.actions().await[key].state, "withdrawn");

    // No model, no message: the run fails and changes nothing.
    r.chat(TEACHER, &[("@teacher:x", SUNDAY + 10_900, "doch nicht")]);
    r.writes_text(&[]);
    r.at(SUNDAY + 14_400);
    assert!(
        r.run()
            .await
            .contains("write: The text model answered HTTP 502")
    );
    assert!(r.gateway.writes().is_empty());
}

#[tokio::test]
async fn a_friend_is_asked_for_a_lift_when_the_bus_is_there_too_early() {
    let mut r = Rig::with_chats(SUNDAY).await;
    r.run().await;
    // Too early to ask about Tuesday, whose bus is there 34 minutes before the class.
    assert!(!r.actions().await.contains_key("lift:2027-01-12"));
    r.at(MONDAY_9);
    assert_eq!(r.run().await, "");
    let all = r.actions().await;
    let lifts: Vec<&String> = all.keys().filter(|k| k.starts_with("lift:")).collect();
    // Friday's is there 14 minutes before: no need.
    assert_eq!(lifts, ["lift:2027-01-12"]);
    let evening = MONDAY_9 + 9 * 3600;
    assert_eq!(all["lift:2027-01-12"].action.at, evening);
    r.approve(&["lift:2027-01-12", "alarm:2027-01-12"]).await;
    r.at(evening);
    r.apply().await;
    assert_eq!(
        r.gateway.writes().last().unwrap().1,
        json!({"room_id": FRIEND, "body": "nimmst mi morgen mit?"})
    );

    // No answer, or no clear one: the bus it is.
    r.at(evening + 600);
    assert_eq!(r.run().await, "");
    assert!(!r.actions().await.contains_key("alarm:2027-01-12:lift"));
    r.writes_text(&[("Did they agree", "unclear")]);
    r.chat(
        FRIEND,
        &[
            ("@me:chat.example", evening + 1, "nimmst mi morgen mit?"),
            ("@friend:x", evening + 700, "muas schaun"),
        ],
    );
    r.at(evening + 1200);
    assert_eq!(r.run().await, "");
    assert!(!r.actions().await.contains_key("alarm:2027-01-12:lift"));

    // A yes: a later alarm. The bus's stays until the owner approves it.
    r.writes_text(&[("Did they agree", "Yes.")]);
    r.chat(
        FRIEND,
        &[
            ("@friend:x", evening + 700, "muas schaun"),
            ("@friend:x", evening + 1300, "jo passt"),
        ],
    );
    r.at(evening + 1800);
    assert_eq!(r.run().await, "");
    let all = r.actions().await;
    assert_eq!(all["bus:2027-01-12:out:08:34"].state, "withdrawn");
    assert_eq!(all["bus:2027-01-12:back:12:48"].state, "pending");
    assert_eq!(all["alarm:2027-01-12"].state, "approved");
    assert_eq!(all["alarm:2027-01-12:lift"].state, "pending");
    // 08:10, 100 minutes before the class; the bus's is at 07:34.
    assert_eq!(
        all["alarm:2027-01-12:lift"].action.at - all["alarm:2027-01-12"].action.at,
        36 * 60
    );
    r.approve(&["alarm:2027-01-12:lift"]).await;
    r.at(evening + 2400);
    assert_eq!(r.run().await, "");
    let all = r.actions().await;
    assert_eq!(all["alarm:2027-01-12"].state, "withdrawn");
    assert_eq!(all["alarm:2027-01-12:lift"].state, "approved");
}
