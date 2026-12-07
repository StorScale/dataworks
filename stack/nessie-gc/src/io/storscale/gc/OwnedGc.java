package io.storscale.gc;

import static java.lang.String.format;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import org.apache.iceberg.io.FileIO;
import org.apache.iceberg.io.StorageCredential;
import org.apache.iceberg.io.SupportsStorageCredentials;
import org.projectnessie.gc.contents.ContentReference;
import org.projectnessie.gc.contents.LiveContentSet;
import org.projectnessie.gc.contents.LiveContentSetNotFoundException;
import org.projectnessie.gc.contents.LiveContentSetsRepository;
import org.projectnessie.gc.expire.ContentToFiles;
import org.projectnessie.gc.expire.Expire;
import org.projectnessie.gc.expire.ExpireParameters;
import org.projectnessie.gc.expire.local.DefaultLocalExpire;
import org.projectnessie.gc.files.DeleteSummary;
import org.projectnessie.gc.files.FileDeleter;
import org.projectnessie.gc.files.FileReference;
import org.projectnessie.gc.iceberg.IcebergContentToFiles;
import org.projectnessie.gc.iceberg.files.IcebergFiles;
import org.projectnessie.gc.tool.cli.commands.MarkAndSweep;
import org.projectnessie.gc.tool.cli.options.EnvironmentDefaultProvider;
import org.projectnessie.gc.tool.cli.options.IcebergOptions;
import org.projectnessie.gc.tool.cli.options.SweepOptions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.ExecutionException;
import picocli.CommandLine.Help.Ansi;
import picocli.CommandLine.Model.CommandSpec;

/**
 * Nessie's {@code gc} (mark and sweep), cleaning only the platform's own tables: those in its
 * warehouse, and those taken over, in their stores with the stores' keys. Adopted tables are
 * registered in the platform's Nessie, but their files are another platform's, which keeps
 * writing them: the sweep never lists, reads or deletes their files. A table any of whose
 * versions is outside what's the platform's is left alone whole.
 *
 * <p>The sweep is Nessie's own (BaseRepositoryCommand.expire, 0.108.8), with the content's files
 * found only for the platform's tables, and the stores' keys given to its FileIO.
 */
@CommandLine.Command(
    name = "gc",
    mixinStandardHelpOptions = true,
    defaultValueProvider = EnvironmentDefaultProvider.class,
    description = {
      "Nessie's gc (identify live content, then expire files), for the platform's own tables:",
      "those in its warehouse and those taken over; adopted tables are left alone."
    })
public class OwnedGc extends MarkAndSweep {
  private static final Logger LOGGER = LoggerFactory.getLogger(OwnedGc.class);

  @CommandLine.Option(
      names = "--warehouse",
      defaultValue = "s3://warehouse/",
      description = "The platform's warehouse (Nessie's): its tables are cleaned.")
  String warehouse;

  @CommandLine.Option(
      names = "--taken-over-url",
      description = "platformd's list of the tables taken over (GET /internal/gc/taken-over).")
  String takenOverUrl;

  @CommandLine.Option(
      names = "--token-endpoint",
      description = "Keycloak's token endpoint, for the catalog's account (to ask platformd).")
  String tokenEndpoint;

  @CommandLine.Option(
      names = "--client-id",
      defaultValue = "lakehouse-catalog",
      description = "The catalog's client; its secret is in CATALOG_CLIENT_SECRET.")
  String clientId;

  @Override
  protected int expire(
      LiveContentSetsRepository liveContentSetsRepository,
      LiveContentSet liveContentSet,
      SweepOptions sweepOptions,
      IcebergOptions icebergOptions,
      CommandSpec commandSpec) {
    if (liveContentSet.status() != LiveContentSet.Status.IDENTIFY_SUCCESS) {
      throw new ExecutionException(
          commandSpec.commandLine(),
          "Expected live-set to have status IDENTIFY_SUCCESS, but status is "
              + liveContentSet.status());
    }

    Map<String, String> env = System.getenv();
    List<StorageCredential> credentials = Stores.credentials(env, warehouse);
    Owned owned =
        new Owned(
            warehouse,
            TakenOver.folders(
                takenOverUrl, tokenEndpoint, clientId, env.getOrDefault("CATALOG_CLIENT_SECRET", "")));

    try (IcebergFiles icebergFiles = createIcebergFiles(icebergOptions)) {
      FileIO io = icebergFiles.resolvingFileIO();
      if (!credentials.isEmpty()) {
        ((SupportsStorageCredentials) io).setCredentials(credentials);
      }

      Instant maxFileModificationTime = sweepOptions.getMaxFileModificationTime();
      if (maxFileModificationTime == null) {
        maxFileModificationTime = liveContentSet.created();
      }

      FileDeleter fileDeleter =
          sweepOptions.isDeferDeletes() ? liveContentSet.fileDeleter() : icebergFiles;

      ExpireParameters expireParameters =
          ExpireParameters.builder()
              .fileDeleter(fileDeleter)
              .filesLister(icebergFiles)
              .contentToFiles(
                  new OwnedOnly(
                      IcebergContentToFiles.builder().io(io).build(), owned, liveContentSet))
              .liveContentSet(liveContentSet)
              .maxFileModificationTime(maxFileModificationTime)
              .falsePositiveProbability(sweepOptions.getFalsePositiveProbability())
              .expectedFileCount(sweepOptions.getExpectedFileCount())
              .allowedFalsePositiveProbability(sweepOptions.getAllowedFalsePositiveProbability())
              .build();

      Expire expire =
          DefaultLocalExpire.builder()
              .parallelism(sweepOptions.getParallelism())
              .expireParameters(expireParameters)
              .build();
      DeleteSummary summary = expire.expire();

      try {
        liveContentSet = liveContentSetsRepository.getLiveContentSet(liveContentSet.id());
      } catch (LiveContentSetNotFoundException e) {
        throw new RuntimeException(e);
      }

      String msg =
          format(
              "Nessie-GC sweep phase for live-content-set %s finished with status %s after %s, deleted %d files, %d files could not be deleted.",
              liveContentSet.id(),
              liveContentSet.status(),
              Duration.between(liveContentSet.created(), liveContentSet.identifyCompleted()),
              summary.deleted(),
              summary.failures());

      if (liveContentSet.status() != LiveContentSet.Status.EXPIRY_SUCCESS) {
        throw new ExecutionException(commandSpec.commandLine(), msg);
      }

      commandSpec.commandLine().getOut().println(Ansi.AUTO.text("@|bold,green " + msg + "|@"));

      return summary.failures() == 0L ? 0 : 1;
    }
  }

  /**
   * The files of the platform's own tables; none of another platform's, so the sweep finds no
   * folder of theirs to list. Decided per table (content ID), over all its versions: one version
   * outside what's the platform's leaves the whole table alone, so no version's files go
   * uncounted where others' are swept.
   */
  static final class OwnedOnly implements ContentToFiles {
    private final ContentToFiles files;
    private final Owned owned;
    private final LiveContentSet liveContentSet;
    private final Map<String, Boolean> decided = new ConcurrentHashMap<>();
    private final Set<String> told = ConcurrentHashMap.newKeySet();

    OwnedOnly(ContentToFiles files, Owned owned, LiveContentSet liveContentSet) {
      this.files = files;
      this.owned = owned;
      this.liveContentSet = liveContentSet;
    }

    @Override
    public Stream<FileReference> extractFiles(ContentReference ref) {
      if (decided.computeIfAbsent(ref.contentId(), this::ours)) {
        return files.extractFiles(ref);
      }
      if (told.add(ref.contentId())) {
        LOGGER.info(
            "dataworks: {} (content {}) left alone: its files are another platform's ({})",
            ref.contentKey(),
            ref.contentId(),
            ref.metadataLocation());
      }
      return Stream.empty();
    }

    private boolean ours(String contentId) {
      try (Stream<ContentReference> refs = liveContentSet.fetchContentReferences(contentId)) {
        return refs.allMatch(r -> owned.ours(r.metadataLocation()));
      }
    }
  }
}
