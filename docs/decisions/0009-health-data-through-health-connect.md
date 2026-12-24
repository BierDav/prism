# ADR 0009: Health data comes from Health Connect into a ClickHouse database of its own

- **Status:** accepted
- **Date:** 2026-12-24

## Context

The owner wants their smartwatch's health data in their ClickHouse, so that their AI can answer questions like Fitbit's app does. The data must be shared by choice, keep its source, units and times, and stay out of logs, telemetry and agents' transcripts.

The Fitbit Web API was switched off in November 2026. Two supported sources are left: Health Connect on the phone, and the Google Health API in Google's cloud. [docs/health-data.md](../health-data.md) compares them.

## Decision

- **Health Connect is the source.** It needs no OAuth client, has a permission per kind that the owner gives and takes back on the phone, tells changes and deletions, and takes data from any watch whose app writes to it. The Google Health API has blood oxygen and zone minutes on top, and older history, but none of Fitbit's scores either. It can be added later as another `source` of the same rows.
- **The phone sends typed records to the Prism server, which writes them.** The phone never gets a ClickHouse password. The server fixes one unit per type and refuses the rest.
- **A database of its own, `health`.** Users that read `observability` (agents, dashboards, alerts) must not read this. One user only inserts, one only selects from aggregate views.
- **The AI asks in SQL, over views.** ClickHouse's grants and a read-only profile are the boundary, not a check of the query's text. Views hold days, hours, nights and workouts, never a single record.
- **The tools are given out by name** (`query_devices`, `query_hosts`), to nobody by default.
- **Prism never grants itself a health permission**, although it is the Device Owner and grants itself every other one it declares.

## Consequences

- Fitbit's own scores can't be reproduced. The tools say so.
- An answer needs a model to read the summaries behind it. The AI gateway's request log must drop those conversations, by the mark that every answer carries.
- `health.records` and its identity are a stored contract: changing a type's unit or the identity needs a migration.
