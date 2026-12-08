package com.f9n.altibase.compare;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Option;

/** --debug and --trace, shared by the subcommands. Logging goes to stderr; reports go to stdout. */
public class LoggingOptions {

    @Option(names = {"--debug"}, description = "Enable debug logging", defaultValue = "false")
    boolean debug;

    @Option(names = {"--trace"}, description = "Enable trace logging (very verbose, includes column details)", defaultValue = "false")
    boolean trace;

    public void apply() {
        if (!trace && !debug) {
            return;
        }
        LoggerContext ctx = (LoggerContext) LoggerFactory.getILoggerFactory();
        ctx.getLogger("com.f9n.altibase.compare").setLevel(trace ? Level.TRACE : Level.DEBUG);
    }
}
