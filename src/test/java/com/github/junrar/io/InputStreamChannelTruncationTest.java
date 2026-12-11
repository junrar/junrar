package com.github.junrar.io;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.junrar.Archive;
import com.github.junrar.exception.CorruptHeaderException;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A source that ends inside a block leaves {@link RandomAccessInputStream}'s last cache block
 * partly filled. Reads used to hand out the whole block and report its length, so the zeroed
 * tail of a freshly allocated block reached the parser as if it had been on the wire and the
 * truncation guards {@code Archive} gets for free from {@code RandomAccessFile.readFully} never
 * fired on the {@code InputStream} path.
 */
class InputStreamChannelTruncationTest {

    private static final String FIXTURE = "/com/github/junrar/rar5.rar";

    /** The 130-byte fixture cut here ends inside the second member's RAR5 header. */
    private static final int TRUNCATED_LENGTH = 60;

    private static final byte FILLER = (byte) 0x7e;

    @TempDir Path tempDir;

    @Test
    void readReportsOnlyTheBytesTheSourceActuallyHeld() throws Exception {
        byte[] source = new byte[100];
        Arrays.fill(source, (byte) 'A');
        RandomAccessInputStream stream =
                new RandomAccessInputStream(new ByteArrayInputStream(source));
        byte[] buffer = new byte[512];
        Arrays.fill(buffer, FILLER);

        int read = stream.read(buffer, 0, buffer.length);

        assertThat(read).isEqualTo(source.length);
        assertThat(buffer[source.length]).isEqualTo(FILLER);
    }

    @Test
    void readFullyReportsTheShortCountOnATruncatedSource() throws Exception {
        byte[] source = new byte[100];
        SeekableReadOnlyByteChannel channel =
                new SeekableReadOnlyInputStream(new ByteArrayInputStream(source));

        assertThat(channel.readFully(new byte[512], 512)).isEqualTo(source.length);

        channel.close();
    }

    @Test
    void aTruncatedArchiveIsRefusedThroughAStreamAsItIsThroughAFile() throws Exception {
        byte[] truncated = Arrays.copyOf(fixture(), TRUNCATED_LENGTH);
        Path file = tempDir.resolve("truncated.rar");
        Files.write(file, truncated);

        assertThatThrownBy(() -> new Archive(file.toFile()).close())
                .isInstanceOf(CorruptHeaderException.class);
        assertThatThrownBy(() -> new Archive(new ByteArrayInputStream(truncated)).close())
                .isInstanceOf(CorruptHeaderException.class);
    }

    private byte[] fixture() throws Exception {
        try (InputStream in = getClass().getResourceAsStream(FIXTURE)) {
            return IOUtils.toByteArray(in);
        }
    }
}
