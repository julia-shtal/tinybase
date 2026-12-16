package dev.tinybase.storage;

/** The kind of content a page holds; stored in byte 4 of every page. */
public enum PageType {
  /** Page 0: the file header. */
  HEADER(1),
  /** A page on the free list. */
  FREE(2),
  /** A page owned by a higher layer such as the B+tree. */
  DATA(3),
  /** A B+tree leaf: sorted key/value cells and a link to the next leaf. */
  BTREE_LEAF(4),
  /** A B+tree interior node: separator keys with child pointers. */
  BTREE_INTERIOR(5),
  /** One link of a chain that stores a value too large to sit inside a leaf. */
  OVERFLOW(6);

  private final byte code;

  PageType(int code) {
    this.code = (byte) code;
  }

  byte code() {
    return code;
  }

  static PageType fromCode(int pageId, byte code) {
    for (PageType type : values()) {
      if (type.code == code) {
        return type;
      }
    }
    throw new CorruptPageException(pageId, "unknown page type " + code);
  }
}
