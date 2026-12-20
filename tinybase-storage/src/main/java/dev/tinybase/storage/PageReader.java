package dev.tinybase.storage;

/** A source of pinned pages: the live buffer pool, or a {@link Snapshot} of it. */
public interface PageReader {

  /** Pins page {@code pageId}; the handle must be closed. */
  PinnedPage fetch(int pageId);
}
