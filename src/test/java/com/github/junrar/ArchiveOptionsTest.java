package com.github.junrar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.github.junrar.io.SeekableReadOnlyByteChannel;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.volume.FileVolume;
import com.github.junrar.volume.Volume;
import com.github.junrar.volume.VolumeManager;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * P0.8 acceptance rows for the {@link ArchiveOptions} construction-time
 * configuration path (docs/porting/PARITY_PLAN.md P0.8).
 */
public class ArchiveOptionsTest {

    private static final String ENCRYPTED_FIXTURE = "password/rar4-encrypted-junrar.rar";

    @TempDir Path tempDir;

    @Test
    public void givenCharArrayPassword_whenOpeningEncryptedRar3Fixture_thenExtractsContent()
            throws Exception {
        char[] password = "junrar".toCharArray();
        ArchiveOptions options = ArchiveOptions.builder().password(password).build();
        try (InputStream is = getClass().getResourceAsStream(ENCRYPTED_FIXTURE);
                Archive archive = new Archive(is, options)) {
            assertThat(archive.isEncrypted()).isTrue();
            List<FileHeader> fileHeaders = archive.getFileHeaders();
            assertThat(fileHeaders).hasSize(1);
            FileHeader fileHeader = fileHeaders.get(0);
            assertThat(fileHeader.getFileName()).isEqualTo("file1.txt");

            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.toString()).isEqualTo("file1\n");
            }
        }
    }

    @Test
    public void givenArchiveWithPassword_whenClosed_thenInternalPasswordCopyIsWiped()
            throws Exception {
        char[] password = "junrar".toCharArray();
        ArchiveOptions options = ArchiveOptions.builder().password(password).build();
        char[] internalCopy;
        try (InputStream is = getClass().getResourceAsStream(ENCRYPTED_FIXTURE);
                Archive archive = new Archive(is, options)) {
            internalCopy = archive.getPasswordChars();
            // Before-state: the live internal copy still holds the real password.
            assertThat(internalCopy).isEqualTo(password);
        }
        // After try-with-resources closes the archive: the SAME array reference is zeroed in place.
        assertThat(internalCopy).containsOnly('\0');
    }

    /** {@code -hp}: header decryption fills the cache at open, before any entry is extracted. */
    @Test
    public void givenRar5HeaderEncryptedArchive_whenClosed_thenCachedKeyMaterialIsWiped()
            throws Exception {
        ArchiveOptions options = ArchiveOptions.builder().password("junrar".toCharArray()).build();
        Object[] slots;
        try (InputStream is = getClass().getResourceAsStream("password/rar5-encrypted-junrar.rar");
                Archive archive = new Archive(is, options)) {
            slots = rar5CacheSlots(archive);
            // Before-state, pinned on the header path alone: nothing has been extracted yet.
            assertThat(slots[0]).isNotNull();

            FileHeader fileHeader = archive.getFileHeaders().get(0);
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.toString()).isEqualTo("file1\n");
            }
        }
        // The derivations this archive cached are gone; the keys a caller took a copy of are its
        // own business (see the HASHMAC row for the one copy the archive keeps).
        assertThat(slots).containsOnlyNulls();
    }

    /**
     * {@code -p}: headers are plaintext, so only the file entry can reach the cache. Pins the
     * {@code ComprDataIO} path that the {@code -hp} row above cannot discriminate.
     */
    @Test
    public void givenRar5DataEncryptedArchive_whenClosed_thenEntryKeyMaterialIsWiped()
            throws Exception {
        ArchiveOptions options = ArchiveOptions.builder().password("junrar".toCharArray()).build();
        Object[] slots;
        try (InputStream is = getClass().getResourceAsStream("password/rar5-password-junrar.rar");
                Archive archive = new Archive(is, options)) {
            assertThat(archive.isEncrypted()).isFalse();
            slots = rar5CacheSlots(archive);
            assertThat(slots).containsOnlyNulls();

            FileHeader fileHeader = archive.getFileHeaders().get(0);
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.toString()).isEqualTo("file1\n");
            }
            // Before-state: the file entry, and nothing else, filled the cache.
            assertThat(slots[0]).isNotNull();
        }
        assertThat(slots).containsOnlyNulls();
    }

    /**
     * A HASHMAC entry ({@code -htb -p}) leaves {@code ComprDataIO} holding the KDF hash key in an
     * array of its own, which no cache wipe can reach, plus the entry decipherer.
     */
    @Test
    public void givenRar5HashMacArchive_whenClosed_thenEntryDecryptionStateIsCleared()
            throws Exception {
        ArchiveOptions options = ArchiveOptions.builder().password("junrar".toCharArray()).build();
        byte[] hashKey;
        Object rawDataIo;
        try (InputStream is = getClass().getResourceAsStream("blake2/rar5-htb-mac.rar");
                Archive archive = new Archive(is, options)) {
            FileHeader fileHeader = archive.getFileHeaders().get(0);
            assertThat(fileHeader.isUseHashKey()).isTrue();
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.size()).isEqualTo(2000);
            }
            Object dataIo = read(archive, Archive.class, "dataIO");
            hashKey = (byte[]) read(dataIo, dataIo.getClass(), "unpHashMacKey");
            rawDataIo = read(dataIo, dataIo.getClass(), "underlyingDataIo");
            // Before-state: the live key the HASHMAC comparison used.
            assertThat(hashKey).hasSize(32).isNotEqualTo(new byte[32]);
            assertThat(read(rawDataIo, rawDataIo.getClass(), "cipher")).isNotNull();
        }
        // The SAME array is zeroed in place, and the decipherer is dropped with it.
        assertThat(hashKey).containsOnly((byte) 0);
        assertThat(read(rawDataIo, rawDataIo.getClass(), "cipher")).isNull();
    }

    /**
     * A channel that fails to close still propagates its {@link IOException}, but it must not be
     * the reason the password and the derived keys survive: the wipe runs in a {@code finally}.
     * The constructor's own failure cleanup goes through the same {@code close()}.
     */
    @Test
    public void givenFailingChannelClose_whenClosed_thenExceptionPropagatesAndKeysAreStillWiped()
            throws Exception {
        File fixture = tempDir.resolve("rar5-encrypted-junrar.rar").toFile();
        try (InputStream is =
                getClass().getResourceAsStream("password/rar5-encrypted-junrar.rar")) {
            Files.copy(is, fixture.toPath());
        }
        char[] password = "junrar".toCharArray();
        ArchiveOptions options = ArchiveOptions.builder().password(password).build();
        Archive archive = new Archive(new FailingCloseVolumeManager(fixture), options);
        char[] internalCopy = archive.getPasswordChars();
        Object[] slots = rar5CacheSlots(archive);
        assertThat(internalCopy).isEqualTo(password);
        assertThat(slots[0]).isNotNull();

        Throwable thrown = catchThrowable(archive::close);

        assertThat(thrown).isInstanceOf(IOException.class).hasMessage("synthetic close failure");
        assertThat(internalCopy).containsOnly('\0');
        assertThat(slots).containsOnlyNulls();
    }

    @Test
    public void givenBuilderPasswordArray_whenCallerMutatesAfterBuild_thenExtractionStillWorks()
            throws Exception {
        char[] password = "junrar".toCharArray();
        ArchiveOptions options = ArchiveOptions.builder().password(password).build();
        // Mutate the caller's array after build(): the builder must already hold its own copy.
        Arrays.fill(password, 'X');

        try (InputStream is = getClass().getResourceAsStream(ENCRYPTED_FIXTURE);
                Archive archive = new Archive(is, options)) {
            List<FileHeader> fileHeaders = archive.getFileHeaders();
            FileHeader fileHeader = fileHeaders.get(0);
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.toString()).isEqualTo("file1\n");
            }
        }
    }

    @Test
    public void
            givenBuilderPasswordArray_whenCallerMutatesBetweenPasswordAndBuild_thenExtractionStillWorks()
                    throws Exception {
        char[] password = "junrar".toCharArray();
        ArchiveOptions.Builder builder = ArchiveOptions.builder().password(password);
        // Mutate the caller's array between Builder.password(char[]) and build(): only the
        // Builder's OWN defensive copy (taken at password(char[]) time) can protect against
        // this. The existing mutate-after-build() test cannot discriminate this layer, because
        // by then the Builder is no longer consulted.
        Arrays.fill(password, 'X');
        ArchiveOptions options = builder.build();

        try (InputStream is = getClass().getResourceAsStream(ENCRYPTED_FIXTURE);
                Archive archive = new Archive(is, options)) {
            List<FileHeader> fileHeaders = archive.getFileHeaders();
            FileHeader fileHeader = fileHeaders.get(0);
            try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                archive.extractFile(fileHeader, baos);
                assertThat(baos.toString()).isEqualTo("file1\n");
            }
        }
    }

    @Test
    public void givenMaxDictionarySizeNotPositive_whenBuild_thenThrowsIllegalArgumentException() {
        ArchiveOptions.Builder builder = ArchiveOptions.builder().maxDictionarySize(0);

        assertThat(catchThrowable(builder::build)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    public void givenNoOptionsConfigured_whenBuild_thenDefaultMaxDictionarySizeIsFourGiB() {
        ArchiveOptions options = ArchiveOptions.builder().build();

        assertThat(options.getMaxDictionarySize()).isEqualTo(4L * 1024 * 1024 * 1024);
        assertThat(options.getMaxDictionarySize())
                .isEqualTo(ArchiveOptions.DEFAULT_MAX_DICTIONARY_SIZE);
    }

    @Test
    public void givenJunrarExtractWithOptions_whenPasswordProtectedArchive_thenExtractsContent()
            throws Exception {
        File tempFolder = TestCommons.createTempDir();
        try {
            ArchiveOptions options =
                    ArchiveOptions.builder().password("junrar".toCharArray()).build();
            try (InputStream rarStream = getClass().getResourceAsStream(ENCRYPTED_FIXTURE)) {
                Junrar.extract(rarStream, tempFolder, options);
            }

            File unpackFile = new File(tempFolder, "file1.txt");
            assertThat(unpackFile).exists();
            assertThat(unpackFile.length()).isEqualTo(6);
        } finally {
            FileUtils.deleteDirectory(tempFolder);
        }
    }

    private static Object[] rar5CacheSlots(Archive archive) throws Exception {
        Object cache = read(archive, Archive.class, "rar5KdfCache");
        return (Object[]) read(cache, cache.getClass(), "cache");
    }

    private static Object read(Object target, Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    /** Hands out the real file channel, wrapped so that closing it fails. */
    private static final class FailingCloseVolumeManager implements VolumeManager {
        private final File file;

        FailingCloseVolumeManager(File file) {
            this.file = file;
        }

        @Override
        public Volume nextVolume(Archive archive, Volume last) {
            final FileVolume delegate = new FileVolume(archive, this.file);
            return new Volume() {
                @Override
                public SeekableReadOnlyByteChannel getChannel() throws IOException {
                    return new FailingCloseChannel(delegate.getChannel());
                }

                @Override
                public long getLength() {
                    return delegate.getLength();
                }

                @Override
                public Archive getArchive() {
                    return delegate.getArchive();
                }
            };
        }
    }

    private static final class FailingCloseChannel implements SeekableReadOnlyByteChannel {
        private final SeekableReadOnlyByteChannel delegate;

        FailingCloseChannel(SeekableReadOnlyByteChannel delegate) {
            this.delegate = delegate;
        }

        @Override
        public long getPosition() throws IOException {
            return delegate.getPosition();
        }

        @Override
        public void setPosition(long pos) throws IOException {
            delegate.setPosition(pos);
        }

        @Override
        public int read() throws IOException {
            return delegate.read();
        }

        @Override
        public int read(byte[] buffer, int off, int count) throws IOException {
            return delegate.read(buffer, off, count);
        }

        @Override
        public int readFully(byte[] buffer, int count) throws IOException {
            return delegate.readFully(buffer, count);
        }

        @Override
        public void close() throws IOException {
            // Release the real handle first: the failure under test is the throw, not a leak.
            delegate.close();
            throw new IOException("synthetic close failure");
        }
    }
}
