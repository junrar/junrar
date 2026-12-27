package com.github.junrar.unpack;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.junrar.exception.RarException;
import com.github.junrar.unpack.decode.Compress;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * Pins the "repeat previous" guard the RAR2.0 and RAR2.9/3.x table readers share with
 * {@link Unpack5#readTables()} (unrar {@code unpack20.cpp}/{@code unpack30.cpp}
 * {@code ReadTables}: <em>we cannot have "repeat previous" code at the first position</em>).
 * Without it the first repeat code of a block reads {@code Table[-1]}.
 *
 * <p>Both streams are built as raw bit fields rather than shipped as archives, because the
 * bit-length table that gives the repeat symbol its code is what has to be crafted, and a
 * state-level drive keeps that boundary readable.
 */
class ReadTablesRepeatPreviousTest {

    /** Bit-length alphabet symbol 16: "repeat the previous table entry N times". */
    private static final int REPEAT_PREVIOUS = 16;

    @Test
    void givenRepeatPreviousAsFirstCode_whenReadingRar3Tables_thenRefusesTheBlock()
            throws Exception {
        Unpack unpack = primed(rar3Stream(repeatPreviousFirst()));

        assertThat(readTables(unpack)).isFalse();
    }

    @Test
    void givenRepeatPreviousAsFirstCode_whenReadingRar20Tables_thenRefusesTheBlock()
            throws Exception {
        Unpack unpack = primed(rar20Stream(repeatPreviousFirst()));

        assertThat(unpack.ReadTables20()).isFalse();
    }

    @Test
    void givenRepeatPreviousAfterALiteral_whenReadingRar3Tables_thenReadsTheBlock()
            throws Exception {
        Unpack unpack = primed(rar3Stream(literalThenRepeatPrevious()));

        assertThat(readTables(unpack)).isTrue();
    }

    @Test
    void givenRepeatPreviousAfterALiteral_whenReadingRar20Tables_thenReadsTheBlock()
            throws Exception {
        Unpack unpack = primed(rar20Stream(literalThenRepeatPrevious()));

        assertThat(unpack.ReadTables20()).isTrue();
    }

    /** Only symbol 16 is coded, on one bit, so the first decoded code is "repeat previous". */
    private static BitWriter repeatPreviousFirst() {
        BitWriter out = new BitWriter();
        out.codeLengths(1, 0);
        out.write(0, 1); // symbol 16
        out.write(0, 3); // repeat count field
        return out;
    }

    /**
     * Symbol 0 on one bit and symbol 16 on two, so a literal entry lands first and the repeat
     * code that follows has a previous entry to copy. The rest of the table decodes as symbol 0
     * from the zero tail.
     */
    private static BitWriter literalThenRepeatPrevious() {
        BitWriter out = new BitWriter();
        out.codeLengths(2, 1);
        out.write(0, 1); // symbol 0: one table entry
        out.write(0b10, 2); // symbol 16
        out.write(0, 3); // repeat count field
        return out;
    }

    private static byte[] rar3Stream(BitWriter codes) {
        BitWriter out = new BitWriter();
        out.write(0, 2); // LZ block, previous bit-length table cleared
        out.bitLengths(Compress.BC, codes);
        out.append(codes);
        return out.bytes();
    }

    private static byte[] rar20Stream(BitWriter codes) {
        BitWriter out = new BitWriter();
        out.write(0, 2); // non-audio block, previous bit-length table cleared
        out.bitLengths(Compress.BC20, codes);
        out.append(codes);
        return out.bytes();
    }

    private static Unpack primed(byte[] stream) {
        Unpack unpack = new Unpack(null);
        unpack.InitBitInput();
        System.arraycopy(stream, 0, unpack.getInBuf(), 0, stream.length);
        unpack.readTop = unpack.getInBuf().length;
        return unpack;
    }

    private static boolean readTables(Unpack unpack)
            throws ReflectiveOperationException, IOException, RarException {
        Method readTables = Unpack.class.getDeclaredMethod("readTables");
        readTables.setAccessible(true);
        try {
            return (boolean) readTables.invoke(unpack);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof IOException) {
                throw (IOException) cause;
            }
            if (cause instanceof RarException) {
                throw (RarException) cause;
            }
            throw e;
        }
    }

    /** Big-endian bit writer, matching the order {@code BitInput.getbits} reads. */
    private static final class BitWriter {
        private final byte[] out = new byte[128];
        private int bitPos;
        private int repeatLength;
        private int literalLength;

        void write(int value, int bits) {
            for (int i = bits - 1; i >= 0; i--) {
                if (((value >>> i) & 1) != 0) {
                    out[bitPos >>> 3] |= (byte) (0x80 >>> (bitPos & 7));
                }
                bitPos++;
            }
        }

        /** Code lengths this writer's symbols are given in the bit-length table. */
        void codeLengths(int repeat, int literal) {
            this.repeatLength = repeat;
            this.literalLength = literal;
        }

        /** The {@code size} 4-bit code lengths of the bit-length table itself. */
        void bitLengths(int size, BitWriter codes) {
            for (int i = 0; i < size; i++) {
                write(
                        i == REPEAT_PREVIOUS
                                ? codes.repeatLength
                                : i == 0 ? codes.literalLength : 0,
                        4);
            }
        }

        void append(BitWriter other) {
            for (int i = 0; i < other.bitPos; i++) {
                write((other.out[i >>> 3] >>> (7 - (i & 7))) & 1, 1);
            }
        }

        byte[] bytes() {
            return out;
        }
    }
}
