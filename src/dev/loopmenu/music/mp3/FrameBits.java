/*
 * Written for the Loop Menu Studio mod in place of JLayer's Bitstream; not part of JLayer.
 * Under the GNU Lesser General Public License version 2.1 like the files around it.
 */
package dev.loopmenu.music.mp3;

/** Reads single bits from a byte array. */
final class FrameBits {
    private byte[] data;
    private int bit;

    void set(byte[] data, int at) {
        this.data = data;
        bit = at * 8;
    }

    /** At most 16 bits. */
    int getBits(int n) {
        int value = 0;
        for (; n > 0; n--, bit++) {
            value = value << 1 | (data[bit >> 3] >> (7 - (bit & 7))) & 1;
        }
        return value;
    }
}
