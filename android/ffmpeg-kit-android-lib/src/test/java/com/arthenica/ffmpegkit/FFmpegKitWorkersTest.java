/*
 * Copyright (c) 2026 Beeper
 *
 * This file is part of FFmpegKit.
 *
 * FFmpegKit is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * FFmpegKit is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 *  You should have received a copy of the GNU Lesser General Public License
 *  along with FFmpegKit.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.arthenica.ffmpegkit;

import static com.arthenica.ffmpegkit.FFmpegSessionTest.TEST_ARGUMENTS;

import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Runs without {@link FFmpegKitConfig#init}, so every execution is rejected.
 */
public class FFmpegKitWorkersTest {

    @Test
    public void rejectedAsyncExecutionFails() throws InterruptedException {
        final CountDownLatch completed = new CountDownLatch(1);
        final AtomicReference<String> callbackThread = new AtomicReference<>();
        final FFmpegSession session = FFmpegKit.executeWithArgumentsAsync(TEST_ARGUMENTS, s -> {
            callbackThread.set(Thread.currentThread().getName());
            completed.countDown();
        });

        Assert.assertTrue(completed.await(5, TimeUnit.SECONDS));
        Assert.assertTrue(callbackThread.get(), callbackThread.get().startsWith("ffmpeg-kit-callback-"));
        assertRejected(session);
    }

    @Test
    public void completeCallbacksCanWaitForEachOther() throws InterruptedException {
        final CountDownLatch first = new CountDownLatch(1);
        final CountDownLatch second = new CountDownLatch(1);
        final CountDownLatch both = new CountDownLatch(2);
        FFmpegKit.executeWithArgumentsAsync(TEST_ARGUMENTS, s -> {
            first.countDown();
            awaitQuietly(second);
            both.countDown();
        });
        FFmpegKit.executeWithArgumentsAsync(TEST_ARGUMENTS, s -> {
            second.countDown();
            awaitQuietly(first);
            both.countDown();
        });

        Assert.assertTrue(both.await(5, TimeUnit.SECONDS));
    }

    private static void awaitQuietly(final CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (final InterruptedException ignored) {
        }
    }

    @Test
    public void rejectedSyncExecutionFails() {
        assertRejected(FFmpegKit.executeWithArguments(TEST_ARGUMENTS));
    }

    @Test
    public void syncExecutionCallsGlobalCompleteCallback() {
        final AtomicReference<FFmpegSession> completed = new AtomicReference<>();
        FFmpegKitConfig.enableFFmpegSessionCompleteCallback(completed::set);
        try {
            final FFmpegSession session = FFmpegKit.executeWithArguments(TEST_ARGUMENTS);
            Assert.assertSame(session, completed.get());
        } finally {
            FFmpegKitConfig.enableFFmpegSessionCompleteCallback(null);
        }
    }

    private static void assertRejected(final FFmpegSession session) {
        Assert.assertEquals(SessionState.FAILED, session.getState());
        Assert.assertTrue(session.getFailStackTrace(), session.getFailStackTrace().contains("FFmpegKitConfig.init() was not called"));

        for (int i = 0; i <= FFmpegKitConfig.getSessionHistorySize(); i++) {
            FFmpegSession.create(TEST_ARGUMENTS);
        }
        Assert.assertNull(FFmpegKitConfig.getSession(session.getSessionId()));
    }
}
