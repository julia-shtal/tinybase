package dev.tinybase.storage.btree;

import dev.tinybase.storage.BufferPool;
import dev.tinybase.storage.CorruptPageException;
import dev.tinybase.storage.PageLayout;
import dev.tinybase.storage.PageReader;
import dev.tinybase.storage.PageType;
import dev.tinybase.storage.PinnedPage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * A B+tree that maps byte-string keys to byte-string values, stored in pages of a {@link
 * BufferPool}. Keys are ordered as unsigned bytes, shorter prefixes first.
 *
 * <p>All entries live in the leaves, which are chained for range scans. Interior nodes hold
 * separator keys: the child left of a separator has keys strictly below it, the child right of it
 * keys equal or above. Values longer than {@link #MAX_INLINE_VALUE} bytes are stored in chains of
 * overflow pages, so every leaf cell stays small enough that splitting a full page always yields
 * two pages that fit.
 *
 * <p>The root page never moves: when the root splits, its content is copied into a new child and
 * the root becomes an interior node. A tree is therefore identified by one page id, {@link
 * #rootPageId()}, which a catalog can store.
 *
 * <p>Deleting rebalances: an underfull page is merged with a sibling when both fit in one page, and
 * otherwise cells move between the two so they are about equally full. The separator that changes
 * may be longer than before, so the parent can overflow and split while handling a delete.
 *
 * <p>An operation pins one page per level plus up to three more, so the buffer pool needs at least
 * {@value #MIN_FRAMES} frames. The tree is not thread-safe: callers serialize access.
 */
public final class BTree {

  /** Longest allowed key in bytes. */
  public static final int MAX_KEY_SIZE = 512;

  /** Longest value kept inside a leaf; longer values go to overflow pages. */
  public static final int MAX_INLINE_VALUE = 768;

  /** Smallest buffer pool that is safe to use with a tree of any realistic height. */
  public static final int MIN_FRAMES = 12;

  private static final int MIN_FILL = Node.CAPACITY / 4;

  private final BufferPool pool;
  private final PageReader reader;
  private final int rootPageId;
  private long modCount;

  private BTree(BufferPool pool, PageReader reader, int rootPageId) {
    this.pool = pool;
    this.reader = reader;
    this.rootPageId = rootPageId;
  }

  /** Creates an empty tree and allocates its root page. */
  public static BTree create(BufferPool pool) {
    try (PinnedPage page = pool.allocate(PageType.BTREE_LEAF)) {
      new Node(page.buffer()).format(PageType.BTREE_LEAF);
      page.markDirty();
      return new BTree(pool, pool, page.pageId());
    }
  }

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
    return openAtUnverified(reader, rootPageId);
  }

  /**
   * Like {@link #openAt} but reads no page: for a root taken from a committed catalog entry, whose
   * tree the caller created or checked with {@link #open} before. A wrong root shows up at the
   * first read instead.
   */
  public static BTree openAtUnverified(PageReader reader, int rootPageId) {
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

  private void requireWritable() {
    if (pool == null) {
      throw new IllegalStateException("this tree is a read-only snapshot");
    }
  }

  public int rootPageId() {
    return rootPageId;
  }

  /** Looks up one key. */
  public Optional<byte[]> get(byte[] key) {
    checkKey(key);
    int pageId = rootPageId;
    while (true) {
      try (PinnedPage page = reader.fetch(pageId)) {
        Node node = new Node(page.buffer());
        if (node.isLeaf()) {
          int pos = node.search(key);
          return pos < 0 ? Optional.empty() : Optional.of(readValue(node, pos));
        }
        pageId = node.child(node.childIndex(key));
      }
    }
  }

  /**
   * Stores {@code value} under {@code key}, replacing any previous value.
   *
   * @return true if the key was new, false if it replaced a value
   */
  public boolean put(byte[] key, byte[] value) {
    requireWritable();
    checkKey(key);
    Objects.requireNonNull(value, "value");
    Put op = new Put(key, leafCell(key, value));
    modCount++;
    Split split = insert(rootPageId, op);
    if (split != null) {
      growRoot(split);
    }
    return op.added;
  }

  /**
   * Removes {@code key}.
   *
   * @return true if the key was present
   */
  public boolean delete(byte[] key) {
    requireWritable();
    checkKey(key);
    Delete op = new Delete(key);
    Split split = remove(rootPageId, op);
    if (split != null) {
      growRoot(split);
    }
    collapseRoot();
    if (op.removed) {
      modCount++;
    }
    return op.removed;
  }

  /**
   * Scans keys from {@code from} (inclusive) up to {@code to} (exclusive); either bound may be null
   * for an open end.
   */
  public BTreeCursor range(byte[] from, byte[] to) {
    return new BTreeCursor(this, from, to);
  }

  /** Scans the whole tree. */
  public BTreeCursor scan() {
    return range(null, null);
  }

  /** The largest key in the tree, or empty if the tree has no entries. */
  public Optional<byte[]> lastKey() {
    int pageId = rootPageId;
    while (true) {
      try (PinnedPage page = reader.fetch(pageId)) {
        Node node = new Node(page.buffer());
        if (node.isLeaf()) {
          return node.count() == 0 ? Optional.empty() : Optional.of(node.key(node.count() - 1));
        }
        pageId = node.child(node.count());
      }
    }
  }

  /**
   * Returns every page of the tree, including its root and overflow chains, to the free list. The
   * tree must not be used afterwards.
   */
  public void destroy() {
    requireWritable();
    modCount++;
    release(rootPageId);
  }

  private void release(int pageId) {
    List<Integer> children = new ArrayList<>();
    try (PinnedPage page = reader.fetch(pageId)) {
      Node node = new Node(page.buffer());
      if (node.isLeaf()) {
        for (int i = 0; i < node.count(); i++) {
          if (node.isOverflow(i)) {
            Overflow.free(pool, node.overflowHead(i));
          }
        }
      } else {
        for (int i = 0; i <= node.count(); i++) {
          children.add(node.child(i));
        }
      }
    }
    for (int child : children) {
      release(child);
    }
    pool.free(pageId);
  }

  // ---- package-private access for the cursor ----

  long modCount() {
    return modCount;
  }

  PinnedPage fetch(int pageId) {
    return reader.fetch(pageId);
  }

  byte[] readValue(Node leaf, int pos) {
    if (!leaf.isOverflow(pos)) {
      return leaf.inlineValue(pos);
    }
    return Overflow.read(reader, leaf.overflowHead(pos), leaf.valueLength(pos));
  }

  /**
   * Finds the leaf position of the first key not below {@code key} (or not at or below it when
   * {@code inclusive} is false). A null key means the very first entry. The position may be one
   * past the last cell of the leaf.
   *
   * @return {leaf page id, cell index}
   */
  int[] locate(byte[] key, boolean inclusive) {
    int pageId = rootPageId;
    while (true) {
      try (PinnedPage page = reader.fetch(pageId)) {
        Node node = new Node(page.buffer());
        if (node.isLeaf()) {
          int index = key == null ? 0 : node.lowerBound(key);
          if (!inclusive && index < node.count() && node.compare(index, key) == 0) {
            index++;
          }
          return new int[] {pageId, index};
        }
        pageId = key == null ? node.child(0) : node.child(node.childIndex(key));
      }
    }
  }

  // ---- insert ----

  /** A page that split: {@code key} separates it from the new page {@code rightPage}. */
  private record Split(byte[] key, int rightPage) {}

  private static final class Put {
    final byte[] key;
    final byte[] cell;
    boolean added;

    Put(byte[] key, byte[] cell) {
      this.key = key;
      this.cell = cell;
    }
  }

  private byte[] leafCell(byte[] key, byte[] value) {
    if (value.length <= MAX_INLINE_VALUE) {
      return Node.leafCell(key, value);
    }
    return Node.overflowCell(key, value.length, Overflow.write(pool, value));
  }

  private Split insert(int pageId, Put op) {
    try (PinnedPage page = reader.fetch(pageId)) {
      Node node = new Node(page.buffer());
      if (node.isLeaf()) {
        return insertIntoLeaf(page, node, op);
      }
      int index = node.childIndex(op.key);
      int childId = node.child(index);
      Split split = insert(childId, op);
      return split == null ? null : absorbSplit(page, node, index, childId, split);
    }
  }

  private Split insertIntoLeaf(PinnedPage page, Node leaf, Put op) {
    int pos = leaf.search(op.key);
    if (pos >= 0) {
      int oldChain = leaf.isOverflow(pos) ? leaf.overflowHead(pos) : 0;
      leaf.remove(pos);
      if (oldChain != 0) {
        Overflow.free(pool, oldChain);
      }
    } else {
      pos = -pos - 1;
      op.added = true;
    }
    page.markDirty();
    if (leaf.insert(pos, op.cell)) {
      return null;
    }
    List<byte[]> cells = leaf.cells();
    cells.add(pos, op.cell);
    int mid = Node.splitPoint(cells);
    try (PinnedPage rightPage = pool.allocate(PageType.BTREE_LEAF)) {
      Node right = new Node(rightPage.buffer());
      right.format(PageType.BTREE_LEAF);
      right.setCells(cells.subList(mid, cells.size()));
      right.setLink(leaf.link());
      leaf.setCells(cells.subList(0, mid));
      leaf.setLink(rightPage.pageId());
      rightPage.markDirty();
      return new Split(Node.keyOf(cells.get(mid)), rightPage.pageId());
    }
  }

  /**
   * Handles a split of child {@code index}, which stays on page {@code leftChild} while its upper
   * part moved to a new page: the old pointer now leads to the new page and a new cell leads to the
   * old one.
   */
  private Split absorbSplit(PinnedPage page, Node node, int index, int leftChild, Split split) {
    node.setChild(index, split.rightPage());
    return insertInterior(page, node, index, Node.interiorCell(split.key(), leftChild));
  }

  private Split insertInterior(PinnedPage page, Node node, int pos, byte[] cell) {
    page.markDirty();
    if (node.insert(pos, cell)) {
      return null;
    }
    List<byte[]> cells = node.cells();
    cells.add(pos, cell);
    int up = Node.promotedIndex(cells);
    try (PinnedPage rightPage = pool.allocate(PageType.BTREE_INTERIOR)) {
      Node right = new Node(rightPage.buffer());
      right.format(PageType.BTREE_INTERIOR);
      right.setCells(cells.subList(up + 1, cells.size()));
      right.setLink(node.link());
      node.setCells(cells.subList(0, up));
      node.setLink(Node.childOf(cells.get(up)));
      rightPage.markDirty();
      return new Split(Node.keyOf(cells.get(up)), rightPage.pageId());
    }
  }

  /** The root split: move its left half to a new page and make the root point at both halves. */
  private void growRoot(Split split) {
    try (PinnedPage root = reader.fetch(rootPageId);
        PinnedPage left = pool.allocate(PageType.BTREE_LEAF)) {
      left.buffer().put(0, root.buffer(), 0, PageLayout.PAGE_SIZE);
      Node node = new Node(root.buffer());
      node.format(PageType.BTREE_INTERIOR);
      node.insert(0, Node.interiorCell(split.key(), left.pageId()));
      node.setLink(split.rightPage());
      left.markDirty();
      root.markDirty();
    }
  }

  // ---- delete ----

  private static final class Delete {
    final byte[] key;
    boolean removed;

    Delete(byte[] key) {
      this.key = key;
    }
  }

  private Split remove(int pageId, Delete op) {
    try (PinnedPage page = reader.fetch(pageId)) {
      Node node = new Node(page.buffer());
      if (node.isLeaf()) {
        removeFromLeaf(page, node, op);
        return null;
      }
      int index = node.childIndex(op.key);
      int childId = node.child(index);
      Split split = remove(childId, op);
      if (split != null) {
        return absorbSplit(page, node, index, childId, split);
      }
      if (!op.removed || !isUnderfull(childId)) {
        return null;
      }
      return rebalance(page, node, index == node.count() ? index - 1 : index);
    }
  }

  private void removeFromLeaf(PinnedPage page, Node leaf, Delete op) {
    int pos = leaf.search(op.key);
    if (pos < 0) {
      return;
    }
    int chain = leaf.isOverflow(pos) ? leaf.overflowHead(pos) : 0;
    leaf.remove(pos);
    page.markDirty();
    op.removed = true;
    if (chain != 0) {
      Overflow.free(pool, chain);
    }
  }

  private boolean isUnderfull(int pageId) {
    try (PinnedPage page = reader.fetch(pageId)) {
      return new Node(page.buffer()).usedBytes() < MIN_FILL;
    }
  }

  /**
   * Fixes an underfull child by combining it with its neighbour: children {@code leftIndex} and
   * {@code leftIndex + 1} of {@code parent}, separated by cell {@code leftIndex}. Merges when the
   * two fit on one page and otherwise evens them out.
   *
   * @return a split of the parent if the changed separator no longer fits in it
   */
  private Split rebalance(PinnedPage parentPage, Node parent, int leftIndex) {
    int leftId = parent.child(leftIndex);
    int rightId = parent.child(leftIndex + 1);
    byte[] separator = parent.key(leftIndex);
    byte[] newSeparator = null;
    boolean merged;
    try (PinnedPage leftPage = reader.fetch(leftId);
        PinnedPage rightPage = reader.fetch(rightId)) {
      Node left = new Node(leftPage.buffer());
      Node right = new Node(rightPage.buffer());
      boolean leaf = left.isLeaf();
      List<byte[]> cells = left.cells();
      if (!leaf) {
        cells.add(Node.interiorCell(separator, left.link()));
      }
      cells.addAll(right.cells());
      merged = Node.footprint(cells) <= Node.CAPACITY;
      if (merged) {
        left.setCells(cells);
        left.setLink(right.link());
      } else if (leaf) {
        int mid = Node.splitPoint(cells);
        left.setCells(cells.subList(0, mid));
        right.setCells(cells.subList(mid, cells.size()));
        newSeparator = Node.keyOf(cells.get(mid));
        rightPage.markDirty();
      } else {
        int up = Node.promotedIndex(cells);
        left.setCells(cells.subList(0, up));
        left.setLink(Node.childOf(cells.get(up)));
        right.setCells(cells.subList(up + 1, cells.size()));
        newSeparator = Node.keyOf(cells.get(up));
        rightPage.markDirty();
      }
      leftPage.markDirty();
    }
    if (merged) {
      parent.setChild(leftIndex + 1, leftId);
      parent.remove(leftIndex);
      parentPage.markDirty();
      pool.free(rightId);
      return null;
    }
    parent.remove(leftIndex);
    return insertInterior(parentPage, parent, leftIndex, Node.interiorCell(newSeparator, leftId));
  }

  /** An interior root with a single child is replaced by that child. */
  private void collapseRoot() {
    while (true) {
      int childId;
      try (PinnedPage root = reader.fetch(rootPageId)) {
        Node node = new Node(root.buffer());
        if (node.isLeaf() || node.count() > 0) {
          return;
        }
        childId = node.link();
        try (PinnedPage child = reader.fetch(childId)) {
          root.buffer().put(0, child.buffer(), 0, PageLayout.PAGE_SIZE);
        }
        root.markDirty();
      }
      pool.free(childId);
    }
  }

  private static void checkKey(byte[] key) {
    Objects.requireNonNull(key, "key");
    if (key.length > MAX_KEY_SIZE) {
      throw new IllegalArgumentException(
          "key of " + key.length + " bytes exceeds the limit of " + MAX_KEY_SIZE);
    }
  }

  // ---- verification ----

  /**
   * Walks the whole tree and checks its invariants: page types, slot and cell layout, strictly
   * ascending keys inside separator bounds, equal depth of all leaves, non-empty pages, intact
   * overflow chains, and a leaf chain that visits every leaf once in key order.
   *
   * @return the shape of the tree
   * @throws CorruptPageException describing the first violation found
   */
  public BTreeStats verify() {
    Verifier verifier = new Verifier();
    verifier.visit(rootPageId, null, null, 1);
    verifier.checkLeafChain();
    return new BTreeStats(
        verifier.entries,
        verifier.leafDepth,
        verifier.leaves.size(),
        verifier.interiorPages,
        verifier.overflowPages);
  }

  private final class Verifier {
    final Set<Integer> seen = new HashSet<>();
    final List<Integer> leaves = new ArrayList<>();
    long entries;
    int leafDepth;
    int interiorPages;
    int overflowPages;

    void visit(int pageId, byte[] low, byte[] high, int depth) {
      if (!seen.add(pageId)) {
        throw corrupt(pageId, "page is reachable twice");
      }
      try (PinnedPage page = reader.fetch(pageId)) {
        PageType type = PageLayout.type(page.buffer());
        if (type != PageType.BTREE_LEAF && type != PageType.BTREE_INTERIOR) {
          throw corrupt(pageId, "unexpected page type " + type);
        }
        Node node = new Node(page.buffer());
        checkLayout(pageId, node);
        int count = node.count();
        if (count == 0 && !(node.isLeaf() && pageId == rootPageId)) {
          throw corrupt(pageId, "node has no cells");
        }
        checkKeys(pageId, node, low, high);
        if (node.isLeaf()) {
          visitLeaf(pageId, node, depth);
          return;
        }
        interiorPages++;
        byte[] childLow = low;
        for (int i = 0; i <= count; i++) {
          byte[] childHigh = i < count ? node.key(i) : high;
          int child = node.child(i);
          if (child == 0) {
            throw corrupt(pageId, "child " + i + " is missing");
          }
          visit(child, childLow, childHigh, depth + 1);
          childLow = childHigh;
        }
      }
    }

    private void visitLeaf(int pageId, Node node, int depth) {
      if (leafDepth == 0) {
        leafDepth = depth;
      } else if (leafDepth != depth) {
        throw corrupt(pageId, "leaf at depth " + depth + ", others at " + leafDepth);
      }
      leaves.add(pageId);
      entries += node.count();
      for (int i = 0; i < node.count(); i++) {
        if (node.isOverflow(i)) {
          int length = node.valueLength(i);
          if (length <= MAX_INLINE_VALUE) {
            throw corrupt(pageId, "cell " + i + " is in overflow but only " + length + " bytes");
          }
          for (int id : Overflow.pages(reader, node.overflowHead(i), length)) {
            if (!seen.add(id)) {
              throw corrupt(id, "overflow page is reachable twice");
            }
            overflowPages++;
          }
        } else if (node.valueLength(i) > MAX_INLINE_VALUE) {
          throw corrupt(pageId, "cell " + i + " has an oversized inline value");
        }
      }
    }

    void checkLeafChain() {
      for (int i = 0; i < leaves.size(); i++) {
        int expected = i + 1 < leaves.size() ? leaves.get(i + 1) : 0;
        try (PinnedPage page = reader.fetch(leaves.get(i))) {
          int actual = new Node(page.buffer()).link();
          if (actual != expected) {
            throw corrupt(
                leaves.get(i), "next leaf is " + actual + " but key order says " + expected);
          }
        }
      }
    }

    private void checkLayout(int pageId, Node node) {
      int count = node.count();
      int slotsEnd = Node.SLOTS + Node.SLOT_SIZE * count;
      if (slotsEnd > PageLayout.PAGE_SIZE) {
        throw corrupt(pageId, "slot array of " + count + " cells does not fit");
      }
      int used = 0;
      for (int i = 0; i < count; i++) {
        int offset = node.slot(i);
        if (offset < slotsEnd || offset + Node.CELL_HEADER > PageLayout.PAGE_SIZE) {
          throw corrupt(pageId, "cell " + i + " starts outside the content area");
        }
        if (node.keyLength(i) > MAX_KEY_SIZE) {
          throw corrupt(pageId, "cell " + i + " has an oversized key");
        }
        if (offset + node.cellSize(i) > PageLayout.PAGE_SIZE) {
          throw corrupt(pageId, "cell " + i + " runs past the end of the page");
        }
        used += node.cellSize(i);
      }
      if (used + Node.SLOT_SIZE * count != node.usedBytes()) {
        throw corrupt(pageId, "cell sizes do not add up to the page's space accounting");
      }
    }

    private void checkKeys(int pageId, Node node, byte[] low, byte[] high) {
      for (int i = 0; i < node.count(); i++) {
        byte[] key = node.key(i);
        if (low != null && Arrays.compareUnsigned(key, low) < 0) {
          throw corrupt(pageId, "key " + i + " is below the lower bound of the node");
        }
        if (high != null && Arrays.compareUnsigned(key, high) >= 0) {
          throw corrupt(pageId, "key " + i + " is not below the upper bound of the node");
        }
        if (i > 0 && node.compare(i - 1, key) >= 0) {
          throw corrupt(pageId, "keys are not strictly ascending at cell " + i);
        }
      }
    }

    private CorruptPageException corrupt(int pageId, String message) {
      return new CorruptPageException(pageId, message);
    }
  }
}
