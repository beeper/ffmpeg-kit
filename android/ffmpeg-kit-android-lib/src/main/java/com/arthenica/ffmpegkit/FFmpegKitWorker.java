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

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.OsConstants;

import com.arthenica.smartexception.java.Exceptions;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>Runs FFmpeg and FFprobe executions in a process of its own, so that executions run in
 * parallel and a native crash only takes down the worker. The library manifest declares one
 * subclass per worker process, and {@link FFmpegKitWorkers} binds them.
 *
 * <p>The native library is only loaded in worker processes. Workers run as isolated processes,
 * so they open files through the calling process.
 */
public abstract class FFmpegKitWorker extends Service {

    public static final class Process0 extends FFmpegKitWorker {
    }

    public static final class Process1 extends FFmpegKitWorker {
    }

    public static final class Process2 extends FFmpegKitWorker {
    }

    public static final class Process3 extends FFmpegKitWorker {
    }

    public static final class Process4 extends FFmpegKitWorker {
    }

    public static final class Process5 extends FFmpegKitWorker {
    }

    public static final class Process6 extends FFmpegKitWorker {
    }

    public static final class Process7 extends FFmpegKitWorker {
    }

    static {
        NativeLoader.loadFFmpegKitAbiDetect();
        NativeLoader.loadFFmpegKit();

        android.util.Log.i(FFmpegKitConfig.TAG, String.format("Loaded ffmpeg-kit-%s-%s-%s-%s.", Packages.getPackageName(Packages.getExternalLibraries(AbiDetect.getNativeBuildConf())), AbiDetect.getLoadedAbi(), getVersionWithLTS(), getNativeBuildDate()));
    }

    /* Accessed on the main thread only */
    private static boolean serviceCreated;

    /**
     * The execution that runs in this worker, together with its session id and the native epoch
     * that its log and statistics messages carry.
     */
    private static final class RunningExecution {
        final IFFmpegKitExecution execution;
        final long sessionId;
        final long epoch;

        RunningExecution(final IFFmpegKitExecution execution, final long sessionId, final long epoch) {
            this.execution = execution;
            this.sessionId = sessionId;
            this.epoch = epoch;
        }
    }

    /* Guarded by FFmpegKitWorker.class */
    private static final List<IBinder> waitingExecutions = new ArrayList<>();
    private static volatile RunningExecution running;

    private static final Map<Integer, ParcelFileDescriptor> safDescriptors = new HashMap<>();

    private final IFFmpegKitWorker.Stub binder = new IFFmpegKitWorker.Stub() {

        @Override
        public int execute(final boolean ffprobe, final long sessionId, final String[] arguments, final IFFmpegKitExecution execution,
                           final boolean redirectionEnabled, final int logLevel, final Map environment, final int[] ignoredSignals,
                           final ParcelFileDescriptor crashReport) {
            if (!startExecution(sessionId, execution)) {
                closeQuietly(crashReport);
                return ReturnCode.CANCEL;
            }

            // The native side keeps a duplicate of the descriptor
            setNativeCrashReport(crashReport.getFd());
            closeQuietly(crashReport);
            try {
                // The caller's cancel may have arrived before startExecution() registered the
                // execution. Cancels from now on reach the native session.
                if (isCancelled(execution)) {
                    nativeFFmpegCancel(sessionId);
                }
                if (redirectionEnabled) {
                    enableNativeRedirection();
                } else {
                    disableNativeRedirection();
                }
                setNativeLogLevel(logLevel);
                for (final Object name : environment.keySet()) {
                    setNativeEnvironmentVariable((String) name, (String) environment.get(name));
                }
                for (final int signal : ignoredSignals) {
                    ignoreNativeSignal(signal);
                }

                final int returnCode = ffprobe ? nativeFFprobeExecute(sessionId, arguments) : nativeFFmpegExecute(sessionId, arguments);
                if (redirectionEnabled) {
                    waitForMessagesInTransmit(sessionId);
                }
                return returnCode;
            } finally {
                setNativeCrashReport(-1);
                finishExecution();
            }
        }

        @Override
        public void cancel(final IFFmpegKitExecution execution) {
            synchronized (FFmpegKitWorker.class) {
                if (running != null && running.execution.asBinder() == execution.asBinder()) {
                    nativeFFmpegCancel(running.sessionId);
                } else if (waitingExecutions.remove(execution.asBinder())) {
                    FFmpegKitWorker.class.notifyAll();
                }
            }
        }

        @Override
        public String getFFmpegVersion() {
            return getNativeFFmpegVersion();
        }

        @Override
        public String getVersion() {
            return getVersionWithLTS();
        }

        @Override
        public String getBuildDate() {
            return getNativeBuildDate();
        }

        @Override
        public boolean isLTSBuild() {
            return AbiDetect.isNativeLTSBuild();
        }

        @Override
        public String getAbi() {
            return AbiDetect.getLoadedAbi();
        }

        @Override
        public String getCpuAbi() {
            return AbiDetect.getNativeCpuAbi();
        }

        @Override
        public String getBuildConfiguration() {
            return AbiDetect.getNativeBuildConf();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        serviceCreated = true;
    }

    @Override
    public IBinder onBind(final Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        serviceCreated = false;

        // The service is destroyed once no process is bound to it anymore. Exiting frees the
        // worker's memory right away instead of leaving a cached process behind. The exit waits
        // until onDestroy() was reported, and is skipped if the service was bound again meanwhile.
        new Handler(Looper.getMainLooper()).post(() -> {
            if (!serviceCreated) {
                System.exit(0);
            }
        });
    }

    /**
     * Waits until no other execution runs in this worker. Workers are shared by all processes of
     * the app, so an execution of another process may still be running here.
     *
     * @return false if the execution was cancelled while waiting
     */
    private static boolean startExecution(final long sessionId, final IFFmpegKitExecution execution) {
        final IBinder token = execution.asBinder();
        synchronized (FFmpegKitWorker.class) {
            waitingExecutions.add(token);
            while (running != null && waitingExecutions.contains(token)) {
                try {
                    FFmpegKitWorker.class.wait();
                } catch (final InterruptedException ignored) {
                }
            }
            if (!waitingExecutions.remove(token)) {
                return false;
            }
            running = new RunningExecution(execution, sessionId, nativeAddSession(sessionId));
            return true;
        }
    }

    private static boolean isCancelled(final IFFmpegKitExecution execution) {
        try {
            return execution.isCancelled();
        } catch (final RemoteException e) {
            return true;
        }
    }

    private static void finishExecution() {
        synchronized (FFmpegKitWorker.class) {
            running = null;
            FFmpegKitWorker.class.notifyAll();
        }
    }

    /**
     * Waits until the native callback thread has passed on all logs and statistics of this
     * execution, including those of library threads, which log with session id 0.
     */
    private static void waitForMessagesInTransmit(final long sessionId) {
        final long timeout = SystemClock.uptimeMillis() + AbstractSession.DEFAULT_TIMEOUT_FOR_ASYNCHRONOUS_MESSAGES_IN_TRANSMIT;
        while ((messagesInTransmit(sessionId) != 0 || messagesInTransmit(0) != 0) && SystemClock.uptimeMillis() < timeout) {
            SystemClock.sleep(1);
        }
    }

    private static void closeQuietly(final ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (final IOException ignored) {
        }
    }

    private static String getVersionWithLTS() {
        if (AbiDetect.isNativeLTSBuild()) {
            return String.format("%s-lts", getNativeVersion());
        } else {
            return getNativeVersion();
        }
    }

    /**
     * Called by the native library for each log line.
     *
     * @param epoch native epoch of the execution that was running when the line was logged
     */
    private static void log(final long epoch, final int levelValue, final byte[] logMessage) {
        final IFFmpegKitExecution execution = runningExecution(epoch);
        if (execution != null) {
            try {
                execution.log(levelValue, logMessage);
            } catch (final RemoteException e) {
                cancelAbandonedExecution(execution);
            }
        }
    }

    /**
     * Called by the native library for each statistics entry.
     *
     * @param epoch native epoch of the execution that was running when the entry was created
     */
    private static void statistics(final long epoch, final int videoFrameNumber,
                                   final float videoFps, final float videoQuality, final long size,
                                   final double time, final double bitrate, final double speed) {
        final IFFmpegKitExecution execution = runningExecution(epoch);
        if (execution != null) {
            try {
                execution.statistics(videoFrameNumber, videoFps, videoQuality, size, time, bitrate, speed);
            } catch (final RemoteException e) {
                cancelAbandonedExecution(execution);
            }
        }
    }

    /**
     * Returns the execution that messages of the given epoch belong to, or null for messages that
     * the callback thread passes on after their execution finished. These are dropped, since they
     * would otherwise reach the next execution, possibly of another calling process. The epoch
     * also covers messages of FFmpeg's own threads, which log with session id 0.
     */
    private static IFFmpegKitExecution runningExecution(final long epoch) {
        final RunningExecution current = running;
        return current != null && current.epoch == epoch ? current.execution : null;
    }

    /**
     * Stops an execution whose calling process died.
     */
    private static void cancelAbandonedExecution(final IFFmpegKitExecution execution) {
        synchronized (FFmpegKitWorker.class) {
            if (running != null && running.execution == execution) {
                nativeFFmpegCancel(running.sessionId);
            }
        }
    }

    /**
     * Called by the native library to open an SAF protocol url.
     *
     * @param safId SAF id part of an SAF protocol url
     * @return file descriptor created for this SAF id or 0 if an error occurs
     */
    private static int safOpen(final int safId) {
        final RunningExecution current = running;
        if (current == null) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("No execution to open SAF id %d for.", safId));
            return 0;
        }
        try {
            final ParcelFileDescriptor parcelFileDescriptor = current.execution.safOpen(safId);
            if (parcelFileDescriptor != null) {
                final int fd = parcelFileDescriptor.getFd();
                synchronized (safDescriptors) {
                    safDescriptors.put(fd, parcelFileDescriptor);
                }
                return fd;
            }
        } catch (final Exception e) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("Failed to open SAF id: %d.%s", safId, Exceptions.getStackTraceString(e)));
        }

        return 0;
    }

    /**
     * Called by the native library to close a file descriptor created for a SAF protocol url.
     *
     * @param fileDescriptor file descriptor that belongs to a SAF protocol url
     * @return 1 if the given file descriptor is closed successfully, 0 if an error occurs
     */
    private static int safClose(final int fileDescriptor) {
        final ParcelFileDescriptor parcelFileDescriptor;
        synchronized (safDescriptors) {
            parcelFileDescriptor = safDescriptors.remove(fileDescriptor);
        }
        if (parcelFileDescriptor == null) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("SAF fd %d not found.", fileDescriptor));
            return 0;
        }

        try {
            parcelFileDescriptor.close();
            return 1;
        } catch (final IOException e) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("Failed to close SAF fd: %d.%s", fileDescriptor, Exceptions.getStackTraceString(e)));
            return 0;
        }
    }

    /**
     * Called by the native library in place of open() for FFmpeg's file protocol.
     *
     * @param path  UTF-8 bytes of the path
     * @param flags open() flags
     * @return the file descriptor, or a negative errno
     */
    private static int openFile(final byte[] path, final int flags) {
        final RunningExecution current = running;
        if (current == null) {
            android.util.Log.e(FFmpegKitConfig.TAG, "No execution to open a file for.");
            return -OsConstants.EACCES;
        }
        try {
            final int[] errno = new int[1];
            final ParcelFileDescriptor descriptor = current.execution.openFile(new String(path, StandardCharsets.UTF_8), flags, errno);
            return descriptor != null ? descriptor.detachFd() : -errno[0];
        } catch (final Exception e) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("Failed to open a file.%s", Exceptions.getStackTraceString(e)));
            return -OsConstants.EIO;
        }
    }

    /**
     * Called by the native library in place of the url_check of FFmpeg's file protocol.
     *
     * @param path UTF-8 bytes of the path
     * @param mask AVIO_FLAG_* bits to check
     * @return the accessible bits of <code>mask</code>, or a negative errno
     */
    private static int checkFile(final byte[] path, final int mask) {
        final RunningExecution current = running;
        if (current == null) {
            android.util.Log.e(FFmpegKitConfig.TAG, "No execution to check a file for.");
            return -OsConstants.EACCES;
        }
        try {
            return current.execution.checkFile(new String(path, StandardCharsets.UTF_8), mask);
        } catch (final Exception e) {
            android.util.Log.e(FFmpegKitConfig.TAG, String.format("Failed to check a file.%s", Exceptions.getStackTraceString(e)));
            return -OsConstants.EIO;
        }
    }

    private static native void enableNativeRedirection();

    private static native void disableNativeRedirection();

    private static native void setNativeLogLevel(int level);

    private static native String getNativeFFmpegVersion();

    private static native String getNativeVersion();

    private static native int nativeFFmpegExecute(long sessionId, String[] arguments);

    private static native int nativeFFprobeExecute(long sessionId, String[] arguments);

    private static native void nativeFFmpegCancel(long sessionId);

    /**
     * Registers the native session of a new execution.
     *
     * @return the epoch of the execution
     */
    private static native long nativeAddSession(long sessionId);

    /**
     * Returns the number of native messages of this session that the callback thread has not
     * passed on yet.
     */
    private static native int messagesInTransmit(long sessionId);

    private static native String getNativeBuildDate();

    private static native int setNativeEnvironmentVariable(String variableName, String variableValue);

    private static native void ignoreNativeSignal(int signum);

    /**
     * Sets where a native crash during the current execution is reported to.
     *
     * @param fd file descriptor that receives the report, or -1 to stop reporting
     */
    private static native void setNativeCrashReport(int fd);
}
