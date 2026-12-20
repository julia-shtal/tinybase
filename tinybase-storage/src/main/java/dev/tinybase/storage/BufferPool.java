package dev.tinybase.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A fixed number of in-memory page frames in front of a {@link Pager}.
 *
 * <p>Pages are pinned while in use and cannot be evicted. Unpinned frames are reclaimed with the
 * clock algorithm: a hand sweeps the frames, gives a recently used frame a second chance by
 * clearing its reference bit, and evicts the first unpinned frame whose bit is already clear. Dirty
 * victims are written back before reuse. All methods are synchronized; callers coordinate access to
 * the content of a pinned page themselves.
 *
 * <p>The pool also carries the pager's own pages (header and free list), so allocation, freeing and
 * the catalog root change through frames like any other page.
 *
 * <h2>Transactions</h2>
 *
 * With a {@link Wal} attached ({@link #attachWal}), every change must happen between {@link
 * #begin()} and {@link #commit()} or {@link #rollback()}. The policy is no-steal, force-log-at-
 * commit:
 *
 * <ul>
 *   <li>A frame dirtied by the open transaction is never evicted or written to the data file, so
 *       the file keeps the state before the transaction. A transaction can therefore change at most
 *       as many pages as the pool has frames.
 *   <li>A frame that was already dirty from an earlier committed transaction is written to the file
 *       when the new transaction first pins or overwrites it, so the file holds the exact before
 *       image of every page the transaction changes.
 *   <li>{@link #commit()} compares each changed page with the file, logs the changed byte ranges
 *       and a commit record, and forces the log. Only then are the changes durable; the pages
 *       themselves are written later by eviction or by a checkpoint.
 *   <li>{@link #rollback()} drops the changed frames; the next access reads the old state.
 * </ul>
 *
 * <p>Without a WAL the pool behaves like a plain cache and every change is immediately eligible for
 * write-back.
 */
public final class BufferPool implements PageReader {

  private static final int DIFF_MERGE_GAP = 16;

  private final Pager pager;
  private final Frame[] frames;
  private final Map<Integer, Frame> pageTable = new HashMap<>();
  private final ByteBuffer scratch = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
  private Wal wal;
  private long checkpointBytes = Long.MAX_VALUE;
  private long maxVersionBytes = 64L << 20;
  private boolean inTransaction;
  private int clockHand;
  private long hits;
  private long misses;
  private long evictions;
  private long commits;
  private long checkpoints;
  private final VersionStore versions = new VersionStore();
  private final TreeMap<Long, Integer> openSnapshots = new TreeMap<>();
  private long commitNumber;

  public BufferPool(Pager pager, int frameCount) {
    if (frameCount < 1) {
      throw new IllegalArgumentException("frameCount must be positive: " + frameCount);
    }
    this.pager = pager;
    this.frames = new Frame[frameCount];
    for (int i = 0; i < frameCount; i++) {
      frames[i] = new Frame();
    }
    pager.setPageIo(new PoolIo());
  }

  /**
   * Turns on transactions. After this, changing a page outside {@link #begin()} fails. The log is
   * emptied by a checkpoint once it grows beyond {@code checkpointBytes}.
   */
  public synchronized void attachWal(Wal wal, long checkpointBytes) {
    this.wal = wal;
    this.checkpointBytes = checkpointBytes;
  }

  /** Pins page {@code pageId}, reading it from disk if it is not cached. */
  @Override
  public synchronized PinnedPage fetch(int pageId) {
    if (pageId <= 0) {
      throw new IllegalArgumentException("page id " + pageId + " is not a data page");
    }
    Frame frame = pageTable.get(pageId);
    if (frame != null) {
      hits++;
    } else {
      frame = loadFrame(pageId);
    }
    return pin(frame);
  }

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

  /**
   * Allocates a page, either a recycled one from the free list or a new one at the end of the file,
   * and returns it pinned, zeroed, typed and marked dirty.
   */
  public synchronized PinnedPage allocate(PageType type) {
    requireWritable();
    int pageId = pager.allocate();
    Frame frame = frameFor(pageId, true);
    beforeWrite(frame);
    PageLayout.init(frame.buffer, type);
    makeDirty(frame);
    return pin(frame);
  }

  /** Puts a page on the free list. Its content is replaced by a free-page image. */
  public synchronized void free(int pageId) {
    requireWritable();
    Frame frame = pageTable.get(pageId);
    if (frame != null && frame.pinCount > 0) {
      throw new IllegalStateException("page " + pageId + " is pinned");
    }
    pager.free(pageId);
  }

  /** Writes every dirty page to the file and syncs it. Not allowed inside a transaction. */
  public synchronized void flushAll() {
    if (inTransaction) {
      throw new IllegalStateException("cannot flush inside a transaction");
    }
    for (Frame frame : frames) {
      writeBackIfDirty(frame);
    }
    pager.sync();
  }

  // ---- transactions ----

  /** Starts the transaction; changes are private to it until {@link #commit()}. */
  public synchronized void begin() {
    requireWal();
    if (inTransaction) {
      throw new IllegalStateException("a transaction is already open");
    }
    inTransaction = true;
  }

  public synchronized boolean inTransaction() {
    return inTransaction;
  }

  /**
   * Makes the changes of the transaction durable. If this throws, the transaction is still open and
   * should be rolled back.
   */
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
    if (keepVersions
        && versions.bytes() + (long) changed.size() * PageLayout.PAGE_SIZE > maxVersionBytes) {
      throw new VersionStoreFullException(maxVersionBytes);
    }
    List<byte[]> before = new ArrayList<>();
    long lsn = wal.nextLsn();
    for (Frame frame : changed) {
      frame.committedCopy = null;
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

  /** Limits the memory used for old page versions; a commit that would exceed it fails. */
  public synchronized void setMaxVersionBytes(long limit) {
    this.maxVersionBytes = limit;
  }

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
   * A copy of the page as of {@code snapshot}, never a frame of the pool: an old version if a later
   * commit replaced the page, else the committed content, which is the file's when the open
   * transaction holds the page in a changed frame (the pool never overwrites the file with
   * uncommitted data).
   *
   * <p>A frame the open transaction has pinned is read from the file too: the writer changes a
   * pinned buffer without the pool's monitor and marks it dirty only afterwards, so the frame may
   * hold uncommitted, half-written bytes. Pinning it inside the transaction wrote any earlier
   * committed change to the file ({@link #beforeWrite}), so the file has the committed content.
   *
   * <p>Copies are made once and shared: an old version is used as stored, and a frame keeps one
   * copy of its committed content for all snapshot reads until the frame may change ({@link
   * Frame#committedCopy}). A shared copy is never written to: the page is read-only, and trees on a
   * snapshot refuse writes. A page read from the file is a fresh copy.
   */
  synchronized PinnedPage fetchAt(Snapshot snapshot, int pageId) {
    if (pageId <= 0) {
      throw new IllegalArgumentException("page id " + pageId + " is not a data page");
    }
    byte[] old = versions.find(pageId, snapshot.commit());
    if (old != null) {
      return new PinnedPage(this, null, pageId, ByteBuffer.wrap(old));
    }
    Frame frame = pageTable.get(pageId);
    if (frame == null) {
      try {
        frame = loadFrame(pageId);
      } catch (BufferPoolExhaustedException e) {
        // A reader must not fail because the writer holds every frame. A page that is not in the
        // pool has its committed content in the file.
        return readForSnapshot(pageId);
      }
    } else {
      hits++;
    }
    if (frame.txnDirty || (inTransaction && frame.pinCount > 0)) {
      return readForSnapshot(pageId);
    }
    frame.referenced = true;
    if (frame.committedCopy == null) {
      ByteBuffer copy = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
      copy.put(0, frame.buffer, 0, PageLayout.PAGE_SIZE);
      frame.committedCopy = copy;
    }
    return new PinnedPage(this, null, pageId, frame.committedCopy.duplicate());
  }

  /** A fresh copy of the committed content of a page, from the file. */
  private PinnedPage readForSnapshot(int pageId) {
    ByteBuffer copy = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    pager.readPage(pageId, copy);
    return new PinnedPage(this, null, pageId, copy);
  }

  /** Throws away every change of the open transaction. */
  public synchronized void rollback() {
    requireTransaction();
    for (Frame frame : frames) {
      if (frame.txnDirty) {
        if (frame.pinCount > 0) {
          throw new IllegalStateException("page " + frame.pageId + " is still pinned");
        }
        pageTable.remove(frame.pageId);
        frame.pageId = Frame.EMPTY;
        frame.committedCopy = null;
        frame.txnDirty = false;
        frame.dirty = false;
        frame.referenced = false;
      }
    }
    inTransaction = false;
    pager.reloadHeader();
  }

  /** Writes all pages to the data file, syncs it and empties the log. */
  public synchronized void checkpoint() {
    requireWal();
    flushAll();
    wal.reset();
    checkpoints++;
  }

  public synchronized long commits() {
    return commits;
  }

  public synchronized long checkpoints() {
    return checkpoints;
  }

  // ---- statistics ----

  public synchronized long hits() {
    return hits;
  }

  public synchronized long misses() {
    return misses;
  }

  public synchronized long evictions() {
    return evictions;
  }

  public int frameCount() {
    return frames.length;
  }

  /** Number of frames that currently hold a pinned page. */
  public synchronized int pinnedCount() {
    int count = 0;
    for (Frame frame : frames) {
      if (frame.pinCount > 0) {
        count++;
      }
    }
    return count;
  }

  // ---- internals ----

  private PinnedPage pin(Frame frame) {
    beforeWrite(frame);
    // Whoever pins a pool page may change it, so the copy shared by snapshot reads goes now.
    frame.committedCopy = null;
    frame.pinCount++;
    frame.referenced = true;
    return new PinnedPage(this, frame, frame.pageId, frame.buffer.duplicate());
  }

  synchronized void unpin(Frame frame) {
    if (frame.pinCount <= 0) {
      throw new IllegalStateException("frame is not pinned");
    }
    frame.pinCount--;
  }

  synchronized void markDirty(Frame frame) {
    requireWritable();
    makeDirty(frame);
  }

  private void makeDirty(Frame frame) {
    frame.committedCopy = null;
    frame.dirty = true;
    if (inTransaction) {
      frame.txnDirty = true;
    }
  }

  /**
   * Called before a page may be modified inside a transaction: a frame holding changes of earlier
   * transactions goes to the file first, so that the file has the before image.
   */
  private void beforeWrite(Frame frame) {
    if (inTransaction && frame.dirty && !frame.txnDirty) {
      writeBackIfDirty(frame);
    }
  }

  private void requireWal() {
    if (wal == null) {
      throw new IllegalStateException("no write-ahead log is attached");
    }
  }

  private void requireTransaction() {
    requireWal();
    if (!inTransaction) {
      throw new IllegalStateException("no transaction is open");
    }
  }

  private void requireWritable() {
    if (wal != null && !inTransaction) {
      throw new IllegalStateException("pages can only be changed inside a transaction");
    }
  }

  /** Returns the frame of a page of any kind, loading it unless it is about to be overwritten. */
  private Frame frameFor(int pageId, boolean load) {
    Frame frame = pageTable.get(pageId);
    if (frame == null) {
      frame = claimFrame();
      if (load) {
        try {
          pager.readRaw(pageId, frame.buffer);
        } catch (RuntimeException e) {
          frame.pageId = Frame.EMPTY;
          throw e;
        }
      }
      frame.pageId = pageId;
      pageTable.put(pageId, frame);
    }
    frame.referenced = true;
    return frame;
  }

  /** Appends to {@code out} the byte ranges where {@code now} differs from {@code before}. */
  private static void diff(
      int pageId, ByteBuffer before, ByteBuffer now, List<Wal.PageChange> out) {
    int i = PageLayout.TYPE_OFFSET;
    while (i < PageLayout.PAGE_SIZE) {
      if (before.get(i) == now.get(i)) {
        i++;
        continue;
      }
      int start = i;
      int end = i;
      while (i < PageLayout.PAGE_SIZE && i - end <= DIFF_MERGE_GAP) {
        if (before.get(i) != now.get(i)) {
          end = i;
        }
        i++;
      }
      byte[] bytes = new byte[end - start + 1];
      now.get(start, bytes);
      out.add(new Wal.PageChange(pageId, start, bytes));
    }
  }

  /** Finds a frame to reuse, writing back and unmapping its old page. */
  private Frame claimFrame() {
    for (int step = 0; step < 2 * frames.length; step++) {
      Frame frame = frames[clockHand];
      clockHand = (clockHand + 1) % frames.length;
      if (frame.pinCount > 0 || frame.txnDirty) {
        continue;
      }
      if (frame.pageId == Frame.EMPTY) {
        frame.committedCopy = null;
        return frame;
      }
      if (frame.referenced) {
        frame.referenced = false;
        continue;
      }
      writeBackIfDirty(frame);
      pageTable.remove(frame.pageId);
      frame.pageId = Frame.EMPTY;
      frame.committedCopy = null;
      evictions++;
      return frame;
    }
    throw new BufferPoolExhaustedException(frames.length);
  }

  private void writeBackIfDirty(Frame frame) {
    if (frame.pageId != Frame.EMPTY && frame.dirty) {
      // Writing stamps the checksum into the buffer.
      frame.committedCopy = null;
      pager.writeRaw(frame.pageId, frame.buffer);
      frame.dirty = false;
    }
  }

  /** The pager's header and free-list pages live in frames like all others. */
  private final class PoolIo implements Pager.PageIo {
    @Override
    public void read(int pageId, ByteBuffer dst) {
      synchronized (BufferPool.this) {
        Frame frame = frameFor(pageId, true);
        dst.put(0, frame.buffer, 0, PageLayout.PAGE_SIZE);
      }
    }

    @Override
    public void write(int pageId, ByteBuffer src) {
      synchronized (BufferPool.this) {
        requireWritable();
        Frame frame = frameFor(pageId, false);
        beforeWrite(frame);
        frame.committedCopy = null;
        frame.buffer.put(0, src, 0, PageLayout.PAGE_SIZE);
        makeDirty(frame);
      }
    }
  }

  /** One slot of the pool; guarded by the pool's monitor. */
  static final class Frame {
    static final int EMPTY = -1;

    final ByteBuffer buffer = ByteBuffer.allocate(PageLayout.PAGE_SIZE);

    /**
     * A copy of {@code buffer} that snapshot reads share, or null. It is made only while the frame
     * holds committed content that nobody has pinned in a transaction, is never written to, and is
     * dropped whenever the buffer may change: when the frame is pinned, marked dirty, written
     * through the pager or to the file, committed, rolled back or reused for another page.
     */
    ByteBuffer committedCopy;

    int pageId = EMPTY;
    int pinCount;
    boolean referenced;
    boolean dirty;
    boolean txnDirty;
  }
}
