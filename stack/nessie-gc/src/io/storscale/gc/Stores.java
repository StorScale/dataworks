package io.storscale.gc;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.iceberg.io.StorageCredential;

/**
 * The external stores (the chart's externalStores) whose buckets hold tables taken over, each
 * with its endpoint and the key that may write its buckets, from the environment:
 *
 * <pre>
 *   GC_STORES=lakehouse,salesops
 *   GC_STORE_LAKEHOUSE_ENDPOINT=https://minio.lakehouse.svc.cluster.local
 *   GC_STORE_LAKEHOUSE_REGION=us-east-1
 *   GC_STORE_LAKEHOUSE_BUCKETS=warehouse-a,warehouse-b
 *   GC_STORE_LAKEHOUSE_ACCESS_KEY=...
 *   GC_STORE_LAKEHOUSE_SECRET_KEY=...
 * </pre>
 *
 * <p>Each bucket becomes an Iceberg storage credential for its prefix (s3://, s3a:// and
 * s3n://), so S3FileIO reads, lists and deletes there at the store's endpoint with the store's
 * key; everything else is the warehouse's, at the GC's own endpoint with its own key.
 */
public final class Stores {
  private Stores() {}

  /** The storage credentials, one per bucket and scheme; the warehouse's bucket is never one. */
  public static List<StorageCredential> credentials(Map<String, String> env, String warehouse) {
    List<StorageCredential> out = new ArrayList<>();
    String names = env.getOrDefault("GC_STORES", "").trim();
    if (names.isEmpty()) {
      return out;
    }
    String warehouseBucket = bucket(warehouse);
    List<String> buckets = new ArrayList<>();
    for (String name : names.split(",")) {
      name = name.trim();
      if (name.isEmpty()) {
        continue;
      }
      String p = "GC_STORE_" + name.toUpperCase() + "_";
      String endpoint = need(env, p + "ENDPOINT");
      String access = need(env, p + "ACCESS_KEY");
      String secret = need(env, p + "SECRET_KEY");
      Map<String, String> config = new LinkedHashMap<>();
      config.put("s3.endpoint", endpoint);
      config.put("s3.path-style-access", "true");
      config.put("s3.access-key-id", access);
      config.put("s3.secret-access-key", secret);
      config.put("client.region", env.getOrDefault(p + "REGION", "us-east-1"));
      // A delete of many files with a Content-MD5, as a MinIO from before 2025 asks (AWS's SDK sends
      // a CRC32 alone since 2.30); the store forwarder adds it for the warehouse, but a store is
      // asked directly.
      config.put("client.legacy-md5-plugin-enabled", "true");
      for (String b : need(env, p + "BUCKETS").split(",")) {
        b = b.trim();
        if (b.isEmpty()) {
          continue;
        }
        if (b.equals(warehouseBucket)) {
          throw new IllegalArgumentException(
              "store " + name + ": its bucket " + b + " is the platform's warehouse");
        }
        buckets.add(b);
        for (String scheme : new String[] {"s3://", "s3a://", "s3n://"}) {
          out.add(StorageCredential.create(scheme + b, config));
        }
      }
    }
    // S3FileIO picks the longest prefix a path begins with, and deletes by "s3://<bucket>" (no
    // slash): a bucket whose name begins another's would take the other's paths.
    List<String> all = new ArrayList<>(buckets);
    all.add(warehouseBucket);
    for (String a : buckets) {
      for (String b : all) {
        if (!a.equals(b) && b.startsWith(a)) {
          throw new IllegalArgumentException(
              "the bucket " + a + "'s name begins " + b + "'s: their keys can't be told apart");
        }
      }
    }
    return out;
  }

  /** The bucket of s3://bucket/path. */
  static String bucket(String location) {
    String n = Owned.normal(location);
    if (!n.startsWith("s3://")) {
      throw new IllegalArgumentException("not an S3 location: " + location);
    }
    String rest = n.substring("s3://".length());
    int slash = rest.indexOf('/');
    return slash < 0 ? rest : rest.substring(0, slash);
  }

  private static String need(Map<String, String> env, String key) {
    String v = env.get(key);
    if (v == null || v.isBlank()) {
      throw new IllegalArgumentException(key + " isn't set");
    }
    return v.trim();
  }
}
