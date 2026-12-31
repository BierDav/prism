-- The owner's chats with the phone's assistant (docs/chats.md): one row per
-- chat, written whole by a Prism host. A database of its own, because users
-- that read observability.* (dashboards, agents) must not read this.
--
-- The cluster runs this through selfhosted-platform's schema Job, which splits
-- on semicolons (keep them out of comments) and repeats it on every sync. The
-- engine below is the replicated one, scripts/health_clickhouse.py swaps it for
-- a plain one on a throwaway server.
CREATE DATABASE IF NOT EXISTS chats;

-- A newer version of a chat replaces its row, and a deletion is a row with
-- is_deleted = 1 and none of the text. The forced merge removes what was
-- replaced, so a deleted chat's text is gone within hours.
CREATE TABLE IF NOT EXISTS chats.chats (
  chat_id String COMMENT 'chat.id on the lines in Sentry',
  version UInt64 COMMENT 'When this version was made, Unix ms',
  is_deleted UInt8 DEFAULT 0,
  device LowCardinality(String) COMMENT 'The device that sent it',
  title String CODEC(ZSTD(3)),
  created_at DateTime('UTC'),
  updated_at DateTime('UTC'),
  entry_id Array(String) CODEC(ZSTD(3)),
  entry Array(String) COMMENT 'What the chat shows, in order: the JSON the app made of each' CODEC(ZSTD(3)),
  history Array(String) COMMENT 'The messages the model continues from, in order, as JSON' CODEC(ZSTD(3)),
  ingested_at DateTime64(3, 'UTC') DEFAULT now64(3)
) ENGINE = ReplicatedReplacingMergeTree('/clickhouse/tables/{shard}/chats/chats', '{replica}', version, is_deleted)
ORDER BY chat_id
SETTINGS min_age_to_force_merge_seconds = 3600, min_age_to_force_merge_on_partition_only = 1;
