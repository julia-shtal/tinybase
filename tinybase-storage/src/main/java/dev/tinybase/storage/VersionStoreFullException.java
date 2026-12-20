package dev.tinybase.storage;

/** A commit would keep more old page versions for open snapshots than the limit allows. */
public final class VersionStoreFullException extends StorageException {

  private static final long serialVersionUID = 1L;

  public VersionStoreFullException(long limitBytes) {
    super(
        "old page versions for open readers would exceed "
            + limitBytes
            + " bytes; the commit was refused, retry when long queries have finished");
  }
}
