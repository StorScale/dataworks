package io.storscale.gc;

import java.util.Arrays;
import picocli.CommandLine;

/**
 * The platform's Nessie GC: {@code gc} as Nessie's, for the platform's own tables (OwnedGc).
 * Every other command is Nessie's own (org.projectnessie.gc.tool.cli.CLI).
 */
public final class Main {
  private Main() {}

  public static void main(String... args) {
    System.setProperty("picocli.usage.width", "100");
    if (args.length == 0 || !args[0].equals("gc")) {
      org.projectnessie.gc.tool.cli.CLI.main(args);
      return;
    }
    CommandLine cl =
        new CommandLine(new OwnedGc())
            .setExecutionExceptionHandler(
                (ex, cmd, parseResult) -> {
                  cmd.getErr().println(cmd.getColorScheme().richStackTraceString(ex));
                  return cmd.getCommandSpec().exitCodeOnExecutionException();
                });
    int code;
    try {
      code = cl.execute(Arrays.copyOfRange(args, 1, args.length));
    } finally {
      cl.getOut().flush();
      cl.getErr().flush();
    }
    System.exit(code);
  }
}
