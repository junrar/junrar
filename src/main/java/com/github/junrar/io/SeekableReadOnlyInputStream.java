package com.github.junrar.io;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * InputStream based implementation of the <code>SeekableReadOnlyByteChannel</code> interface.
 * <p>
 * http://rsbweb.nih.gov/ij/
 *
 * @author martinr
 */
public class SeekableReadOnlyInputStream implements SeekableReadOnlyByteChannel {
    private final RandomAccessInputStream is;

    /**
     * Create new instance.
     *
     * @param is The input stream to wrap.
     */
    public SeekableReadOnlyInputStream(final InputStream is) {
        this.is = new RandomAccessInputStream(new BufferedInputStream(is));
    }

    @Override
    public long getPosition() throws IOException {
        return is.getLongFilePointer();
    }

    @Override
    public void setPosition(long pos) throws IOException {
        is.seek(pos);
    }

    @Override
    public int read() throws IOException {
        return is.read();
    }

    @Override
    public int read(byte[] buffer, int off, int count) throws IOException {
        return is.read(buffer, off, count);
    }

    @Override
    public int readFully(byte[] buffer, int count) throws IOException {
        // Fill here rather than through RandomAccessInputStream.readFully, whose void return
        // cannot carry the short count this interface promises on a truncated source.
        int filled = 0;
        while (filled < count) {
            final int read = is.read(buffer, filled, count - filled);
            if (read < 0) {
                break;
            }
            filled += read;
        }
        return filled;
    }

    @Override
    public void close() throws IOException {
        is.close();
    }
}
