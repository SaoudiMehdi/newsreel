package com.newsreel.common.lifecycle;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

public class FailFastTest {

    @Test
    public void aThreadDyingOfAnUncaughtExceptionExitsWithCode1() throws Exception {
        AtomicInteger exitCode = new AtomicInteger(-1);
        Thread worker = new Thread(() -> {
            throw new IllegalStateException("Could not reach any contact point");
        }, "worker");
        worker.setUncaughtExceptionHandler(FailFast.handler(exitCode::set));

        worker.start();
        worker.join();

        assertEquals(FailFast.EXIT_CODE, exitCode.get());
        assertEquals(1, FailFast.EXIT_CODE);
    }

    @Test
    public void installSetsTheDefaultHandlerForEveryThread() {
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        try {
            FailFast.install();
            assertNotNull(Thread.getDefaultUncaughtExceptionHandler());
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
    }
}
