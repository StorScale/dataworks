package io.storscale.gc;

import com.sun.net.httpserver.HttpServer;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.apache.iceberg.io.StorageCredential;
import org.projectnessie.gc.contents.AddContents;
import org.projectnessie.gc.contents.ContentReference;
import org.projectnessie.gc.contents.LiveContentSet;
import org.projectnessie.gc.contents.LiveContentSetNotFoundException;
import org.projectnessie.gc.contents.LiveContentSetsRepository;
import org.projectnessie.gc.contents.inmem.InMemoryPersistenceSpi;
import org.projectnessie.gc.expire.ContentToFiles;
import org.projectnessie.gc.files.FileReference;
import org.projectnessie.gc.iceberg.files.IcebergFiles;
import org.projectnessie.model.Content;
import org.projectnessie.model.ContentKey;
import org.projectnessie.storage.uri.StorageUri;
import picocli.CommandLine;

/**
 * The GC's own checks, run as the image is built (no test framework in Nessie's jar): what's the
 * platform's to clean, the stores' keys by bucket, and the command's options.
 */
public final class Checks {
  private static int failed;

  private static void check(String what, boolean ok) {
    System.out.println((ok ? "ok   " : "FAIL ") + what);
    if (!ok) {
      failed++;
    }
  }

  private static boolean refused(Runnable r) {
    try {
      r.run();
      return false;
    } catch (IllegalArgumentException e) {
      return true;
    }
  }

  /** An S3 endpoint that answers 404 and notes each request's bucket and credential. */
  private static HttpServer recorder(String name, Map<String, String> seen) throws java.io.IOException {
    HttpServer s = HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    s.createContext("/", x -> {
      String path = x.getRequestURI().getPath();
      String bucket = "/" + path.substring(1).split("/", 2)[0];
      String auth = String.valueOf(x.getRequestHeaders().getFirst("Authorization"));
      seen.put(name + " " + bucket, auth);
      if (x.getRequestMethod().equals("POST")) {
        seen.put(name + " POST " + bucket, String.valueOf(x.getRequestHeaders().getFirst("Content-MD5")));
      }
      x.getRequestBody().readAllBytes();
      x.sendResponseHeaders(404, -1);
      x.close();
    });
    s.start();
    return s;
  }

  private static ContentReference ref(String contentId, String key, String metadata) {
    return ContentReference.icebergContent(
        Content.Type.ICEBERG_TABLE, contentId, "c0ffee00c0ffee00", ContentKey.fromPathString(key), metadata, 1L);
  }

  public static void main(String... args) {
    Owned o =
        new Owned(
            "s3://warehouse/",
            List.of(
                "s3a://data-acquisition/warehouse/aiq/t_owned",
                "s3a://data-acquisition/warehouse/aiq/t_owned/data"));
    check("the warehouse's tables are the platform's",
        o.ours("s3://warehouse/crm/crm_accounts_8d9f/metadata/00001-a.metadata.json"));
    check("whatever the scheme", o.ours("s3a://warehouse/crm/t/metadata/1.metadata.json"));
    check("an adopted table isn't",
        !o.ours("s3a://data-acquisition/warehouse/aiq/compliance/t_baseline_population/metadata/00037-6.metadata.json"));
    check("a table taken over is, where its files are",
        o.ours("s3a://data-acquisition/warehouse/aiq/t_owned/metadata/00009-a.metadata.json"));
    check("with s3:// too", o.ours("s3://data-acquisition/warehouse/aiq/t_owned/metadata/00009-a.metadata.json"));
    check("a neighbour whose name begins the same isn't",
        !o.ours("s3a://data-acquisition/warehouse/aiq/t_owned_2/metadata/1.metadata.json"));
    check("nor a bucket whose name begins the warehouse's", !o.ours("s3://warehouse-old/t/metadata/1.metadata.json"));
    check("nor nothing", !o.ours(null));
    check("with none taken over, only the warehouse",
        !new Owned("s3://warehouse", List.of()).ours("s3a://data-acquisition/warehouse/aiq/t_owned/metadata/1.json")
            && new Owned("s3://warehouse", List.of()).ours("s3://warehouse/x/metadata/1.json"));

    Map<String, String> env =
        Map.of(
            "GC_STORES", "lakehouse",
            "GC_STORE_LAKEHOUSE_ENDPOINT", "https://minio.lakehouse.svc.cluster.local",
            "GC_STORE_LAKEHOUSE_BUCKETS", "data-acquisition, data-datascience",
            "GC_STORE_LAKEHOUSE_ACCESS_KEY", "ak",
            "GC_STORE_LAKEHOUSE_SECRET_KEY", "sk");
    List<StorageCredential> creds = Stores.credentials(env, "s3://warehouse/");
    List<String> prefixes = creds.stream().map(StorageCredential::prefix).collect(Collectors.toList());
    check("a store's buckets get its key, under each S3 scheme: " + prefixes,
        prefixes.equals(List.of(
            "s3://data-acquisition", "s3a://data-acquisition", "s3n://data-acquisition",
            "s3://data-datascience", "s3a://data-datascience", "s3n://data-datascience")));
    Map<String, String> c = creds.get(0).config();
    check("at its endpoint, with its key, path-style",
        c.get("s3.endpoint").equals("https://minio.lakehouse.svc.cluster.local")
            && c.get("s3.access-key-id").equals("ak") && c.get("s3.secret-access-key").equals("sk")
            && c.get("s3.path-style-access").equals("true") && c.get("client.region").equals("us-east-1"));
    check("no stores, no keys", Stores.credentials(Map.of(), "s3://warehouse/").isEmpty());
    check("a store without its key is refused",
        refused(() -> Stores.credentials(Map.of("GC_STORES", "lakehouse", "GC_STORE_LAKEHOUSE_ENDPOINT", "x",
            "GC_STORE_LAKEHOUSE_BUCKETS", "b"), "s3://warehouse/")));
    check("a store naming the warehouse's bucket is refused",
        refused(() -> Stores.credentials(Map.of("GC_STORES", "x", "GC_STORE_X_ENDPOINT", "e", "GC_STORE_X_BUCKETS", "warehouse",
            "GC_STORE_X_ACCESS_KEY", "a", "GC_STORE_X_SECRET_KEY", "s"), "s3://warehouse/")));
    check("a bucket whose name begins another's is refused",
        refused(() -> Stores.credentials(Map.of("GC_STORES", "x", "GC_STORE_X_ENDPOINT", "e", "GC_STORE_X_BUCKETS", "ware",
            "GC_STORE_X_ACCESS_KEY", "a", "GC_STORE_X_SECRET_KEY", "s"), "s3://warehouse/")));

    // The FileIO the sweep uses (Nessie's IcebergFiles), given the stores' keys as OwnedGc does: a
    // store's bucket at its endpoint with its key, the warehouse at the GC's own.
    try {
      Map<String, String> seen = new java.util.concurrent.ConcurrentHashMap<>();
      HttpServer root = recorder("root", seen), store = recorder("store", seen);
      try (IcebergFiles files = IcebergFiles.builder()
          .properties(Map.of(
              "s3.endpoint", "http://127.0.0.1:" + root.getAddress().getPort() + "/",
              "s3.path-style-access", "true", "client.region", "us-east-1",
              "s3.access-key-id", "warehouse-key", "s3.secret-access-key", "x"))
          .hadoopConfiguration(new org.apache.hadoop.conf.Configuration())
          .build()) {
        org.apache.iceberg.io.FileIO io = files.resolvingFileIO();
        ((org.apache.iceberg.io.SupportsStorageCredentials) io).setCredentials(Stores.credentials(Map.of(
            "GC_STORES", "lakehouse",
            "GC_STORE_LAKEHOUSE_ENDPOINT", "http://127.0.0.1:" + store.getAddress().getPort(),
            "GC_STORE_LAKEHOUSE_BUCKETS", "data-acquisition",
            "GC_STORE_LAKEHOUSE_ACCESS_KEY", "store-key", "GC_STORE_LAKEHOUSE_SECRET_KEY", "y"), "s3://warehouse/"));
        for (String p : List.of("s3://warehouse/crm/t/metadata/1.json", "s3a://data-acquisition/aiq/t_owned/metadata/9.json")) {
          try {
            io.newInputFile(p).getLength();
          } catch (RuntimeException expected) {
            // the recorder answers 404
          }
        }
        try {
          files.deleteMultiple(StorageUri.of("s3a://data-acquisition/aiq/t_owned/"),
              Stream.of(FileReference.of(StorageUri.of("data/old.parquet"), StorageUri.of("s3a://data-acquisition/aiq/t_owned/"), 0L)));
        } catch (RuntimeException expected) {
          // the recorder's answer isn't a bulk delete's
        }
      } finally {
        root.stop(0);
        store.stop(0);
      }
      check("the warehouse is read at the GC's endpoint with its key: " + seen.get("root /warehouse"),
          String.valueOf(seen.get("root /warehouse")).contains("warehouse-key"));
      check("a store's bucket at the store's endpoint with its key: " + seen.get("store /data-acquisition"),
          String.valueOf(seen.get("store /data-acquisition")).contains("store-key"));
      check("deletes there go to the store too, with a Content-MD5 (a MinIO from before 2025 asks it): "
              + seen.get("store POST /data-acquisition"),
          seen.containsKey("store POST /data-acquisition") && !seen.get("store POST /data-acquisition").equals("null")
          && !seen.keySet().stream().anyMatch(k -> k.startsWith("root") && k.contains("data-acquisition")));
    } catch (java.io.IOException e) {
      check("the recorders start: " + e, false);
    }

    // Per table, over a live set as the GC's mark phase leaves it (Nessie's in-memory one): a
    // warehouse table's files are found; an adopted table's aren't asked for; a table one of whose
    // versions is elsewhere is left alone whole, so none of its versions' files go uncounted.
    LiveContentSetsRepository repo =
        LiveContentSetsRepository.builder().persistenceSpi(new InMemoryPersistenceSpi()).build();
    LiveContentSet set;
    try (AddContents add = repo.newAddContents()) {
      add.addLiveContent(Stream.of(
          ref("own", "crm.accounts", "s3://warehouse/crm/accounts/metadata/2.metadata.json"),
          ref("own", "crm.accounts", "s3://warehouse/crm/accounts/metadata/1.metadata.json"),
          ref("adopted", "data_navigator.t_baseline_population",
              "s3a://data-acquisition/warehouse/aiq/compliance/t_baseline_population/metadata/37.metadata.json"),
          ref("taken", "data_navigator.t_owned", "s3a://data-acquisition/warehouse/aiq/t_owned/metadata/9.metadata.json"),
          ref("mixed", "data_navigator.t_mixed", "s3a://data-acquisition/warehouse/aiq/t_owned/metadata/10.metadata.json"),
          ref("mixed", "data_navigator.t_mixed", "s3a://data-acquisition/warehouse/aiq/elsewhere/metadata/3.metadata.json")));
      add.finished();
      try {
        set = repo.getLiveContentSet(add.id());
      } catch (LiveContentSetNotFoundException e) {
        throw new RuntimeException(e);
      }
    }
    List<String> asked = new java.util.concurrent.CopyOnWriteArrayList<>();
    ContentToFiles fake = r -> {
      asked.add(r.contentId());
      return Stream.of(FileReference.of(StorageUri.of("metadata/x.json"), StorageUri.of("s3://b/t/"), -1L));
    };
    OwnedGc.OwnedOnly only = new OwnedGc.OwnedOnly(fake, o, set);
    long found = 0;
    for (String id : List.of("own", "adopted", "taken", "mixed")) {
      try (Stream<ContentReference> refs = set.fetchContentReferences(id)) {
        found += refs.flatMap(only::extractFiles).count();
      }
    }
    check("the warehouse's and the taken-over table's files are found, every version: asked " + asked,
        asked.stream().filter("own"::equals).count() == 2 && asked.contains("taken") && found == 3);
    check("an adopted table's files are never asked for", !asked.contains("adopted"));
    check("nor any of a table's with a version elsewhere", !asked.contains("mixed"));

    OwnedGc gc = new OwnedGc();
    new CommandLine(gc).parseArgs(
        "--uri", "http://nessie:19120/api/v2", "--inmemory", "--default-cutoff", "P7D",
        "--warehouse", "s3://warehouse/", "--taken-over-url", "http://platformd:8080/internal/gc/taken-over",
        "--token-endpoint", "http://keycloak:8080/sso/realms/lakehouse/protocol/openid-connect/token",
        "--iceberg", "s3.endpoint=http://buckets:9000/,s3.path-style-access=true");
    check("the command takes Nessie's options and its own",
        gc.warehouse.equals("s3://warehouse/") && gc.clientId.equals("lakehouse-catalog")
            && gc.takenOverUrl.endsWith("/internal/gc/taken-over"));

    if (failed > 0) {
      System.out.println(failed + " failed");
      System.exit(1);
    }
    System.out.println("all ok");
  }
}
