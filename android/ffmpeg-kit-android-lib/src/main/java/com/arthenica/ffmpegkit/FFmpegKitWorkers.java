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

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Build;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.ByteArrayOutputStream;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * <p>The calling process's pool of {@link FFmpegKitWorker} processes. Executions wait in one queue
 * and are run in order by one dispatcher thread per worker, so each worker runs one execution of
 * this process at a time. A worker is bound when it is first needed and unbound after
 * {@link #IDLE_TIMEOUT_MILLIS} without use, which makes its process exit.
 */
final class FFmpegKitWorkers {

    /**
     * One entry per worker process declared in the library manifest. Their number is the maximum
     * pool size.
     */
    static final Class<?>[] SERVICES = {
            FFmpegKitWorker.Process0.class, FFmpegKitWorker.Process1.class, FFmpegKitWorker.Process2.class, FFmpegKitWorker.Process3.class,
            FFmpegKitWorker.Process4.class, FFmpegKitWorker.Process5.class, FFmpegKitWorker.Process6.class, FFmpegKitWorker.Process7.class};

    private static final long IDLE_TIMEOUT_MILLIS = 60_000;

    /** How long a dead worker's crash report may take to arrive */
    private static final long CRASH_REPORT_TIMEOUT_MILLIS = 1000;
    /** Limits what a compromised worker can make this process buffer. A real report is far smaller. */
    private static final int MAX_CRASH_REPORT_BYTES = 64 * 1024;

    private static final Object lock = new Object();

    /* Runs idle timeouts and, from API level 29 on, the service connection callbacks */
    private static final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        final Thread thread = new Thread(runnable, "ffmpeg-kit-workers");
        thread.setDaemon(true);
        return thread;
    });

    /* Guarded by lock */
    private static Context context;
    private static Worker[] workers;
    private static boolean dispatchersStarted;
    private static final Queue<Execution> queue = new ArrayDeque<>();
    /* Queued and dispatched executions */
    private static final List<Execution> executions = new ArrayList<>();

    interface WorkerCall<T> {
        T call(IFFmpegKitWorker worker) throws RemoteException;
    }

    /**
     * Receives the result of an execution: its return code, or the reason it failed.
     */
    interface Completion {
        void complete(int returnCode, Exception failure);
    }

    private static final class Worker implements ServiceConnection {
        final ComponentName component;
        boolean bound;
        IFFmpegKitWorker binder;
        Execution execution;
        int users;
        long idleSince;
        ScheduledFuture<?> idleTimeout;

        Worker(final ComponentName component) {
            this.component = component;
        }

        @Override
        public void onServiceConnected(final ComponentName name, final IBinder service) {
            synchronized (lock) {
                binder = IFFmpegKitWorker.Stub.asInterface(service);
                lock.notifyAll();
            }
        }

        @Override
        public void onServiceDisconnected(final ComponentName name) {
            synchronized (lock) {
                disconnect(this);
            }
        }

        @Override
        public void onBindingDied(final ComponentName name) {
            onServiceDisconnected(name);
        }
    }

    /**
     * An execution of this process. Its worker reports logs and statistics to it and opens SAF
     * urls and files through it.
     */
    private static final class Execution extends IFFmpegKitExecution.Stub {
        private static final int AVIO_FLAG_READ = 1;
        private static final int AVIO_FLAG_WRITE = 2;
        private static final int PIPE_BUF = 4096;
        private static final int FIFO_POLL_MILLIS = 100;
        /** How long a finished worker may keep a named pipe output open without writing to it */
        private static final long FIFO_CLOSE_TIMEOUT_MILLIS = 2000;
        /** More than an anonymous pipe holds, so a finished worker can't keep a copy running */
        private static final long MAX_FIFO_BYTES_AFTER_FINISH = 1024 * 1024;

        final AbstractSession session;
        final long sessionId;
        final Completion completion;
        final FileAllowlist files;
        final List<Thread> fifoCopies = new ArrayList<>();
        volatile boolean finished;
        Worker worker;
        IFFmpegKitWorker dispatchedTo;
        boolean completed;

        Execution(final AbstractSession session, final Completion completion) {
            this.session = session;
            this.sessionId = session.getSessionId();
            this.completion = completion;
            this.files = new FileAllowlist(session.getArguments(), !session.isFFmpeg());
        }

        void complete(final int returnCode, final Exception failure) {
            try {
                completion.complete(returnCode, failure);
            } catch (final RuntimeException e) {
                // A dispatcher must survive this, or the pool loses a worker slot
                android.util.Log.e(FFmpegKitConfig.TAG, "Failed to complete an execution.", e);
            }
            synchronized (lock) {
                completed = true;
                lock.notifyAll();
            }
        }

        @Override
        public void log(final int level, final byte[] message) {
            FFmpegKitConfig.log(sessionId, level, message);
        }

        @Override
        public void statistics(final int videoFrameNumber, final float videoFps, final float videoQuality, final long size, final double time, final double bitrate, final double speed) {
            FFmpegKitConfig.statistics(sessionId, videoFrameNumber, videoFps, videoQuality, size, time, bitrate, speed);
        }

        @Override
        public ParcelFileDescriptor safOpen(final int safId) {
            if (finished || !files.allowsSaf(safId)) {
                android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: refused to open SAF id %d.", sessionId, safId));
                return null;
            }
            // Content providers of this process would otherwise check the worker's isolated uid
            final long identity = Binder.clearCallingIdentity();
            try {
                return FFmpegKitConfig.safOpen(safId);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
        }

        @Override
        public ParcelFileDescriptor openFile(final String path, final int flags, final int[] errno) {
            final boolean write = (flags & OsConstants.O_ACCMODE) != OsConstants.O_RDONLY || (flags & (OsConstants.O_CREAT | OsConstants.O_TRUNC)) != 0;
            if (finished || !files.allows(path, write)) {
                android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: refused to open %s for %s.", sessionId, path, write ? "writing" : "reading"));
                errno[0] = OsConstants.EACCES;
                return null;
            }
            try {
                final FileDescriptor descriptor = Os.open(path, flags | OsConstants.O_CLOEXEC, 0666);
                try {
                    if (OsConstants.S_ISFIFO(Os.fstat(descriptor).st_mode)) {
                        return write ? pipeToFifo(descriptor) : fifoToPipe(descriptor);
                    }
                    return ParcelFileDescriptor.dup(descriptor);
                } finally {
                    Os.close(descriptor);
                }
            } catch (final ErrnoException e) {
                errno[0] = e.errno;
            } catch (final IOException e) {
                errno[0] = OsConstants.EIO;
            }
            return null;
        }

        @Override
        public int checkFile(final String path, final int mask) {
            if (finished || !files.allows(path, false)) {
                android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: refused to check %s.", sessionId, path));
                return -OsConstants.EACCES;
            }
            try {
                Os.access(path, OsConstants.F_OK);
            } catch (final ErrnoException e) {
                return -e.errno;
            }
            int accessible = 0;
            if ((mask & AVIO_FLAG_READ) != 0 && isAccessible(path, OsConstants.R_OK)) {
                accessible |= AVIO_FLAG_READ;
            }
            if ((mask & AVIO_FLAG_WRITE) != 0 && files.allows(path, true) && isAccessible(path, OsConstants.W_OK)) {
                accessible |= AVIO_FLAG_WRITE;
            }
            return accessible;
        }

        /**
         * Returns an anonymous pipe whose data a thread copies to the given named pipe. Isolated
         * processes may not use the app's named pipes, but they may use its anonymous pipes.
         *
         * <p>Once the execution has finished, the thread only copies what the worker wrote before:
         * it stops if the worker keeps its end open without writing, or keeps writing.
         */
        private ParcelFileDescriptor pipeToFifo(final FileDescriptor fifo) throws IOException {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor fifoDescriptor = ParcelFileDescriptor.dup(fifo);
            final Thread thread = new Thread(() -> {
                try (ParcelFileDescriptor input = pipe[0];
                     OutputStream output = new ParcelFileDescriptor.AutoCloseOutputStream(fifoDescriptor)) {
                    final StructPollfd[] pollFds = {new StructPollfd()};
                    pollFds[0].fd = input.getFileDescriptor();
                    pollFds[0].events = (short) OsConstants.POLLIN;
                    final byte[] buffer = new byte[64 * 1024];
                    long idleSince = 0;
                    long copiedAfterFinish = 0;
                    while (true) {
                        if (Os.poll(pollFds, FIFO_POLL_MILLIS) == 0) {
                            if (finished) {
                                final long now = SystemClock.uptimeMillis();
                                if (idleSince == 0) {
                                    idleSince = now;
                                } else if (now - idleSince >= FIFO_CLOSE_TIMEOUT_MILLIS) {
                                    android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: worker didn't close a named pipe output.", sessionId));
                                    break;
                                }
                            }
                            continue;
                        }
                        final int read = Os.read(input.getFileDescriptor(), buffer, 0, buffer.length);
                        if (read <= 0) {
                            break;
                        }
                        idleSince = 0;
                        if (finished) {
                            copiedAfterFinish += read;
                            if (copiedAfterFinish > MAX_FIFO_BYTES_AFTER_FINISH) {
                                android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: worker kept writing a named pipe output.", sessionId));
                                break;
                            }
                        }
                        output.write(buffer, 0, read);
                    }
                } catch (final IOException | ErrnoException e) {
                    android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: failed to copy to a named pipe.", sessionId), e);
                }
            });
            startFifoCopy(thread);
            return pipe[1];
        }

        /**
         * Returns an anonymous pipe that a thread fills from the given named pipe, for the same
         * reason as {@link #pipeToFifo}. The thread stops once the execution has finished, even if
         * the named pipe's writer is still open.
         */
        private ParcelFileDescriptor fifoToPipe(final FileDescriptor fifo) throws IOException {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor fifoDescriptor = ParcelFileDescriptor.dup(fifo);
            final Thread thread = new Thread(() -> {
                try (ParcelFileDescriptor input = fifoDescriptor;
                     ParcelFileDescriptor output = pipe[1]) {
                    final StructPollfd[] pollFds = {new StructPollfd()};
                    pollFds[0].fd = input.getFileDescriptor();
                    pollFds[0].events = (short) OsConstants.POLLIN;
                    final StructPollfd[] outputPollFds = {new StructPollfd()};
                    outputPollFds[0].fd = output.getFileDescriptor();
                    outputPollFds[0].events = (short) OsConstants.POLLOUT;
                    final byte[] buffer = new byte[64 * 1024];
                    copy:
                    while (!finished) {
                        if (Os.poll(pollFds, FIFO_POLL_MILLIS) == 0) {
                            continue;
                        }
                        final int read = Os.read(input.getFileDescriptor(), buffer, 0, buffer.length);
                        if (read <= 0) {
                            break;
                        }
                        // Writes of at most PIPE_BUF bytes don't block once the pipe is writable,
                        // so a worker that stops reading can't keep this thread from finishing
                        int written = 0;
                        while (written < read) {
                            if (finished) {
                                break copy;
                            }
                            if (Os.poll(outputPollFds, FIFO_POLL_MILLIS) == 0) {
                                continue;
                            }
                            written += Os.write(output.getFileDescriptor(), buffer, written, Math.min(read - written, PIPE_BUF));
                        }
                    }
                } catch (final IOException | ErrnoException e) {
                    android.util.Log.w(FFmpegKitConfig.TAG, String.format("Session %d: failed to copy from a named pipe.", sessionId), e);
                }
            });
            startFifoCopy(thread);
            return pipe[0];
        }

        private void startFifoCopy(final Thread thread) {
            thread.setName("ffmpeg-kit-fifo");
            thread.setDaemon(true);
            synchronized (fifoCopies) {
                fifoCopies.add(thread);
            }
            thread.start();
        }

        /**
         * Stops copying from named pipes and waits until the data the worker wrote to named pipes
         * is copied, so that their readers have all of it once the execution completes.
         */
        void finishFifoCopies() {
            finished = true;
            final List<Thread> threads;
            synchronized (fifoCopies) {
                threads = new ArrayList<>(fifoCopies);
            }
            for (final Thread thread : threads) {
                try {
                    thread.join();
                } catch (final InterruptedException ignored) {
                }
            }
        }

        private static boolean isAccessible(final String path, final int mode) {
            try {
                return Os.access(path, mode);
            } catch (final ErrnoException e) {
                return false;
            }
        }

        @Override
        public boolean isCancelled() {
            return session.cancelRequested;
        }
    }

    private FFmpegKitWorkers() {
    }

    static void init(final Context context, final int maxWorkers) {
        if (maxWorkers < 1 || maxWorkers > SERVICES.length) {
            throw new IllegalArgumentException(String.format("maxWorkers must be between 1 and %d, not %d.", SERVICES.length, maxWorkers));
        }
        synchronized (lock) {
            if (FFmpegKitWorkers.context == null) {
                FFmpegKitWorkers.context = context.getApplicationContext();
                workers = new Worker[maxWorkers];
                for (int i = 0; i < maxWorkers; i++) {
                    workers[i] = new Worker(new ComponentName(context, SERVICES[i]));
                }
            }
        }
    }

    /**
     * Queues an execution and waits until <code>completion</code> has received its result.
     */
    static void execute(final AbstractSession session, final Completion completion) {
        final Execution execution = new Execution(session, completion);
        final IllegalStateException rejection;
        synchronized (lock) {
            rejection = rejection(true);
            if (rejection == null) {
                enqueue(execution);
                while (!execution.completed) {
                    waitForChange();
                }
            }
        }
        if (rejection != null) {
            execution.complete(0, rejection);
        }
    }

    /**
     * Queues an execution. <code>completion</code> receives its result on a dispatcher thread, or
     * on the calling thread if the execution can't be queued.
     */
    static void executeAsync(final AbstractSession session, final Completion completion) {
        final Execution execution = new Execution(session, completion);
        final IllegalStateException rejection;
        synchronized (lock) {
            rejection = rejection(false);
            if (rejection == null) {
                enqueue(execution);
            }
        }
        if (rejection != null) {
            execution.complete(0, rejection);
        }
    }

    private static void enqueue(final Execution execution) {
        executions.add(execution);
        queue.add(execution);
        if (!dispatchersStarted) {
            dispatchersStarted = true;
            for (int i = 0; i < workers.length; i++) {
                final Thread thread = new Thread(FFmpegKitWorkers::dispatch, "ffmpeg-kit-dispatcher-" + i);
                thread.setDaemon(true);
                thread.start();
            }
        }
        lock.notifyAll();
    }

    /**
     * Body of a dispatcher thread. Since there is one dispatcher per worker, a free worker is
     * always left for the execution it takes.
     */
    private static void dispatch() {
        while (true) {
            final Execution execution;
            synchronized (lock) {
                while (queue.isEmpty()) {
                    waitForChange();
                }
                execution = queue.remove();
            }

            int returnCode = ReturnCode.CANCEL;
            Exception failure = null;
            try {
                returnCode = run(execution);
            } catch (final RemoteException | IOException | RuntimeException e) {
                failure = e;
            } finally {
                synchronized (lock) {
                    executions.remove(execution);
                    if (execution.worker != null) {
                        execution.worker.execution = null;
                        release(execution.worker);
                    }
                }
            }
            execution.finishFifoCopies();
            execution.complete(returnCode, failure);
        }
    }

    /**
     * Runs an execution in a free worker.
     *
     * @return the return code of the execution, {@link ReturnCode#CANCEL} if it was cancelled
     * before it started
     * @throws DeadObjectException if the worker process died
     */
    private static int run(final Execution execution) throws RemoteException, IOException {
        final IFFmpegKitWorker binder;
        synchronized (lock) {
            if (execution.session.cancelRequested) {
                return ReturnCode.CANCEL;
            }
            final Worker worker = findWorker(true);
            worker.execution = execution;
            execution.worker = worker;
            binder = connect(worker, execution);
            if (execution.session.cancelRequested) {
                return ReturnCode.CANCEL;
            }
            execution.dispatchedTo = binder;
        }

        final ParcelFileDescriptor[] crashPipe = ParcelFileDescriptor.createPipe();
        try (ParcelFileDescriptor crashReport = crashPipe[0]) {
            // This process closes its copy of the write end before reading, so reading ends once the worker is gone
            try (ParcelFileDescriptor crashReportWriter = crashPipe[1]) {
                return binder.execute(!execution.session.isFFmpeg(), execution.sessionId, execution.session.getArguments(), execution,
                        FFmpegKitConfig.isRedirectionEnabled(), FFmpegKitConfig.getLogLevel().getValue(),
                        FFmpegKitConfig.getEnvironment(), FFmpegKitConfig.getIgnoredSignals(), crashReportWriter);
            } catch (final DeadObjectException e) {
                synchronized (lock) {
                    if (execution.worker.binder == binder) {
                        disconnect(execution.worker);
                    }
                }
                throw workerDied(execution.worker, e, readCrashReport(crashReport));
            }
        }
    }

    /**
     * Returns the crash report a dead worker wrote, or null if it wrote none, such as when the
     * system killed it.
     */
    private static String readCrashReport(final ParcelFileDescriptor crashReport) {
        final ByteArrayOutputStream report = new ByteArrayOutputStream();
        final StructPollfd[] pollFds = {new StructPollfd()};
        pollFds[0].fd = crashReport.getFileDescriptor();
        pollFds[0].events = (short) OsConstants.POLLIN;
        final byte[] buffer = new byte[4096];
        final long deadline = SystemClock.uptimeMillis() + CRASH_REPORT_TIMEOUT_MILLIS;
        try {
            long remaining;
            while (report.size() < MAX_CRASH_REPORT_BYTES && (remaining = deadline - SystemClock.uptimeMillis()) > 0
                    && Os.poll(pollFds, (int) remaining) > 0) {
                final int read = Os.read(crashReport.getFileDescriptor(), buffer, 0, Math.min(buffer.length, MAX_CRASH_REPORT_BYTES - report.size()));
                if (read <= 0) {
                    break;
                }
                report.write(buffer, 0, read);
            }
        } catch (final ErrnoException | InterruptedIOException e) {
            android.util.Log.w(FFmpegKitConfig.TAG, "Failed to read a worker's crash report.", e);
        }
        return report.size() > 0 ? new String(report.toByteArray(), StandardCharsets.UTF_8) : null;
    }

    /**
     * Calls a worker outside of any execution, such as to read version information.
     */
    static <T> T call(final WorkerCall<T> call) {
        final Worker worker;
        synchronized (lock) {
            final IllegalStateException rejection = rejection(true);
            if (rejection != null) {
                throw rejection;
            }
            worker = findWorker(false);
        }

        try {
            final IFFmpegKitWorker binder;
            synchronized (lock) {
                binder = connect(worker, null);
            }
            return call.call(binder);
        } catch (final RemoteException e) {
            throw new IllegalStateException("FFmpegKit worker call failed.", e);
        } finally {
            synchronized (lock) {
                release(worker);
            }
        }
    }

    /**
     * Cancels a session of this process, also before its execution started, or all queued and
     * running executions if <code>sessionId</code> is 0.
     */
    static void cancel(final long sessionId) {
        final List<Execution> dequeued = new ArrayList<>();
        synchronized (lock) {
            if (sessionId != 0) {
                final Session session = FFmpegKitConfig.getSession(sessionId);
                if (session instanceof AbstractSession) {
                    ((AbstractSession) session).cancelRequested = true;
                }
            }
            for (final Execution execution : executions) {
                if (sessionId != 0 && execution.sessionId != sessionId) {
                    continue;
                }
                execution.session.cancelRequested = true;
                if (queue.remove(execution)) {
                    dequeued.add(execution);
                } else if (execution.dispatchedTo != null) {
                    try {
                        execution.dispatchedTo.cancel(execution);
                    } catch (final RemoteException ignored) {
                        // The worker died, which fails the execution anyway
                    }
                }
            }
            executions.removeAll(dequeued);
            lock.notifyAll();
        }

        // Queued executions end right away instead of when a dispatcher reaches them
        for (final Execution execution : dequeued) {
            execution.complete(ReturnCode.CANCEL, null);
        }
    }

    /**
     * Picks a worker, preferring one that is already connected.
     *
     * @param forExecution true to only return workers without an execution
     * @return the worker, or null if none is free
     */
    private static Worker findWorker(final boolean forExecution) {
        Worker candidate = null;
        for (final Worker worker : workers) {
            if (forExecution && worker.execution != null) {
                continue;
            }
            if (worker.binder != null) {
                return worker;
            }
            if (candidate == null) {
                candidate = worker;
            }
        }
        return candidate;
    }

    /**
     * Binds the worker if needed and waits until it is connected. The caller must release it.
     *
     * @return the worker's binder, or null if <code>execution</code> was cancelled meanwhile
     */
    private static IFFmpegKitWorker connect(final Worker worker, final Execution execution) throws RemoteException {
        worker.users++;
        if (worker.idleTimeout != null) {
            worker.idleTimeout.cancel(false);
            worker.idleTimeout = null;
        }

        if (!worker.bound) {
            final Intent intent = new Intent().setComponent(worker.component);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                worker.bound = context.bindService(intent, Context.BIND_AUTO_CREATE, scheduler, worker);
            } else {
                worker.bound = context.bindService(intent, worker, Context.BIND_AUTO_CREATE);
            }
            if (!worker.bound) {
                context.unbindService(worker);
                throw new IllegalStateException(String.format("Failed to bind %s.", worker.component.flattenToShortString()));
            }
        }

        while (worker.bound && worker.binder == null && (execution == null || !execution.session.cancelRequested)) {
            waitForChange();
        }
        if (!worker.bound) {
            throw workerDied(worker, null, null);
        }
        return worker.binder;
    }

    private static void release(final Worker worker) {
        worker.users--;
        if (worker.users == 0 && worker.bound) {
            worker.idleSince = SystemClock.uptimeMillis();
            worker.idleTimeout = scheduler.schedule(() -> {
                synchronized (lock) {
                    if (worker.users == 0 && SystemClock.uptimeMillis() - worker.idleSince >= IDLE_TIMEOUT_MILLIS) {
                        disconnect(worker);
                    }
                }
            }, IDLE_TIMEOUT_MILLIS, TimeUnit.MILLISECONDS);
        }
        lock.notifyAll();
    }

    /**
     * Unbinds a worker that died or is no longer needed. The next use binds it again, which
     * starts a new worker process.
     */
    private static void disconnect(final Worker worker) {
        if (worker.bound) {
            context.unbindService(worker);
            worker.bound = false;
            worker.binder = null;
            lock.notifyAll();
        }
    }

    private static DeadObjectException workerDied(final Worker worker, final RemoteException cause, final String crashReport) {
        String processName;
        try {
            processName = context.getPackageManager().getServiceInfo(worker.component, 0).processName;
        } catch (final PackageManager.NameNotFoundException e) {
            processName = worker.component.flattenToShortString();
        }
        String message = String.format("FFmpegKit worker process %s died.", processName);
        if (crashReport != null) {
            message += "\n" + crashReport;
        }
        final DeadObjectException exception = new DeadObjectException(message);
        exception.initCause(cause);
        return exception;
    }

    private static void waitForChange() {
        try {
            lock.wait();
        } catch (final InterruptedException ignored) {
        }
    }

    /**
     * Returns why the calling thread can't queue an execution, or wait for one if
     * <code>wait</code> is true. Returns null if it can.
     */
    private static IllegalStateException rejection(final boolean wait) {
        if (context == null) {
            return new IllegalStateException("FFmpegKitConfig.init() was not called in this process.");
        }
        if (wait && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q && Looper.getMainLooper().isCurrentThread()) {
            // Before API level 29, service connections are reported to the main thread, which would wait for them
            return new IllegalStateException("FFmpegKit can't wait for a worker on the main thread before API level 29.");
        }
        return null;
    }
}
