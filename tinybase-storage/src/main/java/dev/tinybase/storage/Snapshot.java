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

  /**
   * The number of the last commit this snapshot includes. Two snapshots of one pool with the same
   * number see the same committed state.
   */
  public long commit() {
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
