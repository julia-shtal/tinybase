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
