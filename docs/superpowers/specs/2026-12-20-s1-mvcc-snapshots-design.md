# S1: snapshot reads for TinyBase (design)

## Goal
Readers never wait for a writer and never see uncommitted data. Each query sees the database as of
the moment it started, even if a transaction commits while the query runs. There is still one writer
at a time. Today `Engine` uses a reader-writer lock, and an open `BEGIN` blocks every reader
(DECISIONS.md, 2026-12-16).

## Approach: page versions
A snapshot is the number of the last commit when the reader starts. The buffer pool keeps the
before-image of a page when a commit changes it and some open snapshot still needs it.

- `BufferPool` has a commit sequence number, increased by every commit that changes pages.
- `commit()` already reads the old content of every changed page into `scratch` to diff it. If at
  least one snapshot is open, it also stores a copy of that page in a `VersionStore` under
  `(pageId, commitSeq)`. With no open snapshot nothing is copied.
- `openSnapshot()` returns a `Snapshot` (the current sequence number) and counts it as open.
  `Snapshot.close()` removes it and drops versions that no remaining snapshot can need.
- `fetch(pageId, snapshot)` returns the oldest stored version of the page with a sequence number
  greater than the snapshot's. If none exists, the page has not changed since the snapshot began,
  so the current frame is used. The result is read-only (`PinnedPage` with writes refused).
- The writer's uncommitted frames (`txnDirty`) are never visible to snapshot reads. By the existing
  no-steal rule the committed content of such a page is still available from the file or from
  the version store, so a reader that fetches it from the cache must skip a `txnDirty` frame and
  read the committed bytes (file, or the version taken at `begin()` of the first change).
- The pager header (catalog root, free-list head) is read through the same path.

Alternatives: per-row version chains (changes row format, B+tree and recovery; too large for one
stretch goal) and copy-on-write B+trees (changes every tree operation).

## Engine changes
- A query takes no lock on the writer. It opens a snapshot, binds and runs against a read-only view
  of the catalog and the trees built on that snapshot, then closes the snapshot.
- `PersistentCatalog` is the hard part: it caches table and index roots in memory and `reload()`s
  after a rollback. A snapshot query needs a catalog as of its snapshot. Plan: the catalog tree
  itself is read through the snapshot, so a query builds a small immutable `CatalogView` per
  query (cheap: the catalog is a single B+tree). The writer keeps using the live catalog.
- Writers still serialize on the write lock. The reader-writer lock is replaced by a plain
  write lock.
- A query inside the writer's own transaction (same thread) reads the live state, so it sees its
  own changes.
- The JDBC driver and PG server need no change. Their isolation report changes from `SERIALIZABLE`
  to `READ COMMITTED` per statement (each statement takes a new snapshot; the driver does not open
  a snapshot per transaction). Snapshot per transaction for read-only transactions is a possible
  follow-up and is out of scope.

## Memory
Versions are kept in memory in a `VersionStore`. A long reader during a heavy write load grows it. A
limit (`maxVersionBytes`, default 64 MiB) makes the writer's commit fail with a clear error rather
than run out of memory; the reader is never cancelled. Logged in DECISIONS.md.

## Recovery and crash safety
Versions live only in memory and are rebuilt from nothing after a restart: no snapshots survive a
crash, so the WAL, checkpoint and recovery code does not change. Checkpoint still must not be
blocked by readers: it writes the current pages, and versions stay in memory.

## Tests
- Unit tests (`BufferPool`): a snapshot opened before a commit still reads the old page after the
  commit; a snapshot opened after reads the new one; versions are freed on close; with no snapshot
  no copy is made.
- Engine tests: a reader runs while another thread has an open `BEGIN` with inserts and sees none;
  a long query (iterating) sees a consistent table while a writer commits updates and deletes;
  DDL (`CREATE TABLE`, `DROP TABLE`) in a transaction does not disturb a running query.
- Concurrency stress test: N readers check an invariant (sum of two accounts) while a writer moves
  money between them in transactions; the invariant must hold in every read. Run for a fixed number
  of iterations.
- Differential tests and the crash test must still pass unchanged.
- Benchmark: read throughput with a concurrent writer, before and after.

## Out of scope
Multiple concurrent writers, write-write conflict detection, per-row versions, serializable
isolation for read-write transactions, snapshot per transaction.
