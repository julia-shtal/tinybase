package dev.tinybase.storage.btree;

import dev.tinybase.storage.PinnedPage;

/**
 * Forward scan over a key range, in key order.
 *
 * <p>The cursor holds no page pins between calls, so a scan never exhausts the buffer pool. If the
 * tree is modified between two calls, the cursor finds its place again from the last key it
 * returned: entries inserted or deleted ahead of that key are seen or skipped accordingly.
 *
 * <pre>{@code
 * BTreeCursor cursor = tree.range(from, to);
 * while (cursor.next()) {
 *   use(cursor.key(), cursor.value());
 * }
 * }</pre>
 */
public final class BTreeCursor {

  private final BTree tree;
  private final byte[] from;
  private final byte[] to;
  private boolean started;
  private boolean finished;
  private long seenModCount;
  private int leafId;
  private int index;
  private byte[] key;
  private byte[] value;

  BTreeCursor(BTree tree, byte[] from, byte[] to) {
    this.tree = tree;
    this.from = from;
    this.to = to;
  }

  /** Moves to the next entry; returns false when the range is exhausted. */
  public boolean next() {
    if (finished) {
      return false;
    }
    if (!started || seenModCount != tree.modCount()) {
      int[] position = started ? tree.locate(key, false) : tree.locate(from, true);
      leafId = position[0];
      index = position[1];
      seenModCount = tree.modCount();
      started = true;
    }
    while (true) {
      int nextLeaf;
      try (PinnedPage page = tree.fetch(leafId)) {
        Node node = new Node(page.buffer());
        if (index < node.count()) {
          if (to != null && node.compare(index, to) >= 0) {
            return finish();
          }
          key = node.key(index);
          value = tree.readValue(node, index);
          index++;
          return true;
        }
        nextLeaf = node.link();
      }
      if (nextLeaf == 0) {
        return finish();
      }
      leafId = nextLeaf;
      index = 0;
    }
  }

  /** The key of the current entry; valid after {@link #next()} returned true. */
  public byte[] key() {
    requirePositioned();
    return key.clone();
  }

  /** The value of the current entry; valid after {@link #next()} returned true. */
  public byte[] value() {
    requirePositioned();
    return value.clone();
  }

  private boolean finish() {
    finished = true;
    key = null;
    value = null;
    return false;
  }

  private void requirePositioned() {
    if (key == null) {
      throw new IllegalStateException("cursor is not positioned on an entry");
    }
  }
}
