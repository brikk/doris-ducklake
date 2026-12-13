# Safety invariants

Contracts the connector relies on to never return wrong rows. Each exists because the
alternative was observed to be silently wrong. Don't loosen one without a replacement
proof; the related finding ID points at [FINDINGS.md](FINDINGS.md).

## How ranges reach the BE

- Ranges are emitted as `table_format_type = "iceberg"` with `iceberg_params`, so the BE
  dispatches its Iceberg Parquet reader. That reader keys on Parquet field ids, which
  DuckLake writes as `field_id == column_id`. The alias is a transport choice, not a claim
  that DuckLake semantics equal Iceberg's (N01).
- `file_format_type=parquet` must be set at scan-node level; the per-range format string
  is not consulted for dispatch (N03).
- Never set a data range's top-level `TIcebergFileDesc.content` to 1 or 3; the BE routes
  those to a delete-file system-table reader. Delete descriptors go in `delete_files`.
- Scan-wide properties (schema dictionary, credentials) and per-range fields (path, deletes,
  `columns_from_path`) have different owners. Test with engine-prepopulated thrift, not
  only empty descriptors (N05).
- Nested columns need the complete parent-aware field-id tree in the schema dictionary.
  A scalar-only dictionary makes the BE fill populated nested roots with NULL, and a
  container field without its full subtree can crash the native reader (F12).
- Scan planning runs inside a controlled read session (`DucklakeReadSessionControl`) with
  hard-capped bounds (`planning.page-size` ≤ 1024, `planning.max-pages` ≤ 256,
  `planning.max-data-files` ≤ 4096, `planning.max-partition-values` ≤ 16384,
  `planning.max-path-bytes` ≤ 4 MiB, `planning.max-work-units` ≤ 100,000,
  `planning.timeout` in `250ms..30s`). Production JDBC planning drains active data files via
  `JdbcDucklakeCatalog.getDataFilesPage` and target-file partition values via
  `getFilePartitionValuesByFileIdsPage` with strict monotonic cursor validation and
  terminal empty pages, with no silent fallback to unbounded table-wide reads. `statsPrune`
  preflights active files under the same `REPEATABLE READ` session and charges inspected
  file count per predicate before each `findDataFileIdsInRange` call; per-file identity,
  hive-path, and bucket expansions charge work before indexing or parsing. Exceeding any
  bound fails closed before returning ranges.
- `catalog.connection-timeout` disallows HikariCP's unbounded `0` sentinel and must lie in
  `250ms..planning.timeout` (automatically tightened when unset alongside a shorter
  `planning.timeout`) so pool acquisition cannot defeat the planning deadline.
- `planScan` registers an immediate non-blocking sticky signal on API30
  `ConnectorScanContext.whenCancelled` and dispatches JDBC `DucklakeReadSessionControl.cancel()`
  asynchronously on a bounded lifecycle-owned daemon executor shut down on `DuckLakeConnector.close()`.
  On Doris's current synchronous `PluginDrivenScanNode` path, the engine supplies an unwired
  default `ConnectorScanContext` (so `KILL QUERY` does not invoke `whenCancelled` today);
  bounded statement/connection timeouts and cooperative thread interruption remain the active
  live safeguards.
- `applyFilter` records the exact excluded file-id complement (`prunedExcludedFileIds`)
  from its bounded active-file snapshot so concurrent F07 rewrites or inline flushes
  introducing new file IDs at the pinned snapshot between `applyFilter` and `planScan` are
  conservatively retained for the BE to filter rather than silently dropped.
- Emitted scan ranges are point-in-time file references resolved in a read-only
  `REPEATABLE READ` catalog transaction that closes before execution — not physical file
  leases. Operators must keep snapshot and object retention grace periods longer than
  active query lifetimes.

## Refusals

Each of these throws rather than returning an approximate answer:

- **Inlined DELETEs** at the pinned snapshot: the BE cannot apply catalog-resident positions.
- **Inlined DATA** unless `experimental.inlined.reads=true` on a local-filesystem warehouse
  (dev/compose only; the FE writes a temp Parquet the BE must be able to open by path).
- **Historical reads over delete files** (F08): a delete file may hold positions from
  several snapshots and the reader applies all of them. A null `partial_max` is not
  proof of a single snapshot.
- **Partially compacted files** newer than the pin: rows from later snapshots are tagged
  by a hidden column the BE cannot filter on.
- **Nested columns** on time-travel reads or tables with `add_files` name mappings (F11/F12).
- **Mixed hive-layout and native partitioned files** in one table: `path_partition_keys`
  is scan-node-wide (F13).
- **NULL hive partition values**: the BE's path fill cannot represent SQL NULL.
- **Temporal values outside Doris's domain** in stats, defaults or inlined rows.
- **DuckLake 1.1 catalogs**, at connector creation and on any later session via the
  library's format admission.

## Metadata shortcuts

COUNT(*) is served from `record_count` and LIMIT trims the file list only when the
count is provably exact: latest snapshot, no filter of any kind, no delete files, no
partial files, no inlined rows or deletes. Any doubt falls through to a normal scan and
the `-1` row-count sentinel stays on every range so the BE counts by reading.

Table statistics are estimates: they do not subtract position deletes or add inlined rows.

## Pruning

File-level pruning only ever keeps a superset of matching files; the BE re-evaluates the
full predicate. Strict bounds are widened to inclusive; membership sets collapse to a
span; `LIKE 'abc%'` becomes `[abc, abd)`. Functions, REGEXP, NOT, IS NULL and
mixed-column ORs are not pruned on. TIMESTAMP_NS columns are not pruned on at all (F09).
Erased FE casts can still make a pruned range unsafe (F26); string ordering assumes
codepoint collation (F06).

## Writes and maintenance

- `expire_snapshots` is catalog-wide regardless of the named table, and says so in its
  result row. ALTER on one table is not catalog-wide authority (F02).
- `expire_snapshots` commits before cleanup runs; a cleanup failure must not be retried as
  another expiry. The error says to resume with `cleanUpExpiredObjects`.
- `cleanup_old_files` plans all eligible scheduled pages via `listScheduledFilePage`,
  scans retained DATA and DELETE references once, and scans protected (young/equal/future/undated)
  scheduled references via `listProtectedScheduledFileReferencePage` inside one pinned
  `readSession` under hard SQL page (`1..1024`) and aggregate entry/byte budgets before any
  deletion. Before live effects it verifies `currentSnapshotId` has not advanced and cancels
  exact retained-owned obsolete schedule tuples via `removeSelectedScheduledFiles` (never in
  dry runs; distinct from path-overlap and young/undated-scheduled deferred entries, which
  stay untouched and unacknowledged), then deletes eligible blobs and acknowledges exact
  succeeded tuples in bounded chunks outside the read session. Failed deletes keep their
  schedule rows for retry.
- `remove_orphan_files` pages both retained kinds (DATA and DELETE, resolved in table
  namespaces) and the complete scheduled queue (`listScheduledFileReferencePage`, including
  young and undated rows, resolved in the global catalog root namespace) inside one pinned
  `readSession`, validates `schemaId`/`tableId`/root scope containment, then streams
  `ListObjectsV2` pages charging every raw entry and directory marker before filtering.
  It deletes only `ducklake-*.{parquet,puffin,db}` objects with no `.lance` ancestor
  directory on the actual object path (never matching S3 bucket names), that no catalog row
  references, are not inside a referenced directory, and are older than the retention floor.
  Known paths are compared by scheme-independent identity with no key normalization;
  repeated-slash and dot-segment keys are refused because the S3 SDK rewrites them.
- Both `cleanup_old_files` and `remove_orphan_files` re-check `currentSnapshotId` in a fresh
  read session before live storage/queue effects to block committed concurrent imports (such
  as `add_files` of already-aged files) during scanning, honor thread/driver cancellation
  without swallowing `InterruptedException`, and fail closed on malformed or exceeded
  budgets before deletion. **Residual restriction (N10):** a snapshot check is not a
  reader/writer lease; an external writer committing after the snapshot re-check or holding
  unregistered aged objects still requires administrative coordination.
- The Postgres JDBC driver is registered once on the shared plugin classloader and never
  deregistered on catalog close; doing so breaks every other DuckLake catalog (N06).
- The INSERT commit is never retried and its files are never deleted on failure: the
  catalog may already own them.

## Tests and operations

- `parquet-format-structures` must precede the fat `fe-thrift` jar on test classpaths.
- A green smoke proves its enumerated assertions and receipts, not all types or the corpus.
- Loopback publication plus SSH is development containment, not tenant isolation.
- There is no automatic migration, hot reload or cleanup sweep in the stack; those are
  deliberate manual steps.
