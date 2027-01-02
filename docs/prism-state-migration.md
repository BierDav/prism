# Migrate Prism host state

Use a maintenance window. The old installation and the new job owner must never execute the same pending work concurrently. Keep the original database, host journals, T3 sessions and configuration until a restore has been verified.

## Rehearse offline

1. Identify the active writer and compare outstanding requests, grants, approvals, deliveries and launch records across hosts. Resolve divergent records before selecting the source. A complete table manifest alone cannot prove every host had synchronized.
2. Use a consistent backup from a stopped installation. Work on a private disposable copy. The legacy SDK can modify a database it opens. Keep the backup and exported files encrypted at rest and restrict access to the service account.
   Include the SQLite database, the installation identity in `prism-identity.key` and the complete `secrets/` directory from the same installation. The legacy reader needs its table keys even when the SQLite integrity check succeeds. Keep the copy private and run the exporter offline. Never copy a live SQLite database file alone while WAL is enabled.

   For an online rehearsal, use SQLite’s backup API with a read transaction. Verify that the identity and reader key files remain unchanged throughout the snapshot. Discard the copy if they change. The final cutover still requires stopping the old writers and taking a fresh backup.

3. From the Prism checkout, run the following commands with absolute paths. The exporter builds the legacy reader from the pinned Git revision. The runtime and importer use the new workspace.

~~~sh
umask 077
scripts/migration/export.sh "$REPLICA_COPY" "$EXPORT_FILE"
cargo run --locked -p prism-state --bin prism-state-import -- "$EXPORT_FILE" "$FRESH_DIRECTORY"
~~~

4. Confirm the source and destination agree on all 56 table counts and values. The importer verifies the manifest, opaque IDs and copied values before committing the imported marker. It rejects an empty export and existing domain data. Restore a separate backup into another fresh directory and compare it before proceeding.

## Prepare manually configured e-readers

Fleet does not enroll the e-reader. Back up /var/local/prism/config.json before upgrading it. Keep the device name, configure a fresh local directory and supply hosts, tokenFile and caFile for the host API. Use an empty caFile for public certificate authorities. Remove obsolete replication fields because the reader rejects unknown keys. Preserve the old data directory for rollback.

## Cut over

1. Pause clients and incoming work, stop legacy executors and hosts, and take final consistent backups. Repeat the export and import using the final source. Keep each host’s files separate. The Fleet state root is /var/lib/prism-host on Linux and ~/Library/Application Support/prism-host on macOS.
2. Import the shared database into the owner’s state directory under that root. Leave the old replica directory intact. Other hosts use independent local stores. Preserve the t3 directory on every host.
3. Before starting any new host, copy its own replica/device-requests directory to state/device-requests if the source exists. Carry over that host’s t3-sessions.json, projects.json and default-model.json when present. Preserve private permissions, compare every file byte for byte and stop if the destination already contains conflicting receipts. Never combine journals from different hosts. Reconcile uncertain launches against the original T3 environment. Keep the original request IDs.
4. Confirm Fleet names exactly one job owner and requires the verified import there. Confirm the new Prism package is pinned, the publisher has its signing and device keys, and the phone has the matching trust material. Keep the TV on Fleet’s existing update-only path.
5. Start the owner and verify its health and pending counts. Start the remaining hosts. Verify direct T3 operations with the owner unreachable, receipt recovery after restart, signed settings rollback protection and S3 audio followed by JSON. Check that an approved action and an already accepted launch each execute once. Resume ingress and clients only after reconciliation.

## Recover

Before new writes, stop the new services and restore the old configuration and untouched backups together. After any new writes, first preserve the new SQLite databases including WAL files and each host’s request journal with services stopped. Reconcile approvals, scheduled occurrences, external effects and T3 receipts before restarting a writer. A stale backup can repeat deliveries. Keep uncertain work paused until its outcome is established.
