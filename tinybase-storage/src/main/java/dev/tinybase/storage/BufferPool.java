package dev.tinybase.storage;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * A fixed number of in-memory page frames in front of a {@link Pager}.
 *
 * <p>Pages are pinned while in use and cannot be evicted. Unpinned frames are reclaimed with the
 * clock algorithm: a hand sweeps the frames, gives a recently used frame a second chance by
 * clearing its reference bit, and evicts the first unpinned frame whose bit is already clear. Dirty
 * victims are written back before reuse. All methods are synchronized; callers coordinate access to
 * the content of a pinned page themselves.
 *
 * <p>The pool does not own the pager: closing the pager is the caller's job, after {@link
 * #flushAll()}.
 */
public final class BufferPool {

  private final Pager pager;
  private final Frame[] frames;
  private final Map<Integer, Frame> pageTable = new HashMap<>();
  private int clockHand;
  private long hits;
  private long misses;
  private long evictions;

  public BufferPool(Pager pager, int frameCount) {
    if (frameCount < 1) {
      throw new IllegalArgumentException("frameCount must be positive: " + frameCount);
    }
    this.pager = pager;
    this.frames = new Frame[frameCount];
    for (int i = 0; i < frameCount; i++) {
      frames[i] = new Frame();
    }
  }

  /** Pins page {@code pageId}, reading it from disk if it is not cached. */
  public synchronized PinnedPage fetch(int pageId) {
    Frame frame = pageTable.get(pageId);
    if (frame != null) {
      hits++;
    } else {
      misses++;
      frame = claimFrame();
      try {
        pager.readPage(pageId, frame.buffer);
      } catch (RuntimeException e) {
        frame.pageId = Frame.EMPTY;
        throw e;
      }
      frame.pageId = pageId;
      pageTable.put(pageId, frame);
    }
    return pin(frame);
  }

  /**
   * Allocates a page, either a recycled one from the free list or a new one at the end of the file,
   * and returns it pinned, zeroed, typed and marked dirty.
   */
  public synchronized PinnedPage allocate(PageType type) {
    Frame frame = claimFrame();
    int pageId;
    try {
      pageId = pager.allocate();
    } catch (RuntimeException e) {
      frame.pageId = Frame.EMPTY;
      throw e;
    }
    PageLayout.init(frame.buffer, type);
    frame.pageId = pageId;
    frame.dirty = true;
    pageTable.put(pageId, frame);
    return pin(frame);
  }

  /** Discards the cached copy of a page without writing it and returns the page to the pager. */
  public synchronized void free(int pageId) {
    Frame frame = pageTable.get(pageId);
    if (frame != null) {
      if (frame.pinCount > 0) {
        throw new IllegalStateException("page " + pageId + " is pinned");
      }
      pageTable.remove(pageId);
      frame.pageId = Frame.EMPTY;
      frame.dirty = false;
      frame.referenced = false;
    }
    pager.free(pageId);
  }

  /** Writes every dirty page to the file and syncs it. */
  public synchronized void flushAll() {
    for (Frame frame : frames) {
      writeBackIfDirty(frame);
    }
    pager.sync();
  }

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

  private PinnedPage pin(Frame frame) {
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

  /** Finds a frame to reuse, writing back and unmapping its old page. */
  private Frame claimFrame() {
    for (int step = 0; step < 2 * frames.length; step++) {
      Frame frame = frames[clockHand];
      clockHand = (clockHand + 1) % frames.length;
      if (frame.pinCount > 0) {
        continue;
      }
      if (frame.pageId == Frame.EMPTY) {
        return frame;
      }
      if (frame.referenced) {
        frame.referenced = false;
        continue;
      }
      writeBackIfDirty(frame);
      pageTable.remove(frame.pageId);
      frame.pageId = Frame.EMPTY;
      evictions++;
      return frame;
    }
    throw new BufferPoolExhaustedException(frames.length);
  }

  private void writeBackIfDirty(Frame frame) {
    if (frame.pageId != Frame.EMPTY && frame.dirty) {
      pager.writePage(frame.pageId, frame.buffer);
      frame.dirty = false;
    }
  }

  /** One slot of the pool; guarded by the pool's monitor. */
  static final class Frame {
    static final int EMPTY = -1;

    final ByteBuffer buffer = ByteBuffer.allocate(PageLayout.PAGE_SIZE);
    int pageId = EMPTY;
    int pinCount;
    boolean referenced;
    boolean dirty;
  }

  synchronized void markDirty(Frame frame) {
    frame.dirty = true;
  }
}
