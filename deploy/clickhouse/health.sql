-- The owner's health data (docs/health-data.md): one row per record the phone
-- exports, and the views the owner's AI reads. A database of its own, because
-- users that read observability.* (dashboards, agents) must not read this.
--
-- The cluster runs this through selfhosted-platform's schema Job, which splits
-- on semicolons (keep them out of comments) and repeats it on every sync. The
-- engine below is the replicated one, scripts/health_clickhouse.py swaps it for
-- a plain one on a throwaway server.
CREATE DATABASE IF NOT EXISTS health;

-- (record_type, exporter, source, record_id) is the record's identity. The
-- same record sent again, or a newer version of it, replaces the row, and a
-- deletion is a row with is_deleted = 1. The samples and stages are arrays in
-- the row, so they are replaced and deleted with it, never on their own.
CREATE TABLE IF NOT EXISTS health.records (
  record_type LowCardinality(String),
  exporter LowCardinality(String) COMMENT 'The device that sent it',
  source LowCardinality(String) COMMENT 'The store it was read from',
  record_id String COMMENT 'The ID the store gave it',
  version UInt64 COMMENT 'When the store last changed it, Unix ms',
  is_deleted UInt8 DEFAULT 0,
  start_at Nullable(DateTime64(3, 'UTC')),
  end_at Nullable(DateTime64(3, 'UTC')),
  start_offset_s Nullable(Int32) COMMENT 'UTC offset as recorded, NULL when the record has none',
  end_offset_s Nullable(Int32),
  local_offset_s Int32 DEFAULT 0 COMMENT 'The recorded offset, else the exporter time zone at that instant',
  day Nullable(Date) COMMENT 'Local day it counts for: of the start, for sleep of the end',
  value Nullable(Float64),
  unit LowCardinality(String),
  label LowCardinality(String),
  seg_start_ms Array(Int64) COMMENT 'Samples or stages: ms after start_at' CODEC(ZSTD(3)),
  seg_end_ms Array(Int64) CODEC(ZSTD(3)),
  seg_value Array(Float64) CODEC(ZSTD(3)),
  seg_label Array(LowCardinality(String)),
  minute Array(Int64) COMMENT 'The worker rolls heart rate samples up per minute (Unix minutes), so a year reads in a moment' CODEC(ZSTD(3)),
  minute_count Array(UInt32) CODEC(ZSTD(3)),
  minute_sum Array(Float64) CODEC(ZSTD(3)),
  minute_min Array(Float64) CODEC(ZSTD(3)),
  minute_max Array(Float64) CODEC(ZSTD(3)),
  origin LowCardinality(String) COMMENT 'The app that wrote it into the store',
  recording_method LowCardinality(String),
  device_type LowCardinality(String),
  device_manufacturer LowCardinality(String),
  device_model LowCardinality(String),
  client_record_id String,
  client_record_version Int64,
  ingested_at DateTime64(3, 'UTC') DEFAULT now64(3)
) ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/health/records', '{replica}', version, is_deleted)
ORDER BY (record_type, exporter, source, record_id);

-- Every view runs as health_views, which reads only health.*, so health_reader
-- needs no access to health.records.

-- Heart rate per minute. Averaging minutes, not samples, keeps a workout's
-- denser samples from pulling the day's average up. Internal: not granted.
CREATE OR REPLACE VIEW health.heart_rate_minutes
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT toDateTime(m * 60 + local_offset_s, 'UTC') AS minute_local,
       sum(total) / sum(samples) AS bpm, min(lowest) AS bpm_min, max(highest) AS bpm_max
FROM health.records FINAL
ARRAY JOIN minute AS m, minute_count AS samples, minute_sum AS total, minute_min AS lowest, minute_max AS highest
WHERE record_type = 'heart_rate'
GROUP BY minute_local;

-- Sleep per session. day is the day the sleep ended on. A session without
-- stages has NULL stage minutes, and asleep_minutes is then the whole session.
CREATE OR REPLACE VIEW health.sleep
DEFINER = health_views SQL SECURITY DEFINER AS
WITH arrayMap((s, e) -> (e - s) / 60000, seg_start_ms, seg_end_ms) AS mins,
     arraySum(arrayMap((m, l) -> if(l = 'deep', m, 0), mins, seg_label)) AS deep,
     arraySum(arrayMap((m, l) -> if(l = 'rem', m, 0), mins, seg_label)) AS rem,
     arraySum(arrayMap((m, l) -> if(l = 'light', m, 0), mins, seg_label)) AS light,
     arraySum(arrayMap((m, l) -> if(l = 'asleep', m, 0), mins, seg_label)) AS plain,
     arraySum(arrayMap((m, l) -> if(l IN ('awake', 'awake_in_bed', 'out_of_bed'), m, 0), mins, seg_label)) AS awake,
     dateDiff('second', start_at, end_at) / 60 AS total,
     notEmpty(seg_label) AS staged,
     has(seg_label, 'deep') OR has(seg_label, 'rem') OR has(seg_label, 'light') AS detailed,
     if(staged, deep + rem + light + plain, total) AS asleep
SELECT assumeNotNull(r.day) AS day,
       toDateTime(start_at + toIntervalSecond(local_offset_s), 'UTC') AS start_local,
       toDateTime(end_at + toIntervalSecond(coalesce(end_offset_s, local_offset_s)), 'UTC') AS end_local,
       round(total, 1) AS in_bed_minutes,
       round(asleep, 1) AS asleep_minutes,
       if(detailed, round(deep, 1), NULL) AS deep_minutes,
       if(detailed, round(rem, 1), NULL) AS rem_minutes,
       if(detailed, round(light, 1), NULL) AS light_minutes,
       if(staged, round(awake, 1), NULL) AS awake_minutes,
       if(staged, arrayCount(l -> l IN ('awake', 'out_of_bed'), seg_label), NULL) AS awakenings,
       if(staged AND total > 0, round(100 * asleep / total, 1), NULL) AS efficiency_percent,
       row_number() OVER (PARTITION BY r.day ORDER BY total DESC, start_at) = 1 AS is_main_sleep,
       origin AS written_by
FROM health.records AS r FINAL
WHERE record_type = 'sleep' AND r.day IS NOT NULL AND end_at > start_at;

-- One row per day and metric. A day without data has no row: unknown, not zero.
CREATE OR REPLACE VIEW health.daily
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT d AS day, metric, v AS value, u AS unit, n AS readings FROM (
  -- The store's own daily total, which counts overlapping sources once. It
  -- leaves out apps that aren't on its priority list, so a day may have records
  -- and no total: then the one app with the most, never a sum over apps.
  SELECT d, metric, if(max(is_total), maxIf(s, is_total), max(s)) AS v, any(su) AS u, if(max(is_total), countIf(is_total), sum(c)) AS n
  FROM (
    SELECT assumeNotNull(day) AS d, replaceOne(record_type, '_day', '') AS metric, endsWith(record_type, '_day') AS is_total,
           sum(assumeNotNull(value)) AS s, any(unit) AS su, count() AS c
    FROM health.records FINAL
    WHERE record_type IN ('steps', 'distance', 'floors', 'elevation', 'active_energy', 'total_energy',
                          'steps_day', 'distance_day', 'floors_day', 'elevation_day', 'active_energy_day', 'total_energy_day')
      AND value IS NOT NULL AND day IS NOT NULL
    GROUP BY d, metric, is_total, exporter, origin
  )
  GROUP BY d, metric
  UNION ALL
  SELECT d, m.1 AS metric, m.2 AS v, m.3 AS u, minutes AS n
  FROM (SELECT toDate(minute_local) AS d, count() AS minutes, avg(bpm) AS mean, min(bpm_min) AS lo, max(bpm_max) AS hi
        FROM health.heart_rate_minutes GROUP BY d)
  ARRAY JOIN [('heart_rate_avg', mean, 'bpm'), ('heart_rate_min', lo, 'bpm'), ('heart_rate_max', hi, 'bpm'),
              ('heart_rate_covered_minutes', toFloat64(minutes), 'min')] AS m
  UNION ALL
  SELECT assumeNotNull(day) AS d, toString(record_type) AS metric, avg(assumeNotNull(value)) AS v, any(unit) AS u, count() AS n
  FROM health.records FINAL
  WHERE record_type IN ('resting_heart_rate', 'hrv_rmssd', 'respiratory_rate', 'oxygen_saturation', 'body_temperature')
    AND value IS NOT NULL AND day IS NOT NULL
  GROUP BY d, metric
  UNION ALL
  SELECT assumeNotNull(day) AS d, 'skin_temperature_delta' AS metric, avg(delta) AS v, any(unit) AS u, count() AS n
  FROM health.records FINAL ARRAY JOIN seg_value AS delta
  WHERE record_type = 'skin_temperature' AND day IS NOT NULL
  GROUP BY d
  UNION ALL
  -- Measured now and then: the day's last one.
  SELECT assumeNotNull(day) AS d, toString(record_type) AS metric, argMax(assumeNotNull(value), start_at) AS v, any(unit) AS u, count() AS n
  FROM health.records FINAL
  WHERE record_type IN ('weight', 'body_fat', 'vo2_max') AND value IS NOT NULL AND day IS NOT NULL
  GROUP BY d, metric
  UNION ALL
  SELECT day AS d, m.1 AS metric, assumeNotNull(m.2) AS v, m.3 AS u, 1 AS n
  FROM health.sleep
  ARRAY JOIN [('sleep', toNullable(asleep_minutes), 'min'), ('sleep_deep', deep_minutes, 'min'), ('sleep_rem', rem_minutes, 'min'),
              ('sleep_light', light_minutes, 'min'), ('sleep_awake', awake_minutes, 'min'),
              ('sleep_efficiency', efficiency_percent, '%')] AS m
  WHERE is_main_sleep AND m.2 IS NOT NULL
  UNION ALL
  SELECT assumeNotNull(day) AS d, 'exercise' AS metric, sum(dateDiff('second', assumeNotNull(start_at), assumeNotNull(end_at))) / 60 AS v,
         'min' AS u, count() AS n
  FROM health.records FINAL
  WHERE record_type = 'exercise' AND day IS NOT NULL AND end_at > start_at
  GROUP BY d
);

-- Each day against the 28 calendar days before it. Missing days stay missing:
-- baseline_days says how many had data, and z_score needs at least 14.
CREATE OR REPLACE VIEW health.trends
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT day, metric, value, unit, baseline_days,
       if(baseline_days >= 7, base, NULL) AS baseline_28d,
       if(baseline_days >= 7, value - base, NULL) AS change,
       if(baseline_days >= 14 AND spread > 0, (value - base) / spread, NULL) AS z_score
FROM (
  SELECT day, metric, value, unit, count() OVER w AS baseline_days,
         avg(value) OVER w AS base, stddevSamp(value) OVER w AS spread
  FROM health.daily
  WINDOW w AS (PARTITION BY metric ORDER BY toInt32(day) RANGE BETWEEN 28 PRECEDING AND 1 PRECEDING)
);

CREATE OR REPLACE VIEW health.heart_rate_hourly
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT toStartOfHour(minute_local) AS hour_local, round(avg(bpm), 1) AS bpm_avg, min(bpm_min) AS bpm_min,
       max(bpm_max) AS bpm_max, count() AS covered_minutes
FROM health.heart_rate_minutes GROUP BY hour_local;

-- Minutes per 5 bpm step, for heart rate zones with any thresholds.
CREATE OR REPLACE VIEW health.heart_rate_distribution
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT toDate(minute_local) AS day, toUInt16(intDiv(toUInt32(bpm), 5) * 5) AS bpm_from, count() AS minutes
FROM health.heart_rate_minutes GROUP BY day, bpm_from;

CREATE OR REPLACE VIEW health.workouts
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT w.day AS day, w.start_local AS start_local, w.activity AS activity, w.minutes AS minutes,
       if(countIf(h.bpm > 0) = 0, NULL, round(avgIf(h.bpm, h.bpm > 0), 1)) AS heart_rate_avg,
       if(countIf(h.bpm > 0) = 0, NULL, max(h.bpm_max)) AS heart_rate_max,
       countIf(h.bpm > 0) AS heart_rate_covered_minutes, w.origin AS written_by
FROM (
  SELECT record_id, assumeNotNull(r.day) AS day, label AS activity, origin,
         toDateTime(assumeNotNull(start_at) + toIntervalSecond(local_offset_s), 'UTC') AS start_local,
         round(dateDiff('second', assumeNotNull(start_at), assumeNotNull(end_at)) / 60, 1) AS minutes,
         arrayJoin(arrayMap(i -> toStartOfMinute(start_local) + toIntervalMinute(i), range(toUInt32(least(ceil(minutes), 1440)) + 1))) AS minute_local
  FROM health.records AS r FINAL
  WHERE record_type = 'exercise' AND r.day IS NOT NULL AND end_at > start_at
) AS w
LEFT JOIN health.heart_rate_minutes AS h ON h.minute_local = w.minute_local
GROUP BY w.record_id, w.day, w.start_local, w.activity, w.minutes, w.origin;

-- What there is, per metric, before trusting an average.
CREATE OR REPLACE VIEW health.coverage
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT metric, any(unit) AS unit, min(day) AS first_day, max(day) AS last_day, uniqExact(day) AS days_with_data,
       dateDiff('day', first_day, last_day) + 1 - days_with_data AS days_missing_between,
       30 - uniqExactIf(day, day > today() - 30 AND day <= today()) AS days_missing_of_last_30
FROM health.daily GROUP BY metric;

-- Which apps and devices the records come from, and when the last ones arrived.
CREATE OR REPLACE VIEW health.sources
DEFINER = health_views SQL SECURITY DEFINER AS
SELECT record_type, source, origin AS written_by, device_manufacturer, device_model, count() AS records,
       min(day) AS first_day, max(day) AS last_day,
       countIf(start_offset_s IS NULL) AS records_without_time_zone, max(ingested_at) AS last_received_at
FROM health.records FINAL
GROUP BY record_type, source, written_by, device_manufacturer, device_model;
