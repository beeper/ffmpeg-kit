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

import org.junit.Assert;
import org.junit.Test;

public class FileAllowlistTest {

    @Test
    public void ffmpegInputsAreReadOnlyAndOutputsWritable() {
        final FileAllowlist files = new FileAllowlist(new String[]{
                "-protocol_whitelist", "file,pipe", "-i", "/data/in.ogg", "-c:a", "aac", "-movflags", "+faststart", "file:/data/out.m4a"}, false);

        Assert.assertTrue(files.allows("/data/in.ogg", false));
        Assert.assertFalse(files.allows("/data/in.ogg", true));
        Assert.assertTrue(files.allows("/data/out.m4a", false));
        Assert.assertTrue(files.allows("/data/out.m4a", true));
        Assert.assertFalse(files.allows("/data/other", false));
        Assert.assertFalse(files.allows("file,pipe", false));
        Assert.assertFalse(files.allows("/data/../data/in.ogg", false));
    }

    @Test
    public void ffprobeArgumentsAreReadOnly() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-v", "error", "-show_format", "-of", "json", "/data/in.mp4"}, true);

        Assert.assertTrue(files.allows("/data/in.mp4", false));
        Assert.assertFalse(files.allows("/data/in.mp4", true));
    }

    @Test
    public void imageSequenceInputAllowsMatchingFiles() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-framerate", "30", "-i", "/data/frames/%05d.png", "/data/out.webp"}, false);

        Assert.assertTrue(files.allows("/data/frames/00001.png", false));
        Assert.assertTrue(files.allows("/data/frames/123456.png", false));
        Assert.assertFalse(files.allows("/data/frames/00001.png", true));
        Assert.assertFalse(files.allows("/data/frames/x.png", false));
        Assert.assertFalse(files.allows("/data/frames/1/2.png", false));
        Assert.assertFalse(files.allows("/data/other/00001.png", false));
        Assert.assertFalse(files.allows("/data/frames/00001.jpg", false));
    }

    @Test
    public void imageSequenceOutputAllowsMatchingFilesForWriting() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-i", "/data/in.mp4", "/data/out/frame_%05d.png"}, false);

        Assert.assertTrue(files.allows("/data/out/frame_00001.png", true));
        Assert.assertTrue(files.allows("/data/out/frame_00001.png", false));
        Assert.assertFalse(files.allows("/data/out/frame_x.png", true));
        Assert.assertFalse(files.allows("/data/out/other_00001.png", true));
        Assert.assertFalse(files.allows("/data/in_00001.mp4", false));
    }

    @Test
    public void onlySafIdsOfTheArgumentsAreAllowed() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-i", "saf:12.gif", "-f", "webp", "saf:13.webp"}, false);

        Assert.assertTrue(files.allowsSaf(12));
        Assert.assertTrue(files.allowsSaf(13));
        Assert.assertFalse(files.allowsSaf(14));
        Assert.assertFalse(files.allows("saf:12.gif", false));
    }

    @Test
    public void escapedPercentIsLiteral() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-i", "/data/100%%-%d.png", "/data/out.webp"}, false);

        Assert.assertTrue(files.allows("/data/100%-7.png", false));
        Assert.assertFalse(files.allows("/data/1007-7.png", false));
    }

    @Test
    public void patternCharactersInPathsAreLiteral() {
        final FileAllowlist files = new FileAllowlist(new String[]{"-i", "/data/a.b+(c)/%d.png", "/data/out.webp"}, false);

        Assert.assertTrue(files.allows("/data/a.b+(c)/1.png", false));
        Assert.assertFalse(files.allows("/data/aXb+(c)/1.png", false));
    }
}
