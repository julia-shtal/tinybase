package dev.tinybase.storage.btree;

/**
 * Shape of a tree as found by {@link BTree#verify()}.
 *
 * @param entries number of key/value pairs
 * @param height number of levels; a tree that is a single leaf has height 1
 * @param leafPages number of leaf pages
 * @param interiorPages number of interior pages
 * @param overflowPages number of overflow pages holding large values
 */
public record BTreeStats(
    long entries, int height, int leafPages, int interiorPages, int overflowPages) {

  /** Pages owned by the tree, including its root. */
  public int totalPages() {
    return leafPages + interiorPages + overflowPages;
  }
}
