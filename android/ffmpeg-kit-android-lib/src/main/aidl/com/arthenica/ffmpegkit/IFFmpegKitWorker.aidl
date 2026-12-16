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

import com.arthenica.ffmpegkit.IFFmpegKitExecution;

interface IFFmpegKitWorker {

    /**
     * Runs one FFmpeg or FFprobe execution and returns its return code after all of its logs and
     * statistics were delivered to <code>execution</code>. The other arguments are the caller's
     * process-wide settings, which are applied before the execution starts. If the worker crashes
     * during the execution, it writes a backtrace to <code>crashReport</code>.
     */
    int execute(boolean ffprobe, long sessionId, in String[] arguments, IFFmpegKitExecution execution,
            boolean redirectionEnabled, int logLevel, in Map environment, in int[] ignoredSignals,
            in ParcelFileDescriptor crashReport);

    oneway void cancel(IFFmpegKitExecution execution);

    String getFFmpegVersion();

    String getVersion();

    String getBuildDate();

    boolean isLTSBuild();

    String getAbi();

    String getCpuAbi();

    String getBuildConfiguration();
}
