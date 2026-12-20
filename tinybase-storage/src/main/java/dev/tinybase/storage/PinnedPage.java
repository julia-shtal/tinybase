package dev.tinybase.storage;

import java.nio.ByteBuffer;

/**
 * A page held in the buffer pool. The page cannot be evicted until this handle is closed. Closing
 * more than once is harmless.
 */
public final class PinnedPage implements AutoCloseable {

  private final BufferPool pool;
  private final BufferPool.Frame frame;
  private final int pageId;
  private final ByteBuffer buffer;
  private boolean closed;

  PinnedPage(BufferPool pool, BufferPool.Frame frame, int pageId, ByteBuffer buffer) {
    this.pool = pool;
    this.frame = frame;
    this.pageId = pageId;
    this.buffer = buffer;
  }

  public int pageId() {
    return pageId;
  }

  /**
   * The page content, {@link PageLayout#PAGE_SIZE} bytes. Use absolute get/put methods; call {@link
   * #markDirty()} after modifying it.
   */
  public ByteBuffer buffer() {
    requireOpen();
    return buffer;
  }

  /**
   * Whether the buffer is a copy read through a snapshot rather than a frame of the pool. Such a
   * buffer never changes and stays valid after {@link #close()}, so a reader may keep it; it may be
   * shared with other snapshot reads and must not be written to.
   */
  public boolean isSnapshotCopy() {
    return frame == null;
  }

  /** Records that the page was modified so that it is written back before eviction. */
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

  private void requireOpen() {
    if (closed) {
      throw new IllegalStateException("page " + pageId + " is no longer pinned");
    }
  }
}
