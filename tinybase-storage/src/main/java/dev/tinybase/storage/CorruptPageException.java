package dev.tinybase.storage;

/** A page or the file header failed validation, for example because its checksum is wrong. */
public final class CorruptPageException extends StorageException {

  private static final long serialVersionUID = 1L;

  private final int pageId;

  public CorruptPageException(int pageId, String message) {
    super("page " + pageId + ": " + message);
    this.pageId = pageId;
  }

  public int pageId() {
    return pageId;
  }
}
