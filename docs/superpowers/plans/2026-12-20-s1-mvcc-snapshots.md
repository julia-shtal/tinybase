# S1 Snapshot Reads Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Queries read a consistent snapshot of the database and never wait for the writer.

**Architecture:** The buffer pool keeps a before-image of every page a commit changes while at least one snapshot is open. A `Snapshot` reads pages as of its commit number, through a `PageReader`. B+trees can be opened on a `PageReader`, so a per-query catalog view built on a snapshot gives the executor a read-only database. The engine's reader-writer lock becomes a plain writer lock. Spec: `docs/superpowers/specs/2026-12-20-s1-mvcc-snapshots-design.md`.

**Tech Stack:** Java 21, JUnit 5, AssertJ, Maven wrapper.

**Working rules (from CONVENTIONS.md / memory):** branch `milestone/s1-mvcc-snapshots`; run `./mvnw` from the repo root with `-o`; before each commit run `./mvnw -o -q spotless:apply`; commit messages are Conventional Commits with **no** Co-Authored-By or other AI attribution lines; never push or merge. Do not use sed/perl with backslash escapes in this shell (use Edit; for simple renames use `sed -i 's/a[.]b(/c.d(/g'` with no backslashes), and grep afterwards because files mix LF and CRLF.

## File structure

| File | Change |
|---|---|
| `tinybase-storage/.../PageReader.java` | new: `PinnedPage fetch(int pageId)` |
| `tinybase-storage/.../Snapshot.java` | new: handle for a commit number; a `PageReader` and `AutoCloseable` |
| `tinybase-storage/.../VersionStore.java` | new: package-private store of before-images |
| `tinybase-storage/.../VersionStoreFullException.java` | new: `StorageException` when the cap is hit |
| `tinybase-storage/.../PinnedPage.java` | frame may be null (snapshot pages are read-only copies) |
| `tinybase-storage/.../BufferPool.java` | implements `PageReader`; `openSnapshot`, `fetchAt`, versions kept in `commit()` |
| `tinybase-storage/.../btree/BTree.java`, `Overflow.java` | read through a `PageReader`; `openAt` |
| `tinybase-sql/.../exec/PersistentCatalog.java` | `viewAt(Snapshot)` |
| `tinybase-sql/.../exec/Engine.java` | snapshot queries, plain writer lock |
| `tinybase-jdbc/.../TinyConnection.java`, `TinyDatabaseMetaData.java` | isolation report |
| `docs/DECISIONS.md`, `docs/architecture.md`, `README.md`, `PLAN.md` | docs |

Tests: `tinybase-storage/src/test/java/dev/tinybase/storage/SnapshotTest.java` (new), `.../btree/BTreeSnapshotTest.java` (new), `tinybase-sql/src/test/java/dev/tinybase/sql/exec/SnapshotEngineTest.java` (new), `TransactionEngineTest.java`, `JdbcDriverTest.java` (edited).

---

### Task 1: `PageReader`, and B+trees that read through it

No behavior change; the existing tests are the safety net.

**Files:**
- Create: `tinybase-storage/src/main/java/dev/tinybase/storage/PageReader.java`
- Modify: `BufferPool.java` (class declaration), `btree/BTree.java`, `btree/Overflow.java`
- Test: `tinybase-storage/src/test/java/dev/tinybase/storage/btree/BTreeSnapshotTest.java` (created in Task 3)

- [ ] **Step 1: Create `PageReader`**

```java
package dev.tinybase.storage;

/** A source of pinned pages: the live buffer pool, or a {@link Snapshot} of it. */
public interface PageReader {

  /** Pins page {@code pageId}; the handle must be closed. */
  PinnedPage fetch(int pageId);
}
```

- [ ] **Step 2: `BufferPool implements PageReader`**

In `BufferPool.java` change `public final class BufferPool {` to `public final class BufferPool implements PageReader {` and add `@Override` above `public synchronized PinnedPage fetch(int pageId)`.

- [ ] **Step 3: Make `BTree` read through a reader**

In `btree/BTree.java`:
1. Replace the fields and constructor:

```java
  private final BufferPool pool;
  private final PageReader reader;
  private final int rootPageId;
  private long modCount;

  private BTree(BufferPool pool, PageReader reader, int rootPageId) {
    this.pool = pool;
    this.reader = reader;
    this.rootPageId = rootPageId;
  }
```

2. In `create`, change `return new BTree(pool, page.pageId());` to `return new BTree(pool, pool, page.pageId());`.
3. Replace `open` with:

```java
  /** Opens the tree whose root is {@code rootPageId}. */
  public static BTree open(BufferPool pool, int rootPageId) {
    verifyRoot(pool, rootPageId);
    return new BTree(pool, pool, rootPageId);
  }

  /**
   * Opens the tree whose root is {@code rootPageId} for reading only, through {@code reader}, which
   * is usually a {@link dev.tinybase.storage.Snapshot}. Writing to the result throws {@link
   * IllegalStateException}.
   */
  public static BTree openAt(PageReader reader, int rootPageId) {
    verifyRoot(reader, rootPageId);
    return new BTree(null, reader, rootPageId);
  }

  private static void verifyRoot(PageReader reader, int rootPageId) {
    try (PinnedPage page = reader.fetch(rootPageId)) {
      PageType type = PageLayout.type(page.buffer());
      if (type != PageType.BTREE_LEAF && type != PageType.BTREE_INTERIOR) {
        throw new CorruptPageException(rootPageId, "not a B+tree page: " + type);
      }
    }
  }
```

4. Add `import dev.tinybase.storage.PageReader;` and run (no backslashes in the pattern):

```bash
sed -i 's/pool[.]fetch(/reader.fetch(/g' tinybase-storage/src/main/java/dev/tinybase/storage/btree/BTree.java
grep -n "pool[.]fetch\|reader[.]fetch" tinybase-storage/src/main/java/dev/tinybase/storage/btree/BTree.java
```

Expected: no `pool.fetch` left, every former call now `reader.fetch`.
5. `Overflow.read(pool, …)` and `Overflow.pages(pool, …)` are read paths; the other `pool.` uses in `BTree` (`allocate`, `free`) stay. Add a guard as the first statement of `put`, `delete` and `destroy`:

```java
    requireWritable();
```

and the method:

```java
  private void requireWritable() {
    if (pool == null) {
      throw new IllegalStateException("this tree is a read-only snapshot");
    }
  }
```

6. In every place `BTree` calls `Overflow.read(pool, …)` or `Overflow.pages(pool, …)` pass `reader` instead of `pool`.

- [ ] **Step 4: `Overflow` read paths take a `PageReader`**

In `btree/Overflow.java` change the signatures `static byte[] read(BufferPool pool, int head, int length)` to `static byte[] read(PageReader reader, int head, int length)` and `static int[] pages(BufferPool pool, int head, int length)` to `static int[] pages(PageReader reader, int head, int length)`, rename `pool.fetch(` to `reader.fetch(` inside those two methods only (`write` and `free` keep `pool`), and add `import dev.tinybase.storage.PageReader;`.

- [ ] **Step 5: Run the storage tests**

Run: `./mvnw -o -q -pl tinybase-storage test`
Expected: PASS (no test changed).

- [ ] **Step 6: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-storage
git commit -m "refactor: read B+trees through a PageReader"
```

---

### Task 2: Snapshots in the buffer pool

**Files:**
- Create: `Snapshot.java`, `VersionStore.java` (package `dev.tinybase.storage`)
- Modify: `PinnedPage.java`, `BufferPool.java`
- Test: `tinybase-storage/src/test/java/dev/tinybase/storage/SnapshotTest.java`

- [ ] **Step 1: Look at how the existing transaction test builds a pool**

Run: `sed -n 1,60p tinybase-storage/src/test/java/dev/tinybase/storage/TransactionTest.java`
Reuse its setup (temp file, `Pager.open(file, walFile)`, `Wal.open`, `new BufferPool`, `attachWal`) in the new test as a `@BeforeEach`. Name the fields `pool` and `pager`.

- [ ] **Step 2: Write the failing tests**

`SnapshotTest.java` (add the setup from Step 1; helper `write(int pageId, byte value)` pins the page, puts `value` at byte offset `PageLayout.HEADER_SIZE`, marks dirty; helper `read(PageReader r, int pageId)` returns that byte). If `PageLayout` has no `HEADER_SIZE`, use offset 100 (any offset past the page header and checksum fields; check the constants in `PageLayout`).

```java
  @Test
  void snapshotKeepsReadingTheOldPageAfterACommit() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(page, (byte) 2);
      pool.commit();

      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
      assertThat(read(pool, page)).isEqualTo((byte) 2);
    }
  }

  @Test
  void snapshotOpenedAfterTheCommitSeesTheNewPage() {
    int page = newCommittedPage((byte) 1);
    pool.begin();
    write(page, (byte) 2);
    pool.commit();
    try (Snapshot snapshot = pool.openSnapshot()) {
      assertThat(read(snapshot, page)).isEqualTo((byte) 2);
    }
  }

  @Test
  void snapshotNeverSeesTheChangesOfAnOpenTransaction() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(page, (byte) 2);

      assertThat(read(snapshot, page)).isEqualTo((byte) 1);

      pool.rollback();
    }
  }

  @Test
  void snapshotSeesTheOldestVersionAcrossSeveralCommits() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      for (byte value = 2; value <= 4; value++) {
        pool.begin();
        write(page, value);
        pool.commit();
      }
      assertThat(read(snapshot, page)).isEqualTo((byte) 1);
    }
  }

  @Test
  void versionsAreOnlyKeptWhileASnapshotIsOpen() {
    int page = newCommittedPage((byte) 1);
    pool.begin();
    write(page, (byte) 2);
    pool.commit();
    assertThat(pool.versionBytes()).isZero();

    Snapshot snapshot = pool.openSnapshot();
    pool.begin();
    write(page, (byte) 3);
    pool.commit();
    assertThat(pool.versionBytes()).isEqualTo(PageLayout.PAGE_SIZE);

    snapshot.close();
    assertThat(pool.versionBytes()).isZero();
  }

  @Test
  void snapshotPagesAreReadOnly() {
    int page = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot();
        PinnedPage pinned = snapshot.fetch(page)) {
      assertThatThrownBy(pinned::markDirty).isInstanceOf(IllegalStateException.class);
    }
  }

  @Test
  void closingASnapshotTwiceIsHarmless() {
    Snapshot snapshot = pool.openSnapshot();
    snapshot.close();
    snapshot.close();
    assertThat(pool.openSnapshotCount()).isZero();
  }
```

`newCommittedPage(byte v)`: `pool.begin(); int id; try (PinnedPage p = pool.allocate(PageType.BTREE_LEAF)) { id = p.pageId(); p.buffer().put(OFFSET, v); p.markDirty(); } pool.commit(); return id;`.

- [ ] **Step 3: Run to see them fail**

Run: `./mvnw -o -q -pl tinybase-storage test -Dtest=SnapshotTest`
Expected: compilation FAIL (`Snapshot`, `openSnapshot` missing).

- [ ] **Step 4: Create `VersionStore`**

```java
package dev.tinybase.storage;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;

/**
 * Before-images of pages, by page and by the number of the commit that replaced them. The version
 * stored under commit {@code c} is the content of the page just before commit {@code c}. Guarded by
 * the buffer pool's monitor.
 */
final class VersionStore {

  private final Map<Integer, TreeMap<Long, byte[]>> chains = new HashMap<>();
  private long bytes;

  void add(int pageId, long commit, byte[] before) {
    TreeMap<Long, byte[]> chain = chains.computeIfAbsent(pageId, id -> new TreeMap<>());
    if (chain.put(commit, before) == null) {
      bytes += before.length;
    }
  }

  /**
   * The content of {@code pageId} as of a snapshot taken after commit {@code snapshot}: the oldest
   * version made by a later commit, or null if the page has not changed since.
   */
  byte[] find(int pageId, long snapshot) {
    TreeMap<Long, byte[]> chain = chains.get(pageId);
    if (chain == null) {
      return null;
    }
    Map.Entry<Long, byte[]> entry = chain.higherEntry(snapshot);
    return entry == null ? null : entry.getValue();
  }

  /** Drops every version made by a commit up to and including {@code commit}. */
  void pruneUpTo(long commit) {
    Iterator<TreeMap<Long, byte[]>> chainIterator = chains.values().iterator();
    while (chainIterator.hasNext()) {
      TreeMap<Long, byte[]> chain = chainIterator.next();
      Iterator<byte[]> versions = chain.headMap(commit, true).values().iterator();
      while (versions.hasNext()) {
        bytes -= versions.next().length;
        versions.remove();
      }
      if (chain.isEmpty()) {
        chainIterator.remove();
      }
    }
  }

  long bytes() {
    return bytes;
  }
}
```

- [ ] **Step 5: Create `Snapshot`**

```java
package dev.tinybase.storage;

/**
 * The database as of one commit. Pages read through it never show later commits or the changes of
 * an open transaction. Close it when done so that old page versions can be dropped.
 */
public final class Snapshot implements PageReader, AutoCloseable {

  private final BufferPool pool;
  private final long commit;
  private boolean closed;

  Snapshot(BufferPool pool, long commit) {
    this.pool = pool;
    this.commit = commit;
  }

  /** The number of the last commit this snapshot includes. */
  long commit() {
    return commit;
  }

  /** Pins a private, read-only copy of the page as it was when the snapshot was taken. */
  @Override
  public PinnedPage fetch(int pageId) {
    if (closed) {
      throw new IllegalStateException("the snapshot is closed");
    }
    return pool.fetchAt(this, pageId);
  }

  @Override
  public void close() {
    if (!closed) {
      closed = true;
      pool.closeSnapshot(this);
    }
  }
}
```

(`closed` is only touched by the owning query thread. `close` may race with nothing else because a query closes its own snapshot.)

- [ ] **Step 6: `PinnedPage` for frame-less copies**

In `PinnedPage.java`: allow `frame == null`.

```java
  public void markDirty() {
    requireOpen();
    if (frame == null) {
      throw new IllegalStateException("page " + pageId + " belongs to a snapshot and is read-only");
    }
    pool.markDirty(frame);
  }

  @Override
  public void close() {
    if (!closed) {
      closed = true;
      if (frame != null) {
        pool.unpin(frame);
      }
    }
  }
```

- [ ] **Step 7: `BufferPool`: snapshots, versions, commit**

Add imports `java.util.TreeMap`. Add fields next to the others:

```java
  private final VersionStore versions = new VersionStore();
  private final TreeMap<Long, Integer> openSnapshots = new TreeMap<>();
  private long commitNumber;
```

Add methods (in the "transactions" section):

```java
  /** Takes a snapshot of the committed state; close it when done. */
  public synchronized Snapshot openSnapshot() {
    openSnapshots.merge(commitNumber, 1, Integer::sum);
    return new Snapshot(this, commitNumber);
  }

  synchronized void closeSnapshot(Snapshot snapshot) {
    openSnapshots.computeIfPresent(snapshot.commit(), (c, n) -> n == 1 ? null : n - 1);
    versions.pruneUpTo(openSnapshots.isEmpty() ? Long.MAX_VALUE : openSnapshots.firstKey());
  }

  /** Bytes of old page versions kept for open snapshots. */
  public synchronized long versionBytes() {
    return versions.bytes();
  }

  public synchronized int openSnapshotCount() {
    return openSnapshots.values().stream().mapToInt(Integer::intValue).sum();
  }

  /**
   * A private copy of the page as of {@code snapshot}: an old version if a later commit replaced
   * the page, else the committed content, which is the file's when the open transaction holds the
   * page in a changed frame (the pool never overwrites the file with uncommitted data).
   */
  synchronized PinnedPage fetchAt(Snapshot snapshot, int pageId) {
    if (pageId <= 0) {
      throw new IllegalArgumentException("page id " + pageId + " is not a data page");
    }
    ByteBuffer copy = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    byte[] old = versions.find(pageId, snapshot.commit());
    if (old != null) {
      copy.put(0, old);
    } else {
      Frame frame = pageTable.get(pageId);
      if (frame == null) {
        frame = loadFrame(pageId);
      } else {
        hits++;
      }
      if (frame.txnDirty) {
        pager.readPage(pageId, copy);
      } else {
        copy.put(0, frame.buffer, 0, PageLayout.PAGE_SIZE);
        frame.referenced = true;
      }
    }
    return new PinnedPage(this, null, pageId, copy);
  }
```

Refactor `fetch` so the load part is shared: replace the body of `fetch` after the id check with

```java
    Frame frame = pageTable.get(pageId);
    if (frame != null) {
      hits++;
    } else {
      frame = loadFrame(pageId);
    }
    return pin(frame);
```

and add

```java
  /** Reads a page that is not cached into a frame; counts a miss. */
  private Frame loadFrame(int pageId) {
    misses++;
    Frame frame = claimFrame();
    try {
      pager.readPage(pageId, frame.buffer);
    } catch (RuntimeException e) {
      frame.pageId = Frame.EMPTY;
      throw e;
    }
    frame.pageId = pageId;
    pageTable.put(pageId, frame);
    return frame;
  }
```

In `fetchAt` when `frame == null` the `loadFrame` already counted the miss. Edge: a page that is txnDirty and was not cached cannot happen (changed frames are never evicted), so `loadFrame` is only reached for committed content.

Now change `commit()`. Replace it with:

```java
  public synchronized void commit() {
    requireTransaction();
    List<Wal.PageChange> changes = new ArrayList<>();
    List<Frame> changed = new ArrayList<>();
    for (Frame frame : frames) {
      if (frame.txnDirty) {
        changed.add(frame);
      }
    }
    changed.sort((a, b) -> Integer.compare(a.pageId, b.pageId));
    boolean keepVersions = !openSnapshots.isEmpty();
    List<byte[]> before = new ArrayList<>();
    long lsn = wal.nextLsn();
    for (Frame frame : changed) {
      PageLayout.setLsn(frame.buffer, lsn);
      pager.readLenient(frame.pageId, scratch);
      diff(frame.pageId, scratch, frame.buffer, changes);
      if (keepVersions) {
        byte[] copy = new byte[PageLayout.PAGE_SIZE];
        scratch.get(0, copy);
        before.add(copy);
      }
    }
    if (!changes.isEmpty()) {
      wal.commit(changes);
      commitNumber++;
      for (int i = 0; i < before.size(); i++) {
        versions.add(changed.get(i).pageId, commitNumber, before.get(i));
      }
    }
    for (Frame frame : changed) {
      frame.txnDirty = false;
    }
    inTransaction = false;
    commits++;
    if (wal.size() > checkpointBytes) {
      checkpoint();
    }
  }
```

(`scratch.get(0, copy)` is the absolute bulk get, Java 13+; it does not move the position.)

- [ ] **Step 8: Run**

Run: `./mvnw -o -q -pl tinybase-storage test`
Expected: PASS, including `SnapshotTest`.

- [ ] **Step 9: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-storage
git commit -m "feat: buffer pool snapshots with page versions"
```

---

### Task 3: B+tree reads on a snapshot

**Files:**
- Test: `tinybase-storage/src/test/java/dev/tinybase/storage/btree/BTreeSnapshotTest.java`

- [ ] **Step 1: Look at an existing tree test for setup**

Run: `ls tinybase-storage/src/test/java/dev/tinybase/storage/btree/` and read the top of the first file (pool/WAL/begin/commit helpers). Reuse its setup; trees need a transaction to be changed, so each change below sits between `pool.begin()` and `pool.commit()`.

- [ ] **Step 2: Write the tests**

```java
  @Test
  void snapshotTreeKeepsTheOldContentWhileTheLiveTreeChanges() {
    BTree live = commitTree(1000);          // keys 0..999, value = key
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      pool.begin();
      for (int i = 0; i < 1000; i += 2) {
        live.delete(key(i));
      }
      live.put(key(5000), "new".getBytes(UTF_8));
      pool.commit();

      assertThat(count(old.scan())).isEqualTo(1000);
      assertThat(old.get(key(5000))).isEmpty();
      assertThat(old.get(key(4))).isPresent();
      assertThat(count(live.scan())).isEqualTo(501);
    }
  }

  @Test
  void snapshotTreeReadsOverflowValues() {
    BTree live = commitTree(0);
    byte[] big = new byte[10_000];
    java.util.Arrays.fill(big, (byte) 7);
    pool.begin();
    live.put(key(1), big);
    pool.commit();
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      pool.begin();
      live.put(key(1), new byte[] {1});
      pool.commit();

      assertThat(old.get(key(1))).contains(big);
    }
  }

  @Test
  void snapshotTreesRefuseWrites() {
    BTree live = commitTree(1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      BTree old = BTree.openAt(snapshot, live.rootPageId());
      assertThatThrownBy(() -> old.put(key(9), new byte[0]))
          .isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(() -> old.delete(key(0))).isInstanceOf(IllegalStateException.class);
      assertThatThrownBy(old::destroy).isInstanceOf(IllegalStateException.class);
    }
  }
```

Helpers: `key(int i)` = 4-byte big-endian (`ByteBuffer.allocate(4).putInt(i).array()`); `commitTree(int n)` begins, `BTree.create(pool)`, puts `n` keys with `key(i)` as value, commits, returns the tree; `count(BTreeCursor c)` counts `next()` until false.

- [ ] **Step 3: Run**

Run: `./mvnw -o -q -pl tinybase-storage test -Dtest=BTreeSnapshotTest`
Expected: PASS (Task 1 and 2 made it work). If a test fails, fix the tree/pool code, not the test.

- [ ] **Step 4: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-storage
git commit -m "test: B+tree reads on a snapshot"
```

---

### Task 4: Cap on stored versions

**Files:**
- Create: `VersionStoreFullException.java`
- Modify: `BufferPool.java`
- Test: `SnapshotTest.java`

- [ ] **Step 1: Write the failing test**

Add to `SnapshotTest`:

```java
  @Test
  void commitFailsWhenOldVersionsWouldExceedTheLimit() {
    pool.setMaxVersionBytes(PageLayout.PAGE_SIZE);
    int a = newCommittedPage((byte) 1);
    int b = newCommittedPage((byte) 1);
    try (Snapshot snapshot = pool.openSnapshot()) {
      pool.begin();
      write(a, (byte) 2);
      write(b, (byte) 2);

      assertThatThrownBy(pool::commit).isInstanceOf(VersionStoreFullException.class);
      pool.rollback();

      assertThat(read(snapshot, a)).isEqualTo((byte) 1);
      assertThat(read(pool, a)).isEqualTo((byte) 1);
    }
  }
```

- [ ] **Step 2: Run to see it fail**

Run: `./mvnw -o -q -pl tinybase-storage test -Dtest=SnapshotTest`
Expected: compilation FAIL (`setMaxVersionBytes`, `VersionStoreFullException`).

- [ ] **Step 3: Implement**

`VersionStoreFullException.java`:

```java
package dev.tinybase.storage;

/** A commit would keep more old page versions for open snapshots than the limit allows. */
public final class VersionStoreFullException extends StorageException {

  private static final long serialVersionUID = 1L;

  public VersionStoreFullException(long limitBytes) {
    super(
        "old page versions for open readers would exceed "
            + limitBytes
            + " bytes; the commit was refused, retry when long queries have finished");
  }
}
```

In `BufferPool` add the field `private long maxVersionBytes = 64L << 20;`, the setter

```java
  /** Limits the memory used for old page versions; a commit that would exceed it fails. */
  public synchronized void setMaxVersionBytes(long limit) {
    this.maxVersionBytes = limit;
  }
```

and in `commit()`, directly after `boolean keepVersions = ...;` add

```java
    if (keepVersions
        && versions.bytes() + (long) changed.size() * PageLayout.PAGE_SIZE > maxVersionBytes) {
      throw new VersionStoreFullException(maxVersionBytes);
    }
```

(Commit's contract already says: if it throws, roll back.)

- [ ] **Step 4: Run and commit**

Run: `./mvnw -o -q -pl tinybase-storage test`
Expected: PASS.

```bash
./mvnw -o -q spotless:apply
git add tinybase-storage
git commit -m "feat: limit the memory of old page versions"
```

---

### Task 5: A catalog view on a snapshot

**Files:**
- Modify: `tinybase-sql/src/main/java/dev/tinybase/sql/exec/PersistentCatalog.java`
- Modify: `Engine.java` (expose the pool's snapshot; later)
- Test: `tinybase-sql/src/test/java/dev/tinybase/sql/exec/SnapshotEngineTest.java` (Task 7)

`PersistentCatalog` keeps its live behavior. A view is a second `PersistentCatalog` whose tree and all table/index trees are opened with `BTree.openAt`.

- [ ] **Step 1: Refactor the constructor and `load()`**

In `PersistentCatalog` add a field `private final PageReader reader;` and change `BTree.open(pool, x)` inside `load()` to `open(x)` with a helper:

```java
  private BTree open(int root) {
    return pool == null ? BTree.openAt(reader, root) : BTree.open(pool, root);
  }
```

Constructor for the live catalog sets `this.reader = pool;` first. Add the private constructor for views:

```java
  private PersistentCatalog(PageReader reader, int catalogRoot) {
    this.pool = null;
    this.reader = reader;
    this.tree = BTree.openAt(reader, catalogRoot);
    load();
  }

  /**
   * A read-only copy of the schema as of {@code snapshot}. The catalog root never moves after the
   * database is created, so the current one is the root at the snapshot.
   */
  PersistentCatalog viewAt(Snapshot snapshot) {
    return new PersistentCatalog(snapshot, tree.rootPageId());
  }
```

`pool` is `final BufferPool pool` already; it is null in a view, so every writing method (`createTable`, `dropTable`, `analyze`, …) would fail at `BTree.create(null)`; guard instead with one check at the top of each of `createTable`, `createIndex`, `dropIndex`, `dropTable`, `analyze`:

```java
    requireLive();
```

```java
  private void requireLive() {
    if (pool == null) {
      throw new IllegalStateException("this catalog is a read-only view");
    }
  }
```

Add imports `dev.tinybase.storage.PageReader` and `dev.tinybase.storage.Snapshot`.

- [ ] **Step 2: Compile and run existing tests**

Run: `./mvnw -o -q -pl tinybase-storage,tinybase-sql test`
Expected: PASS.

- [ ] **Step 3: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-sql
git commit -m "feat: read-only catalog view on a snapshot"
```

---

### Task 6: The engine runs queries on snapshots

**Files:**
- Modify: `Engine.java`
- Test: `tinybase-sql/src/test/java/dev/tinybase/sql/exec/SnapshotEngineTest.java`

- [ ] **Step 1: Write the failing tests**

Model the setup on `TransactionEngineTest` (temp file, `Engine.open(file)`, helper `count(String table)` that runs `SELECT COUNT(*) FROM <table>` and returns the first cell as `long`). Tests:

```java
  @Test
  void readersDoNotWaitForAnOpenTransaction() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1)");
    engine.execute("BEGIN");
    engine.execute("INSERT INTO t VALUES (2), (3)");

    Future<Long> reader = executor.submit(() -> count("t"));

    assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(1L);
    assertThat(count("t")).isEqualTo(3L);   // the writer sees its own rows
    engine.execute("ROLLBACK");
  }

  @Test
  void countsSeenByAReaderOnlyGrowAndAreWholeCommits() throws Exception {
    engine.execute("CREATE TABLE t (a INT PRIMARY KEY)");
    AtomicBoolean done = new AtomicBoolean();
    Future<Long> reader =
        executor.submit(
            () -> {
              long last = 0;
              while (!done.get()) {
                long now = count("t");
                assertThat(now % 10).isZero();   // each commit adds 10 rows
                assertThat(now).isGreaterThanOrEqualTo(last);
                last = now;
              }
              return last;
            });
    for (int i = 0; i < 200; i++) {
      engine.execute("BEGIN");
      for (int j = 0; j < 10; j++) {
        engine.execute("INSERT INTO t VALUES (?)", i * 10 + j);
      }
      engine.execute("COMMIT");
    }
    done.set(true);
    assertThat(reader.get(10, TimeUnit.SECONDS)).isLessThanOrEqualTo(2000L);
    assertThat(count("t")).isEqualTo(2000L);
  }
```

The remaining tests:

```java
  @Test
  void readerKeepsWorkingWhileATransactionDropsAndCreatesTables() throws Exception {
    engine.execute("CREATE TABLE t (a INT)");
    engine.execute("INSERT INTO t VALUES (1), (2)");
    engine.execute("BEGIN");
    engine.execute("DROP TABLE t");
    engine.execute("CREATE TABLE t (a INT, b INT)");

    Future<Long> reader = executor.submit(() -> count("t"));

    assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(2L);
    engine.execute("COMMIT");
    assertThat(count("t")).isZero();
  }

  @Test
  void accountsAlwaysAddUpWhileMoneyMoves() throws Exception {
    engine.execute("CREATE TABLE account (id INT PRIMARY KEY, balance INT)");
    engine.execute("INSERT INTO account VALUES (1, 500), (2, 500)");
    AtomicBoolean done = new AtomicBoolean();
    List<Future<Long>> readers = new ArrayList<>();
    for (int r = 0; r < 4; r++) {
      readers.add(
          executor.submit(
              () -> {
                long checks = 0;
                while (!done.get()) {
                  Result sum = engine.execute("SELECT SUM(balance) FROM account");
                  assertThat(sum.rows().get(0)[0]).isEqualTo(1000L);
                  checks++;
                }
                return checks;
              }));
    }
    for (int i = 0; i < 300; i++) {
      engine.execute("BEGIN");
      engine.execute("UPDATE account SET balance = balance - 7 WHERE id = 1");
      engine.execute("UPDATE account SET balance = balance + 7 WHERE id = 2");
      engine.execute("COMMIT");
    }
    done.set(true);
    for (Future<Long> reader : readers) {
      assertThat(reader.get(10, TimeUnit.SECONDS)).isPositive();
    }
  }
```

Use an `ExecutorService executor = Executors.newFixedThreadPool(5)` field shut down in `@AfterEach`. Check `Result`'s accessor names (`rows()`) with `grep -n "record Result\|rows" tinybase-sql/src/main/java/dev/tinybase/sql/exec/Result.java` and adjust.

- [ ] **Step 2: Run to see them fail**

Run: `./mvnw -o -q -pl tinybase-sql test -Dtest=SnapshotEngineTest`
Expected: `readersDoNotWaitForAnOpenTransaction` and `readerKeepsWorking...` FAIL or time out (readers block today).

- [ ] **Step 3: Change the engine**

In `Engine.java`:

1. Replace the lock: `private final ReentrantLock lock = new ReentrantLock();` and the import `java.util.concurrent.locks.ReentrantLock` (remove the read-write import). Replace `lock.writeLock().lock()` / `.unlock()` with `lock.lock()` / `lock.unlock()` everywhere (use Edit or `sed -i 's/lock[.]writeLock()[.]/lock./g'`), `lock.isWriteLockedByCurrentThread()` with `lock.isHeldByCurrentThread()`.
2. Add a helper that runs a read function on a snapshot catalog:

```java
  /**
   * Runs {@code work} against a catalog as of now and holds no lock while it runs. The thread that
   * has a transaction open reads the live catalog instead, so it sees its own changes.
   */
  private <T> T read(java.util.function.Function<PersistentCatalog, T> work) {
    if (closed) {
      throw new SqlExecutionException("the database is closed");
    }
    if (hasOpenTransaction()) {
      return work.apply(catalog);
    }
    try (Snapshot snapshot = pool.openSnapshot()) {
      return work.apply(catalog.viewAt(snapshot));
    }
  }
```

The snapshot is opened without the writer lock on purpose: a reader must not wait for an open transaction. `BufferPool.openSnapshot` only takes the pool's monitor, which the writer holds for single calls. Make the field `closed` `volatile` (it is set in `close()` under the lock and read here without it). A reader that passed the check just before `close()` may still run against a closing pager; closing while queries run is a caller error, and the JDBC layer closes the database only after its last connection is closed. Do not add more machinery. Add the import `dev.tinybase.storage.Snapshot`.

3. Replace `query`:

```java
  private Result query(Statement statement, Object[] params) {
    return read(view -> run(new Binder(view).bind(statement), params, view));
  }
```

`run`, `select`, `explain`, `modification`, `analyze` currently use the `catalog` field. Change their signatures to take the catalog: `run(BoundStatement bound, Object[] params, PersistentCatalog cat)`, `select(…, cat)`, `explain(…, cat)`, `modification(…, cat)`, using `cat` instead of the field inside them (`new Planner(cat, params)`, `Planner.accessFor(cat.tableInfo(table), …)`, `new Dml(cat, params)`, `cat.createTable`, …). In `change` and `inTransaction` pass `catalog`.
4. `describe`, `tables()`, `indexes()` use `read(view -> …)` instead of the read lock (`tables()`: `read(v -> v.allTables().stream().map(t -> t.schema).toList())`; `indexes()`: `read(PersistentCatalog::allIndexes)`; `describe`: wrap the switch in `read`). `verifyIntegrity()` takes the writer lock: `lock.lock(); try { IntegrityCheck.run(catalog); } finally { lock.unlock(); }`.
5. Update the class Javadoc paragraph "Concurrency": queries run on a snapshot taken when they start and never wait for a writer or see uncommitted data; writes and transactions are exclusive (one at a time); a thread with an open transaction reads its own changes; transaction statements belong to the thread that issued BEGIN.

- [ ] **Step 4: Update the old blocking test**

In `TransactionEngineTest` the test `otherThreadsWaitForTheWriterAndNeverSeeUncommittedRows` asserts the reader waits. Rename it `otherThreadsDoNotWaitForTheWriterAndNeverSeeUncommittedRows` and change the body so the reader returns `0L` while the transaction is open (`assertThat(reader.get(5, TimeUnit.SECONDS)).isEqualTo(0L)`), then after `COMMIT` a fresh `count("t")` is `3L`. Remove the `started` latch, the sleep and the `isDone` assertion.

- [ ] **Step 5: Run the whole SQL module**

Run: `./mvnw -o -q -pl tinybase-storage,tinybase-sql test`
Expected: PASS, including the differential tests and `SnapshotEngineTest`. If a test hangs, take a thread dump with `jstack` before changing anything.

- [ ] **Step 6: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-sql
git commit -m "feat: run queries on snapshots without waiting for writers"
```

---

### Task 7: Isolation level in the JDBC driver

READ COMMITTED per statement is what autocommit connections now get; a manual-commit connection still runs its transaction as the exclusive writer, which is stronger, so the driver accepts both levels.

**Files:**
- Modify: `TinyConnection.java:299-310`, `TinyDatabaseMetaData.java:275-283`
- Test: `JdbcDriverTest.java` lines near 533, 568, 580, 744-749

- [ ] **Step 1: Update the tests first**

In `JdbcDriverTest`:
- line ~533: remove the `setTransactionIsolation(TRANSACTION_READ_COMMITTED)` `assertThatThrownBy` and replace it with `assertThatThrownBy(() -> c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ)).isInstanceOf(SQLFeatureNotSupportedException.class);`
- line ~568: expect `Connection.TRANSACTION_READ_COMMITTED` as the default.
- line ~580: keep `c.setTransactionIsolation(Connection.TRANSACTION_SERIALIZABLE);` and add after it `assertThat(c.getTransactionIsolation()).isEqualTo(Connection.TRANSACTION_SERIALIZABLE); c.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);`
- lines ~744-749: `supportsTransactionIsolationLevel(READ_COMMITTED)` is `true`, `(SERIALIZABLE)` is `true`, `(REPEATABLE_READ)` is `false`, default is `TRANSACTION_READ_COMMITTED`.

Run: `./mvnw -o -q -pl tinybase-jdbc test -Dtest=JdbcDriverTest`
Expected: FAIL on those assertions.

- [ ] **Step 2: Change the driver**

`TinyConnection`: add the field `private int isolation = TRANSACTION_READ_COMMITTED;` and

```java
  @Override
  public void setTransactionIsolation(int level) throws SQLException {
    checkOpen();
    if (level != TRANSACTION_READ_COMMITTED && level != TRANSACTION_SERIALIZABLE) {
      throw new SQLFeatureNotSupportedException(
          "only TRANSACTION_READ_COMMITTED and TRANSACTION_SERIALIZABLE are supported");
    }
    isolation = level;
  }

  @Override
  public int getTransactionIsolation() throws SQLException {
    checkOpen();
    return isolation;
  }
```

`TinyDatabaseMetaData`: `supportsTransactionIsolationLevel` returns `level == Connection.TRANSACTION_READ_COMMITTED || level == Connection.TRANSACTION_SERIALIZABLE`; `getDefaultTransactionIsolation` returns `Connection.TRANSACTION_READ_COMMITTED`.

- [ ] **Step 3: Run the JDBC and PG modules**

Run: `./mvnw -o -q -pl tinybase-jdbc,tinybase-pg test`
Expected: PASS.

- [ ] **Step 4: Commit**

```bash
./mvnw -o -q spotless:apply
git add tinybase-jdbc docs
git commit -m "feat: report READ COMMITTED as the default isolation level"
```

---

### Task 8: Benchmark, docs, full verification

**Files:**
- Modify: `docs/DECISIONS.md`, `docs/architecture.md`, `README.md`, `PLAN.md`
- Maybe modify: `tinybase-bench` (add one workload)

- [ ] **Step 1: Benchmark reads with a concurrent writer**

Run: `ls tinybase-bench/src/main/java/dev/tinybase/bench` and read the workload that runs point lookups. Add a macro workload `readsWhileWriting`: 4 reader threads run point lookups for 3 s while one thread commits small update transactions in a loop; report reads per second. Run it on this branch and on `main` (`git stash` is not needed: `git worktree add ../tinybase-main main` then run there) and note both numbers; they vary about 15 % between runs, so run each three times and quote the range.

- [ ] **Step 2: DECISIONS.md rows**

Append rows (date `2026-12-20`; columns decision, reason, alternatives, matching the table at the top of the file):
1. Snapshot reads by page versions in the buffer pool; per-row MVCC and copy-on-write trees rejected (row format, B+tree and recovery would all change); still one writer.
2. A query takes a snapshot when it starts and uses a catalog view built from it; the thread with an open transaction reads the live state.
3. Old versions live in memory, 64 MiB cap; a commit that would exceed it fails and rolls back rather than cancel readers.
4. Isolation: READ COMMITTED per statement is the default; a manual-commit JDBC connection still holds the writer role from its first statement (so it is effectively serializable); SERIALIZABLE is still accepted. Snapshot per read-only transaction is not done.
5. Closing the engine while queries run is a caller error.

Also edit the 2026-12-16 concurrency row and the 2026-12-18 SQLSTATE/isolation row by appending "Superseded by S1: see below" (do not delete history).

- [ ] **Step 3: architecture.md, README.md, PLAN.md**

In `docs/architecture.md` add a short section "Snapshot reads" with a Mermaid sequence of reader / pool / writer (open snapshot, commit saves before-image, reader reads version) and update any sentence that says readers wait for open transactions. In `README.md` update the transactions/concurrency paragraph the same way. In `PLAN.md` change the S1 entry to: `S1 Snapshot reads (done; page versions in the buffer pool, one writer, see docs/DECISIONS.md)`. Check `grep -n -i "readers\|read lock\|reader-writer" README.md docs/*.md` and fix every stale statement.

- [ ] **Step 4: Full verification**

Run: `./mvnw -o verify`
Expected: BUILD SUCCESS (Spotless, SpotBugs, JaCoCo, all modules, differential and crash tests). If JaCoCo warns "does not match", delete `target/jacoco*.exec` and rerun. Report the number of tests and any failure with its output.

- [ ] **Step 5: Commit**

```bash
git add -A
git commit -m "docs: snapshot reads (S1) in decisions, architecture and readme"
```

- [ ] **Step 6: Stop and report**

Do not merge or push. Update the memory file `project-m6-progress` (S1 done on branch `milestone/s1-mvcc-snapshots`, waiting for the user to merge) and tell the user.

---

## Self-review

**Spec coverage:** snapshot numbering and version store (Task 2); `fetch` as-of semantics and skipping uncommitted frames (Task 2 `fetchAt`); catalog view (Task 5); engine lock change and own-transaction reads (Task 6); isolation report (Task 7); memory cap (Task 4); recovery unchanged (nothing touches the WAL; `commit()` keeps its logging); tests from the spec: pool unit tests (2), engine tests (6), stress test `accountsAlwaysAddUpWhileMoneyMoves` (6), DDL during a query (6), differential and crash tests via `verify` (8), benchmark (8). Not covered on purpose: the spec's "pager header read through the same path" — the catalog root never moves, so no task reads the header through a snapshot (`viewAt` uses the live root).

**Known risks to watch while executing:** (1) `Pager.readPage` verifies the checksum of the file copy; a page that a committed-dirty frame holds but the file lacks is read from the frame (not `txnDirty`), so this path is only used for changed frames, whose before-image `beforeWrite` forced to the file. (2) `Dml`/`Planner` caches or statics holding a `PersistentCatalog` would leak a view; grep for fields of that type before Task 6 Step 3. (3) `TableInfo.nextRowid` is per-`TableInfo` state used by writers only; views never insert.
