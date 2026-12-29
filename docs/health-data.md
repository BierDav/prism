# Health data

The owner can share their smartwatch's health data with their own ClickHouse
and ask the assistant about it. It is off by default at every step: the phone
sends nothing until the owner switches it on, the server takes records only
from devices it names, and only callers it names get the tools to ask.

```
watch → its app (Google Health) → Health Connect on the phone
      → Prism for Android (healthdata/), read only, the kinds the owner picked
      → POST /v1/health-data/records (worker/src/health_data.rs), checked
      → ClickHouse health.records, as health_writer (insert only)
      → aggregate views, as health_reader (select only)
      → health_overview and health_query on Prism's /mcp → the assistant
```

## Why Health Connect

[ADR 0009](decisions/0009-health-data-through-health-connect.md) has the
decision. What each source offers, as of December 2026:

| | Health Connect | Google Health API | Fitbit Web API | Takeout export |
| --- | --- | --- | --- | --- |
| Status | Supported, on the phone | Supported, in Google's cloud | Switched off in November 2026 | By hand |
| Sign-in | A permission per kind, on the phone | OAuth client in a Google Cloud project; refresh tokens end after 7 days while it is in testing | – | Google account |
| Covers | Any app that writes to it | Fitbit and Pixel Watch | – | Fitbit and Pixel Watch |
| History | What apps wrote to it; older than 30 days with its own permission | No limit | – | Everything |
| Changes and deletions | Change tokens (30 days) | List again | – | No |
| Heart rate zones, Active Zone Minutes | No | Yes | – | Yes |
| Blood oxygen | Google's help says its app doesn't write it, though the app asks for the permission | Yes | – | Yes |
| Sleep score, readiness, cardio load, stress | No | No | – | Partly |

The Google Health API is the better source only for blood oxygen, zone minutes
and history from before the watch was connected to Health Connect. Its rows
would fit the same table with another `source`.

## What is available

| Data | From a Pixel Watch or Fitbit through Google Health | As |
| --- | --- | --- |
| Steps, distance, floors, elevation, total calories | Yes | Records, and Health Connect's daily totals |
| Workouts | Yes | Type, start and end. No routes, titles or notes |
| Heart rate | Yes | Every sample, and minutes |
| Resting heart rate, heart rate variability (RMSSD), breathing rate, VO₂ max | Yes | Records |
| Skin temperature | Yes | Changes from the baseline |
| Sleep | Yes | Sessions with stages |
| Weight, body fat, body temperature | Yes, when measured or entered | Records |
| Active calories, blood oxygen | Not according to Google's help | Exported when an app writes them |

Not exported although Health Connect has them: cycle tracking, nutrition,
blood glucose, blood pressure, medical records, exercise routes.

**Derived here:** daily values, 28-day baselines with change and z-score, sleep
efficiency and awakenings, hourly heart rate, minutes per 5 bpm step (for zones
with any thresholds), heart rate per workout, and coverage.

**Fitbit insights that can't be reproduced:** sleep score, daily readiness,
cardio load and target load, stress management (and the skin conductance behind
it), Active Zone Minutes as Fitbit counts them, sleep profiles, ECG and
irregular rhythm notifications. Fitbit computes them with models it doesn't
publish, or from readings it doesn't hand over. The views allow similar
questions; the tools tell the AI to call such an answer an estimate.

## Records

`health.records` ([`deploy/clickhouse/health.sql`](../deploy/clickhouse/health.sql))
has one row per record.

- **Identity:** `(record_type, exporter, source, record_id)`, with Health
  Connect's own ID. The same record again replaces its row; a higher `version`
  (when Health Connect last changed it) wins, so a late retry never brings back
  an old value. A deletion keeps only the identity.
- **Source:** the app that wrote it (`origin`), the device, how it was recorded
  and the app's own ID for it.
- **Units:** one fixed unit per type (`TYPES` in `health_data.rs`). The server
  refuses any other.
- **Time:** UTC with milliseconds, and the record's UTC offset. A record
  without one has `start_offset_s` NULL and gets its local day from the phone's
  time zone (`local_offset_s`).
- **Samples and stages** are arrays in the row, so they are replaced and
  deleted with it.
- **Totals:** a watch and a phone count the same steps. `*_day` rows are Health
  Connect's own daily totals, which count overlapping sources once. It leaves out
  apps that aren't on its priority list (Health Connect, Data sources and
  priority). On a day without a total the views take the one app with the most,
  never a sum over apps.

**Missing data:** a day without data has no row in any view. It is unknown,
never zero. `health.coverage` counts the gaps, `heart_rate_covered_minutes`
tells how long the watch was worn, and a baseline needs 7 days (a z-score 14).
Health Connect estimates calories for days no app recorded; those are left out.

## Sync

Each kind is synced by itself (`HealthSync.kt`), every hour:

1. It takes a Health Connect changes token.
2. It reads the history, newest first, 500 records at a time: the last 30 days,
   or everything with "Include older history". On a metered network it reads one
   page an hour.
3. From then on it asks only what changed or was deleted.

A cursor moves only after ClickHouse stored the rows. A run may stop anywhere;
the next one repeats a little, which changes nothing.

After more than 30 days without a sync the token has expired. The history is
then read again, but what was deleted in Health Connect meanwhile stays in
ClickHouse.

## Privacy

- **Permissions:** Prism is the phone's Device Owner and grants itself its other
  permissions. It never grants itself `android.permission.health.*`
  (`Dpc.ownersToGrant`): only the owner does, per kind, in Health Connect. It
  asks for no write permission.
- **Credentials:** the phone holds only its upload token. The four
  [private hosts](prism-api.md#private-connections) hold the two ClickHouse
  passwords. Neither ClickHouse user can do the other's part,
  and existing ones (`agent`, `telemetry_reader`) have no access to `health`.
- **The AI's access:** `health_reader` selects from eight views of daily,
  hourly, sleep and workout summaries. It can't read `health.records`, change
  its limits, or reach files, URLs or system tables.
- **Logs:** a failure is logged as a status and ClickHouse's exception code.
  ClickHouse's error text quotes the values it rejects, so it is never logged or
  sent to the phone.
- **What the AI reads leaves the server:** an answer is made by the assistant's
  model from the summaries it queried, and stays in that chat. The AI gateway
  keeps a log of whole conversations; its exporter must drop those that carry
  `PRIVATE_MARK` before any device is named in `query_devices`.
- **`query_hosts` lets in every agent on a dev host:** it gets the same two
  tools, and its transcripts keep what it read. Name one only if the owner wants
  that.

## Setting it up

In this order; each step is off until the one before it is done.

1. **ClickHouse:** add `deploy/clickhouse/health.sql` to the cluster's schema and
   the users of `deploy/clickhouse/health-users.xml` to its users, with two new
   random passwords.
2. **Gateway log:** the request log exporter drops requests with `PRIVATE_MARK`.
3. **Private hosts** — On each trusted host, set
   `PRISM_HEALTH_WRITE_PASSWORD(_FILE)` and `PRISM_HEALTH_READ_PASSWORD(_FILE)`.
   Serve `/v1/health-data/records` and `/mcp` over NetBird HTTPS. Use the same
   caller lists on every host. The host that handles a request checks the
   identity of the caller against these lists.

   ```json
   "health_data": {
     "clickhouse_url": "https://clickhouse.example/",
     "export_devices": ["<phone>"],
     "query_devices": ["<phone>"]
   }
   ```

4. **Watch app:** in Google Health, connect Health Connect and allow it to write.
5. **Phone:** Prism → Phone → Health data. Pick the kinds, allow them in Health
   Connect, then switch on "Share health data".

**To stop:** "Stop and take back access" on that page ends the export and gives
every permission back. **To delete what was sent**, as ClickHouse's admin:
`TRUNCATE TABLE health.records`.

## Asking

The assistant finds the tools by itself. `health_overview` tells it what there
is and gives example queries; `health_query` runs one SELECT. Examples:

- How did I sleep last week, compared with my usual?
- Is my resting heart rate changing?
- Do I recover worse after short nights?
- Was anything unusual lately?
- How much do I move on weekdays and weekends?
- Is my training load rising too fast?

## Tests

Every test uses made-up records.

```sh
cargo test -p prism-worker health_data
./gradlew :android:testAndroidHostTest --tests '*HealthDataTest'
# From the phone's batch through the route into a throwaway ClickHouse, and out through the tools:
python3 scripts/health_clickhouse.py -- cargo test -p prism-worker health_data
```

`worker/src/health_data/phone-batch.json` ties the two sides together: the
phone's test must produce it and the worker's test stores it. After changing
what the phone sends, write it again with `PRISM_WRITE_FIXTURES=1`.

To try the export from an emulator with made-up records, serve the real route in
front of a throwaway ClickHouse. It writes its address and an upload token into
the named file and stops when that file is removed:

```sh
PRISM_TEST_HEALTH_SERVE=/tmp/health.json python3 scripts/health_clickhouse.py -- \
  cargo test -p prism-worker serve_for_a_phone -- --ignored
```

## Limits

- A new phone gets new IDs from Health Connect for the same records. Export from
  one phone at a time, and empty the table before switching.
- Health Connect only has what the watch's app wrote to it, usually from the day
  the two were connected.
- Data arrives after the watch synced with its app and the hourly job ran.
