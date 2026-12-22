/*
 * CHANGED FILE. This is a modified copy of Header.java from JLayer (https://github.com/umjammer/jlayer,
 * commit 0e499b3), moved from javazoom.jl.decoder to dev.loopmenu.music.mp3 on 2026-12-21 for the
 * Loop Menu Studio mod. Changes: reduced to an immutable Layer III frame header;
 * the search for frames, the VBR tags and the other layers are handled elsewhere or removed.
 * It stays under the GNU Lesser General Public License, see LICENSE-JLayer.txt.
 */
/*
 * 11/19/04 : 1.0 moved to LGPL.
 *            VBRI header support added, E.B javalayer@javazoom.net
 *
 * 12/04/03 : VBR (XING) header support added, E.B javalayer@javazoom.net
 *
 * 02/13/99 : Java Conversion by JavaZOOM , E.B javalayer@javazoom.net
 *
 * Declarations for MPEG header class
 * A few layer III, MPEG-2 LSF, and seeking modifications made by Jeff Tsay.
 * Last modified : 04/19/97
 *
 *  @(#) header.h 1.7, last edit: 6/15/94 16:55:33
 *  @(#) Copyright (C) 1993, 1994 Tobias Bading (bading@cs.tu-berlin.de)
 *  @(#) Berlin University of Technology
 *-----------------------------------------------------------------------
 *   This program is free software; you can redistribute it and/or modify
 *   it under the terms of the GNU Library General Public License as published
 *   by the Free Software Foundation; either version 2 of the License, or
 *   (at your option) any later version.
 *
 *   This program is distributed in the hope that it will be useful,
 *   but WITHOUT ANY WARRANTY; without even the implied warranty of
 *   MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *   GNU Library General Public License for more details.
 *
 *   You should have received a copy of the GNU Library General Public
 *   License along with this program; if not, write to the Free Software
 *   Foundation, Inc., 675 Mass Ave, Cambridge, MA 02139, USA.
 *----------------------------------------------------------------------
 */

package dev.loopmenu.music.mp3;

/**
 * An MPEG audio Layer III frame header.
 */
public final class Header {

    public static final int MPEG2_LSF = 0;
    public static final int MPEG1 = 1;
    public static final int MPEG25_LSF = 2; // SZD

    public static final int STEREO = 0;
    public static final int JOINT_STEREO = 1;
    public static final int DUAL_CHANNEL = 2;
    public static final int SINGLE_CHANNEL = 3;

    /** The decoder's own latency in samples: 528 of MDCT and synthesis, plus one. */
    public static final int DECODER_DELAY = 529;

    /**
     * Sample frequencies table [version][frequency_index].
     * Made static final for better performance.
     */
    public static final int[][] frequencies = {
            {22050, 24000, 16000, 1},
            {44100, 48000, 32000, 1},
            {11025, 12000, 8000, 1} // SZD: MPEG25
    };

    /**
     * Bitrates table [version][layer][bitrate_index].
     * Made static final for better performance.
     */
    public static final int[][][] bitrates = {{
            // MPEG2 LSF
            {0, 32000, 48000, 56000, 64000, 80000, 96000,
                    112000, 128000, 144000, 160000, 176000, 192000, 224000, 256000, 0},
            {0, 8000, 16000, 24000, 32000, 40000, 48000,
                    56000, 64000, 80000, 96000, 112000, 128000, 144000, 160000, 0},
            {0, 8000, 16000, 24000, 32000, 40000, 48000,
                    56000, 64000, 80000, 96000, 112000, 128000, 144000, 160000, 0}
    }, {
            // MPEG1
            {0, 32000, 64000, 96000, 128000, 160000, 192000,
                    224000, 256000, 288000, 320000, 352000, 384000, 416000, 448000, 0},
            {0, 32000, 48000, 56000, 64000, 80000, 96000,
                    112000, 128000, 160000, 192000, 224000, 256000, 320000, 384000, 0},
            {0, 32000, 40000, 48000, 56000, 64000, 80000,
                    96000, 112000, 128000, 160000, 192000, 224000, 256000, 320000, 0}
    }, {
            // MPEG2.5 LSF
            {0, 32000, 48000, 56000, 64000, 80000, 96000,
                    112000, 128000, 144000, 160000, 176000, 192000, 224000, 256000, 0},
            {0, 8000, 16000, 24000, 32000, 40000, 48000,
                    56000, 64000, 80000, 96000, 112000, 128000, 144000, 160000, 0},
            {0, 8000, 16000, 24000, 32000, 40000, 48000,
                    56000, 64000, 80000, 96000, 112000, 128000, 144000, 160000, 0}},
    };

    private final int bits;
    private final int hVersion;
    private final int framesize;

    private Header(int bits, int version, int framesize) {
        this.bits = bits;
        this.hVersion = version;
        this.framesize = framesize;
    }

    /** Whether these 32 bits are a usable Layer III header. */
    public static boolean valid(int h) {
        return (h & 0xFFE00000) == 0xFFE00000
                && ((h >>> 19) & 3) != 1       // reserved version
                && ((h >>> 17) & 3) == 1       // Layer III
                && ((h >>> 12) & 15) != 0      // free format
                && ((h >>> 12) & 15) != 15
                && ((h >>> 10) & 3) != 3
                && (h & 3) != 2;               // reserved emphasis
    }

    /** Whether two valid headers have the same version and sample rate. */
    public static boolean sameStream(int a, int b) {
        return ((a ^ b) & 0x00180C00) == 0;
    }

    /** Size of the whole frame in bytes, with the header. */
    public static int size(int h) {
        int version = version(h);
        int size = 144 * bitrates[version][2][(h >>> 12) & 15] / frequencies[version][(h >>> 10) & 3];
        if (version != MPEG1) {
            size >>= 1; // Half framesize for MPEG2 LSF
        }
        return size + ((h >>> 9) & 1);
    }

    private static int version(int h) {
        return ((h >>> 20) & 1) == 0 ? MPEG25_LSF : (h >>> 19) & 1;
    }

    /** The header must be valid. */
    public static Header of(int h) {
        return new Header(h, version(h), size(h));
    }

    public int bits() {
        return bits;
    }

    /** Size of the whole frame in bytes, with the header. */
    public int size() {
        return framesize;
    }

    public int version() {
        return hVersion;
    }

    public int sampleFrequency() {
        return (bits >>> 10) & 3;
    }

    /** Samples per second. */
    public int frequency() {
        return frequencies[hVersion][sampleFrequency()];
    }

    /** Samples per channel in a frame. */
    public int samples() {
        return hVersion == MPEG1 ? 1152 : 576;
    }

    public int bitrate() {
        return bitrates[hVersion][2][(bits >>> 12) & 15];
    }

    public int mode() {
        return (bits >>> 6) & 3;
    }

    public int modeExtension() {
        return (bits >>> 4) & 3;
    }

    /** Whether 2 CRC bytes follow the header. */
    public boolean checksums() {
        return ((bits >>> 16) & 1) == 0;
    }

    /** Bytes of side info. */
    public int sideInfo() {
        if (hVersion == MPEG1) {
            return mode() == SINGLE_CHANNEL ? 17 : 32;
        }
        return mode() == SINGLE_CHANNEL ? 9 : 17;
    }

    /** Bytes of main data. */
    public int slots() {
        return framesize - 4 - (checksums() ? 2 : 0) - sideInfo();
    }
}
