package io.storscale.gc;

import java.util.ArrayList;
import java.util.List;

/**
 * Which tables are the platform's to clean: those in its warehouse, and those taken over (the
 * project's own where their files are, in another platform's store). Every other table, adopted
 * ones above all, is another platform's: its files are never listed, read or deleted.
 *
 * <p>Locations compare by bucket and path, whatever the S3 scheme (s3, s3a, s3n), and a folder
 * holds what's under it, never a neighbour whose name begins the same ({@code t} isn't {@code
 * t_2}).
 */
public final class Owned {
  private final String warehouse;
  private final List<String> takenOver = new ArrayList<>();

  /**
   * @param warehouse the platform's warehouse, as Nessie's: s3://warehouse/
   * @param takenOverFolders the folders of the tables taken over
   */
  public Owned(String warehouse, List<String> takenOverFolders) {
    this.warehouse = folder(warehouse);
    for (String f : takenOverFolders) {
      if (f != null && !f.isBlank()) {
        takenOver.add(folder(f));
      }
    }
  }

  /** Whether a file (a table's metadata file) is the platform's to clean. */
  public boolean ours(String location) {
    if (location == null) {
      return false;
    }
    String at = normal(location);
    if (at.startsWith(warehouse)) {
      return true;
    }
    for (String f : takenOver) {
      if (at.startsWith(f)) {
        return true;
      }
    }
    return false;
  }

  /** Whether the location is in the warehouse (rather than taken over in another store). */
  public boolean inWarehouse(String location) {
    return location != null && normal(location).startsWith(warehouse);
  }

  static String folder(String location) {
    String n = normal(location);
    return n.endsWith("/") ? n : n + "/";
  }

  /** s3a://b/k and s3n://b/k are s3://b/k. */
  static String normal(String location) {
    String l = location.trim();
    for (String scheme : new String[] {"s3a://", "s3n://"}) {
      if (l.regionMatches(true, 0, scheme, 0, scheme.length())) {
        return "s3://" + l.substring(scheme.length());
      }
    }
    return l;
  }
}
