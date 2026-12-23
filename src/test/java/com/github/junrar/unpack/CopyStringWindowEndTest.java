package com.github.junrar.unpack;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.junrar.unpack.decode.Compress;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * A match whose run reaches the end of the 4 MB window must wrap back to window index 0, the way
 * unrar's per-byte {@code CopyString}/{@code CopyString15} do. junrar replaces those loops with
 * {@code Arrays.fill}/{@code System.arraycopy} fast paths, which address the window linearly, so
 * each one holds only while the run ends inside the window.
 *
 * <p>Every assertion below compares the whole window against {@link #unrarCopyString}, the masked
 * loop upstream runs, so a fast path that wraps wrongly is as visible as one that runs off the end.
 */
class CopyStringWindowEndTest {

    /** Longest run {@code Unpack15}'s shortLZ/longLZ can hand to {@code oldCopyString}. */
    private static final int MAX_LENGTH_15 = 266;

    /** Longest run the RAR3 PPM escape can hand to {@code copyString} ({@code Length + 32}). */
    private static final int MAX_LENGTH_PPM = 287;

    private static Unpack15 newUnpack15() {
        return new Unpack15() {
            @Override
            protected void unpInitData(final boolean solid) {
                // oldCopyString needs only the window and the pointers set below.
            }
        };
    }

    @Test
    void givenRunPastWindowEnd_whenOldCopyStringRepeatsOneByte_thenWrapsLikeUnrar() {
        Unpack15 unpack = newUnpack15();
        int unpPtr = Compress.MAXWINSIZE - 4;
        unpack.window = seededWindow();
        unpack.firstWinDone = true;
        unpack.unpPtr = unpPtr;
        byte[] expected = unrarCopyString(unpack.window, unpPtr, 1, MAX_LENGTH_15);

        unpack.oldCopyString(1, MAX_LENGTH_15);

        assertThat(unpack.window).isEqualTo(expected);
        assertThat(unpack.unpPtr & Compress.MAXWINMASK)
                .isEqualTo((unpPtr + MAX_LENGTH_15) & Compress.MAXWINMASK);
    }

    @Test
    void givenRunPastWindowEnd_whenOldCopyStringCopiesBlock_thenWrapsLikeUnrar() {
        Unpack15 unpack = newUnpack15();
        int unpPtr = Compress.MAXWINSIZE - 4;
        unpack.window = seededWindow();
        unpack.firstWinDone = true;
        unpack.unpPtr = unpPtr;
        byte[] expected = unrarCopyString(unpack.window, unpPtr, 1000, MAX_LENGTH_15);

        unpack.oldCopyString(1000, MAX_LENGTH_15);

        assertThat(unpack.window).isEqualTo(expected);
        assertThat(unpack.unpPtr & Compress.MAXWINMASK)
                .isEqualTo((unpPtr + MAX_LENGTH_15) & Compress.MAXWINMASK);
    }

    @Test
    void givenPpmEscapeRunPastWindowEnd_whenCopyString_thenWrapsLikeUnrar() throws Exception {
        Unpack unpack = new Unpack(null);
        int unpPtr = Compress.MAXWINSIZE - 261;
        unpack.init(seededWindow());
        unpack.unpPtr = unpPtr;
        byte[] expected = unrarCopyString(unpack.window, unpPtr, 300, MAX_LENGTH_PPM);

        copyString(unpack, MAX_LENGTH_PPM, 300);

        assertThat(unpack.window).isEqualTo(expected);
        assertThat(unpack.unpPtr & Compress.MAXWINMASK)
                .isEqualTo((unpPtr + MAX_LENGTH_PPM) & Compress.MAXWINMASK);
    }

    @Test
    void givenRunInsideWindow_whenCopyString_thenOutputIsUnchanged() throws Exception {
        Unpack15 unpack15 = newUnpack15();
        unpack15.window = seededWindow();
        unpack15.firstWinDone = true;
        unpack15.unpPtr = 1000;
        byte[] expected15 = unrarCopyString(unpack15.window, 1000, 1, 10);

        unpack15.oldCopyString(1, 10);

        assertThat(unpack15.window).isEqualTo(expected15);
        assertThat(unpack15.unpPtr).isEqualTo(1010);

        Unpack unpack = new Unpack(null);
        unpack.init(seededWindow());
        unpack.unpPtr = 1000;
        byte[] expected = unrarCopyString(unpack.window, 1000, 4, 10);

        copyString(unpack, 10, 4);

        assertThat(unpack.window).isEqualTo(expected);
        assertThat(unpack.unpPtr).isEqualTo(1010);
    }

    /** unrar {@code CopyString}/{@code CopyString15}: masked, byte-sequential, overlap-safe. */
    private static byte[] unrarCopyString(
            final byte[] window, final int unpPtr, final int distance, int length) {
        byte[] copy = window.clone();
        int src = (unpPtr - distance) & Compress.MAXWINMASK;
        int dst = unpPtr;
        while (length-- > 0) {
            copy[dst] = copy[src];
            src = (src + 1) & Compress.MAXWINMASK;
            dst = (dst + 1) & Compress.MAXWINMASK;
        }
        return copy;
    }

    /** A window whose bytes differ enough that a wrong source offset shows up. */
    private static byte[] seededWindow() {
        byte[] window = new byte[Compress.MAXWINSIZE];
        for (int i = 0; i < window.length; i++) {
            window[i] = (byte) (i * 31 + 7);
        }
        return window;
    }

    /** {@code Unpack.copyString} is private; the RAR3 engine has no other seam onto it. */
    private static void copyString(final Unpack unpack, final int length, final int distance)
            throws Exception {
        Method method = Unpack.class.getDeclaredMethod("copyString", int.class, int.class);
        method.setAccessible(true);
        method.invoke(unpack, length, distance);
    }
}
