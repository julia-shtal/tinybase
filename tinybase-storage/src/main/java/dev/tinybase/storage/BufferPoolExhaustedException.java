package dev.tinybase.storage;

/** Every frame of the buffer pool is pinned, so no page can be loaded. */
public final class BufferPoolExhaustedException extends StorageException {

  private static final long serialVersionUID = 1L;

  public BufferPoolExhaustedException(int frameCount) {
    super("all " + frameCount + " buffer pool frames are pinned");
  }
}
