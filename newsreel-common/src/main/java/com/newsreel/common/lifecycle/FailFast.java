package com.newsreel.common.lifecycle;

import java.util.function.IntConsumer;

/**
 * Makes a long-running service exit when one of its threads dies of an uncaught exception
 * (ADR-0082), so that Docker's {@code restart: unless-stopped} starts it again.
 *
 * Without it, a service whose work thread dies (e.g. Cassandra refusing connections at
 * startup) stays alive: {@link com.newsreel.common.metrics.MetricsServer}'s HTTP thread isn't a
 * daemon, so the JVM keeps running and the health check, which only asks that endpoint, stays
 * green while nothing is processed.
 */
public final class FailFast {

    /** The status the JVM exits with when a thread dies. */
    public static final int EXIT_CODE = 1;

    private FailFast() {}

    /** Call first in a service's {@code main}: any thread dying from now on exits the JVM. */
    public static void install() {
        Thread.setDefaultUncaughtExceptionHandler(handler(code -> Runtime.getRuntime().exit(code)));
    }

    /** The handler {@link #install()} sets, exiting through {@code exit} (tests pass their own). */
    static Thread.UncaughtExceptionHandler handler(IntConsumer exit) {
        return (thread, e) -> {
            System.err.println("Thread \"" + thread.getName() + "\" died; exiting with status "
                    + EXIT_CODE + " so the container is restarted (ADR-0082)");
            e.printStackTrace();
            exit.accept(EXIT_CODE);
        };
    }
}
