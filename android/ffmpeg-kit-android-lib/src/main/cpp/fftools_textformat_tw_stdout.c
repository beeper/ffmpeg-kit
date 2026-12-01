/*
 * Copyright (c) The FFmpeg developers
 *
 * This file is part of FFmpeg.
 *
 * FFmpeg is free software; you can redistribute it and/or
 * modify it under the terms of the GNU Lesser General Public
 * License as published by the Free Software Foundation; either
 * version 2.1 of the License, or (at your option) any later version.
 *
 * FFmpeg is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU
 * Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public
 * License along with FFmpeg; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston, MA 02110-1301 USA
 */

/*
 * This file is the modified version of textformat/tw_stdout.c file living in ffmpeg source code under the fftools folder. We
 * manually update it each time we depend on a new ffmpeg version. Below you can see the list of changes applied
 * by us to develop the ffmpeg-kit library.
 *
 * beeper/ffmpeg-kit changes
 *
 * 12.2026
 * --------------------------------------------------------
 * - fftools_ prefix added to fftools headers
 * - stdout writes replaced with av_log(AV_LOG_STDERR)
 */

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#include "fftools_textformat_avtextwriters.h"
#include "fftools_cmdutils.h"
#include "libavutil/opt.h"

/* STDOUT Writer */

# define WRITER_NAME "stdoutwriter"

typedef struct StdOutWriterContext {
    const AVClass *class;
} StdOutWriterContext;

static const char *stdoutwriter_get_name(void *ctx)
{
    return WRITER_NAME;
}

static const AVClass stdoutwriter_class = {
    .class_name = WRITER_NAME,
    .item_name = stdoutwriter_get_name,
};

static inline void stdout_w8(AVTextWriterContext *wctx, int b)
{
    av_log(NULL, AV_LOG_STDERR, "%c", b);
}

static inline void stdout_put_str(AVTextWriterContext *wctx, const char *str)
{
    av_log(NULL, AV_LOG_STDERR, "%s", str);
}

static inline void stdout_vprintf(AVTextWriterContext *wctx, const char *fmt, va_list vl)
{
    av_vlog(NULL, AV_LOG_STDERR, fmt, vl);
}


static const AVTextWriter avtextwriter_stdout = {
    .name                 = WRITER_NAME,
    .priv_size            = sizeof(StdOutWriterContext),
    .priv_class           = &stdoutwriter_class,
    .writer_put_str       = stdout_put_str,
    .writer_vprintf       = stdout_vprintf,
    .writer_w8            = stdout_w8
};

int avtextwriter_create_stdout(AVTextWriterContext **pwctx)
{
    int ret;

    ret = avtextwriter_context_open(pwctx, &avtextwriter_stdout);

    return ret;
}
