package dev.tinybase.storage;

/** Unchecked failure of the storage layer, typically wrapping an {@link java.io.IOException}. */
public class StorageException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  public StorageException(String message) {
    super(message);
  }

  public StorageException(String message, Throwable cause) {
    super(message, cause);
  }
}
