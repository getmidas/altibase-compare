package com.f9n.altibase.compare;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

class MainTest {

    private record Outcome(int exit, String out, String err) {}

    private static Outcome run(String... args) {
        CommandLine cl = Main.commandLine();
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        cl.setOut(new PrintWriter(out));
        cl.setErr(new PrintWriter(err));
        int exit = cl.execute(args);
        return new Outcome(exit, out.toString(), err.toString());
    }

    @Test
    void bothSubcommandsAreRegistered() {
        CommandLine cl = Main.commandLine();
        assertTrue(cl.getSubcommands().containsKey("schema"));
        assertTrue(cl.getSubcommands().containsKey("data"));
    }

    @Test
    void helpOfEachCommandSucceeds() {
        for (String[] args : new String[][] {{"--help"}, {"schema", "--help"}, {"data", "--help"}}) {
            Outcome o = run(args);
            assertEquals(0, o.exit(), String.join(" ", args));
            assertTrue(o.out().contains("altibase-compare"), o.out());
        }
        assertTrue(run("data", "--help").out().contains("--max-diffs-per-table"));
        assertTrue(run("schema", "--help").out().contains("--cache-ttl"));
    }

    @Test
    void connectionOptionsAreSharedBySchemaAndData() {
        for (String sub : new String[] {"schema", "data"}) {
            String help = run(sub, "--help").out();
            for (String opt : new String[] {"--source-server", "--target-password", "--connect-timeout", "--source-label", "--debug"}) {
                assertTrue(help.contains(opt), sub + " lacks " + opt);
            }
        }
    }

    @Test
    void aMissingSubcommandIsAnErrorNotTheDifferencesExitCode() {
        Outcome o = run();
        assertEquals(1, o.exit());
        assertTrue(o.err().contains("Missing subcommand"), o.err());
    }

    @Test
    void anUnknownOptionExitsWithOneNotTwo() {
        assertEquals(1, run("data", "--bogus").exit());
        assertEquals(1, run("schema", "--bogus").exit());
    }

    @Test
    void anUnknownFormatIsRejectedBeforeConnecting() {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(captured));
        try {
            assertEquals(1, run("data", "--format", "xml").exit());
        } finally {
            System.setErr(original);
        }
        assertTrue(captured.toString().contains("unknown --format"), captured.toString());
    }

    @Test
    void versionIsPrinted() {
        Outcome o = run("--version");
        assertEquals(0, o.exit());
        assertTrue(o.out().contains("altibase-compare"), o.out());
    }
}
