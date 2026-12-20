package dev.tinybase.storage.btree;

import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.CorruptPageException;
import dev.tinybase.storage.PageLayout;
import dev.tinybase.storage.PageReader;
import dev.tinybase.storage.PageType;
import dev.tinybase.storage.PinnedPage;
import java.nio.ByteBuffer;

/**
 * Chains of {@link PageType#OVERFLOW} pages that hold values too large for a leaf. A page stores
 * the next page id (0 ends the chain) followed by data; the total length is kept in the leaf cell.
 */
final class Overflow {

  private static final int NEXT = PageLayout.HEADER_SIZE;
  private static final int DATA = NEXT + 4;
  static final int CHUNK = PageLayout.PAGE_SIZE - DATA;

  private Overflow() {}

  /** Writes {@code value} to a new chain and returns its first page. */
  static int write(BufferPool pool, byte[] value) {
    int chunks = pagesFor(value.length);
    int next = 0;
    for (int chunk = chunks - 1; chunk >= 0; chunk--) {
      int from = chunk * CHUNK;
      int length = Math.min(CHUNK, value.length - from);
      try (PinnedPage page = pool.allocate(PageType.OVERFLOW)) {
        ByteBuffer buffer = page.buffer();
        buffer.putInt(NEXT, next);
        buffer.put(DATA, value, from, length);
        page.markDirty();
        next = page.pageId();
      }
    }
    return next;
  }

  static byte[] read(PageReader reader, int head, int length) {
    byte[] value = new byte[length];
    int pageId = head;
    for (int copied = 0; copied < length; copied += CHUNK) {
      if (pageId == 0) {
        throw new CorruptPageException(head, "overflow chain ends before " + length + " bytes");
      }
      try (PinnedPage page = reader.fetch(pageId)) {
        requireOverflow(page);
        page.buffer().get(DATA, value, copied, Math.min(CHUNK, length - copied));
        pageId = page.buffer().getInt(NEXT);
      }
    }
    return value;
  }

  /** Returns every page of the chain to the free list. */
  static void free(BufferPool pool, int head) {
    int pageId = head;
    while (pageId != 0) {
      int next;
      try (PinnedPage page = pool.fetch(pageId)) {
        requireOverflow(page);
        next = page.buffer().getInt(NEXT);
      }
      pool.free(pageId);
      pageId = next;
    }
  }

  /** Walks the chain without copying data and returns its page ids in order. */
  static int[] pages(PageReader reader, int head, int length) {
    int[] ids = new int[pagesFor(length)];
    int pageId = head;
    for (int i = 0; i < ids.length; i++) {
      if (pageId == 0) {
        throw new CorruptPageException(head, "overflow chain too short for " + length + " bytes");
      }
      ids[i] = pageId;
      try (PinnedPage page = reader.fetch(pageId)) {
        requireOverflow(page);
        pageId = page.buffer().getInt(NEXT);
      }
    }
    if (pageId != 0) {
      throw new CorruptPageException(head, "overflow chain longer than " + length + " bytes");
    }
    return ids;
  }

  private static int pagesFor(int length) {
    return Math.max(1, (length + CHUNK - 1) / CHUNK);
  }

  private static void requireOverflow(PinnedPage page) {
    if (PageLayout.type(page.buffer()) != PageType.OVERFLOW) {
      throw new CorruptPageException(page.pageId(), "expected an overflow page");
    }
  }
}
