package com.f9n.altibase.compare;

import com.f9n.altibase.compare.data.DataCommand;
import com.f9n.altibase.compare.schema.SchemaCommand;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.ParameterException;
import picocli.CommandLine.Spec;

/**
 * Entry point: {@code altibase-compare schema ...} compares structure,
 * {@code altibase-compare data ...} compares contents.
 *
 * <p>Exit status of both: 0 no differences, 2 differences found, 1 error. A command line
 * that cannot be parsed is an error (1), not 2, so "differences found" stays unambiguous.
 */
@Command(
        name = "altibase-compare",
        mixinStandardHelpOptions = true,
        description = "Compare two Altibase servers: their schemas (schema) or their data (data).",
        versionProvider = Main.VersionProvider.class,
        subcommands = {SchemaCommand.class, DataCommand.class}
)
public class Main implements Runnable {

    @Spec
    private CommandSpec spec;

    @Override
    public void run() {
        throw new ParameterException(spec.commandLine(), "Missing subcommand: use 'schema' or 'data'");
    }

    /** The command line with the exit codes of this tool applied to every subcommand. */
    public static CommandLine commandLine() {
        CommandLine cl = new CommandLine(new Main());
        applyExitCodes(cl);
        return cl;
    }

    private static void applyExitCodes(CommandLine cl) {
        cl.getCommandSpec().exitCodeOnInvalidInput(1);
        cl.getSubcommands().values().forEach(Main::applyExitCodes);
    }

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }

    static class VersionProvider implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() {
            String v = Main.class.getPackage().getImplementationVersion();
            return new String[]{"altibase-compare " + (v != null ? v : "dev")};
        }
    }
}
