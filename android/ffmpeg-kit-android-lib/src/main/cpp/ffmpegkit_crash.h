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
 * You should have received a copy of the GNU Lesser General Public License
 * along with FFmpegKit.  If not, see <http://www.gnu.org/licenses/>.
 */

#ifndef FFMPEG_KIT_CRASH_H
#define FFMPEG_KIT_CRASH_H

/**
 * Installs handlers that write a backtrace of a native crash to the crash report file descriptor,
 * then let the previous handlers, such as debuggerd's, handle the crash as before.
 *
 * @return 0 on success, -1 if no handler was installed
 */
int ffmpegkit_crash_init(void);

/**
 * Sets where the next crash is reported to.
 *
 * @param fd file descriptor that receives the report, or -1 to stop reporting
 */
void ffmpegkit_crash_set_report_fd(int fd);

#endif // FFMPEG_KIT_CRASH_H
