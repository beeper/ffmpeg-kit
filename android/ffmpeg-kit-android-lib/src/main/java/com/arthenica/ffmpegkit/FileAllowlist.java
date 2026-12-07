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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * <p>The files that the worker of an execution may open through the calling process, taken from
 * the execution's arguments. A worker that runs exploited code can ask for any path, so only these
 * are opened:
 *
 * <ul>
 *     <li>FFmpeg <code>-i</code> values and all FFprobe arguments: read-only.</li>
 *     <li>All other FFmpeg arguments: read and write.</li>
 * </ul>
 *
 * An image sequence pattern such as <code>%05d.png</code> also allows the files that match it,
 * with the same access.
 *
 * Only absolute paths are allowed, with or without the <code>file:</code> prefix. SAF urls are
 * allowed by their id, so a worker can't open the SAF urls of other executions.
 */
final class FileAllowlist {

    private static final Pattern FRAME_NUMBER = Pattern.compile("%(%|\\d*d)");
    private static final Pattern SAF_URL = Pattern.compile("saf:(\\d+)(\\..*)?");

    private final Set<String> readable = new HashSet<>();
    private final Set<String> writable = new HashSet<>();
    private final List<Pattern> readableSequences = new ArrayList<>();
    private final List<Pattern> writableSequences = new ArrayList<>();
    private final Set<Integer> safIds = new HashSet<>();

    FileAllowlist(final String[] arguments, final boolean ffprobe) {
        for (int i = 0; i < arguments.length; i++) {
            final Matcher saf = SAF_URL.matcher(arguments[i]);
            if (saf.matches()) {
                try {
                    safIds.add(Integer.parseInt(saf.group(1)));
                } catch (final NumberFormatException ignored) {
                }
                continue;
            }
            final String path = arguments[i].startsWith("file:") ? arguments[i].substring("file:".length()) : arguments[i];
            if (!path.startsWith("/")) {
                continue;
            }
            final boolean input = ffprobe || (i > 0 && "-i".equals(arguments[i - 1]));
            (input ? readable : writable).add(path);
            final Pattern sequence = sequence(path);
            if (sequence != null) {
                (input ? readableSequences : writableSequences).add(sequence);
            }
        }
    }

    boolean allows(final String path, final boolean write) {
        if (writable.contains(path) || matches(writableSequences, path)) {
            return true;
        }
        return !write && (readable.contains(path) || matches(readableSequences, path));
    }

    boolean allowsSaf(final int safId) {
        return safIds.contains(safId);
    }

    private static boolean matches(final List<Pattern> sequences, final String path) {
        for (final Pattern sequence : sequences) {
            if (sequence.matcher(path).matches()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the pattern that the file names of an image sequence match, like FFmpeg's
     * av_get_frame_filename() expands them, or null if <code>path</code> has no frame number.
     */
    private static Pattern sequence(final String path) {
        final Matcher matcher = FRAME_NUMBER.matcher(path);
        final StringBuilder regex = new StringBuilder();
        int literalStart = 0;
        boolean frameNumber = false;
        while (matcher.find()) {
            regex.append(Pattern.quote(path.substring(literalStart, matcher.start())));
            if (matcher.group(1).equals("%")) {
                regex.append(Pattern.quote("%"));
            } else {
                regex.append("\\d+");
                frameNumber = true;
            }
            literalStart = matcher.end();
        }
        regex.append(Pattern.quote(path.substring(literalStart)));
        return frameNumber ? Pattern.compile(regex.toString()) : null;
    }
}
