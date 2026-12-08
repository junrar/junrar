package com.github.junrar.crypt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.github.junrar.Archive;
import com.github.junrar.ArchiveOptions;
import com.github.junrar.io.SeekableReadOnlyByteChannel;
import com.github.junrar.rarfile.FileHeader;
import com.github.junrar.volume.InputStreamVolume;
import com.github.junrar.volume.Volume;
import com.github.junrar.volume.VolumeManager;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Pins the secret hygiene of {@link Rar5Crypt.Kdf5Cache}, the RAR5 counterpart of {@link
 * Rijndael.Kdf3Cache} ({@code Kdf3CacheEvictionTest}): the cache is owned by the archive that
 * derived the keys, an entry dropped by round-robin eviction is zeroed on the way out, a wiped
 * cache stays wiped, and {@link com.github.junrar.Archive#close()} leaves no password, AES key or
 * HMAC hash key behind -- including when the volume channel fails to close.
 *
 * <p>unrar gets the eviction half for free -- {@code KDF5Cache[4]} ({@code crypt.hpp:88}) is an
 * array of fixed-size structs, so the store in {@code CryptData::SetKey50} ({@code crypt5.cpp})
 * overwrites the evicted secrets in place. Replacing a Java object does not, and since every
 * encrypted RAR5 entry carries its own salt, an archive with more than four of them evicts
 * continuously.
 *
 * <p>Cached entries are unreachable from the public API by construction -- that is the whole point
 * -- so the zeroing rows reflect into the cache, using the idiom of {@code
 * PpmHeapDumpTest#privateField}. No production visibility is widened for the test.
 */
class Kdf5CacheEvictionTest {

    private static final String HEADER_ENCRYPTED_FIXTURE = "password/rar5-encrypted-junrar.rar";

    /** Encrypted entry that stores a HASHMAC checksum, so the entry keeps a KDF hash key. */
    private static final String HASH_MAC_FIXTURE = "blake2/rar5-htb-mac.rar";

    private static final String PASSWORD = "junrar";

    /** Small on purpose: a cache miss is {@code 1 << LG2_COUNT} HMAC-SHA256 iterations. */
    private static final int LG2_COUNT = 5;

    private static final int SLOTS = 4;

    private static final String CHANNEL_CLOSE_FAILURE = "synthetic channel close failure";

    @Test
    void givenFourCachedEntries_whenFifthDerivationEvictsOldest_thenEvictedSecretsAreZeroed()
            throws Exception {
        Rar5Crypt.Kdf5Cache cache = new Rar5Crypt.Kdf5Cache();
        for (int i = 0; i < SLOTS; i++) {
            cache.deriveKey(pwd(), salt(i), LG2_COUNT);
        }

        Object[] slots = slots(cache);
        Object victim = slots[0];

        // Before-state, which also proves we captured the entry the next miss will evict -- without
        // it the zero assertions below could pass vacuously against an already-empty slot.
        assertThat(victim).isNotNull();
        assertThat(field(victim, "pwd")).isEqualTo(pwd());
        assertThat(field(victim, "salt")).isEqualTo(salt(0));
        assertThat(kdfField(victim, "aesKey")).hasSize(32).isNotEqualTo(new byte[32]);

        cache.deriveKey(pwd(), salt(SLOTS), LG2_COUNT);

        assertThat(slots[0]).isNotSameAs(victim);
        assertWiped(victim);
    }

    /**
     * The precondition that makes zeroing at eviction legal: both the miss that fills a slot and
     * the hit that reuses it hand out a copy, so key material returned earlier cannot be damaged
     * when its entry is later evicted. The same tuple is derived twice on purpose -- with only the
     * miss result checked, a hit that returned the entry's own arrays would pass. No reflection:
     * this one is observable through the public surface.
     */
    @Test
    void givenKdfReturnedBeforeEviction_whenItsEntryIsEvicted_thenItsKeyMaterialSurvives()
            throws Exception {
        Rar5Crypt.Kdf5Cache cache = new Rar5Crypt.Kdf5Cache();
        Rar5Crypt.Kdf fromMiss = cache.deriveKey(pwd(), salt(0), LG2_COUNT);
        Rar5Crypt.Kdf fromHit = cache.deriveKey(pwd(), salt(0), LG2_COUNT);
        assertThat(fromHit).isNotSameAs(fromMiss);
        assertThat(fromHit.aesKey).isNotSameAs(fromMiss.aesKey);

        for (int i = 1; i <= SLOTS; i++) {
            cache.deriveKey(pwd(), salt(i), LG2_COUNT);
        }

        Rar5Crypt.Kdf uncached = Rar5Crypt.deriveKey(pwd(), salt(0), LG2_COUNT);
        for (Rar5Crypt.Kdf survivor : new Rar5Crypt.Kdf[] {fromMiss, fromHit}) {
            assertThat(survivor.aesKey).isEqualTo(uncached.aesKey);
            assertThat(survivor.hashKey).isEqualTo(uncached.hashKey);
            assertThat(survivor.pswCheck).isEqualTo(uncached.pswCheck);
        }
    }

    @Test
    void givenCachedEntries_whenWipeCalled_thenSlotsAreNulledAndSecretsZeroed() throws Exception {
        Rar5Crypt.Kdf5Cache cache = new Rar5Crypt.Kdf5Cache();
        cache.deriveKey(pwd(), salt(0), LG2_COUNT);

        Object[] slots = slots(cache);
        Object entry = slots[0];
        assertThat(kdfField(entry, "aesKey")).hasSize(32).isNotEqualTo(new byte[32]);

        cache.wipe();

        assertThat(slots).containsOnlyNulls();
        assertWiped(entry);
        assertThat(privateField(Rar5Crypt.Kdf5Cache.class, "cachePos").get(cache)).isEqualTo(0);
    }

    /**
     * {@code wipe()} is the archive's terminal cleanup, so it has to be the last word: a
     * derivation that arrives afterwards -- a background reader of an {@code InputStream} whose
     * early close did not wait for its worker -- still gets correct key material, but must not
     * refill the cache the archive already wiped.
     */
    @Test
    void givenWipedCache_whenDerivingAgain_thenKeyIsCorrectAndNothingIsCached() throws Exception {
        Rar5Crypt.Kdf5Cache cache = new Rar5Crypt.Kdf5Cache();
        cache.deriveKey(pwd(), salt(0), LG2_COUNT);
        cache.wipe();

        Rar5Crypt.Kdf afterWipe = cache.deriveKey(pwd(), salt(0), LG2_COUNT);

        Rar5Crypt.Kdf uncached = Rar5Crypt.deriveKey(pwd(), salt(0), LG2_COUNT);
        assertThat(afterWipe.aesKey).isEqualTo(uncached.aesKey);
        assertThat(afterWipe.hashKey).isEqualTo(uncached.hashKey);
        assertThat(afterWipe.pswCheck).isEqualTo(uncached.pswCheck);
        assertThat(slots(cache)).containsOnlyNulls();
    }

    /**
     * The row this cache exists for: a header-encrypted archive derives real keys from a real
     * password, and closing it must leave none of them reachable. With a JVM-global cache the
     * entry outlives the archive entirely, so the password bytes stay readable for the life of the
     * process even though {@code close()} zeroed its own password copy.
     */
    @Test
    void givenHeaderEncryptedArchive_whenClosed_thenDerivedKeyMaterialIsWiped() throws Exception {
        Object[] slots;
        Object entry;
        try (InputStream is = Archive.class.getResourceAsStream(HEADER_ENCRYPTED_FIXTURE);
                Archive archive =
                        new Archive(
                                is,
                                ArchiveOptions.builder()
                                        .password(PASSWORD.toCharArray())
                                        .build())) {
            assertThat(archive.isEncrypted()).isTrue();
            slots = slots(privateField(Archive.class, "rar5KdfCache").get(archive));
            entry = slots[0];
            // Before-state: the archive really did derive and cache the password's key material.
            assertThat(entry).isNotNull();
            assertThat(field(entry, "pwd")).isEqualTo(pwd());
            assertThat(kdfField(entry, "aesKey")).hasSize(32).isNotEqualTo(new byte[32]);
        }

        assertThat(slots).containsOnlyNulls();
        assertWiped(entry);
    }

    /**
     * The wipe is not conditional on a clean teardown: {@code close()} closes the volume channel
     * first, and a channel that fails there must not strand the password and the derived keys in
     * the heap. The close failure still reaches the caller.
     */
    @Test
    void givenChannelThatFailsToClose_whenArchiveClosed_thenSecretsAreWipedAndFailureSurfaces()
            throws Exception {
        try (InputStream is = Archive.class.getResourceAsStream(HEADER_ENCRYPTED_FIXTURE)) {
            Archive archive =
                    new Archive(
                            new UncloseableVolumeManager(is),
                            ArchiveOptions.builder().password(PASSWORD.toCharArray()).build());
            assertThat(archive.isEncrypted()).isTrue();

            Object[] slots = slots(privateField(Archive.class, "rar5KdfCache").get(archive));
            Object entry = slots[0];
            assertThat(entry).isNotNull();
            assertThat(kdfField(entry, "aesKey")).hasSize(32).isNotEqualTo(new byte[32]);

            assertThatExceptionOfType(IOException.class)
                    .isThrownBy(archive::close)
                    .withMessage(CHANNEL_CLOSE_FAILURE);

            assertThat((char[]) privateField(Archive.class, "passwordChars").get(archive))
                    .containsOnly('\0');
            assertThat(slots).containsOnlyNulls();
            assertWiped(entry);
        }
    }

    /**
     * The hash key an encrypted HASHMAC entry keeps is a copy the cache handed out, so wiping the
     * cache cannot reach it. {@code Archive.close()} has to zero that array too, otherwise the
     * scoping this change is about stops one step short of the key material it moved.
     */
    @Test
    void givenEncryptedEntryWithHashMacKey_whenArchiveClosed_thenEntryHashKeyIsZeroed()
            throws Exception {
        byte[] entryHashKey;
        try (InputStream is = Archive.class.getResourceAsStream(HASH_MAC_FIXTURE);
                Archive archive =
                        new Archive(
                                is,
                                ArchiveOptions.builder()
                                        .password(PASSWORD.toCharArray())
                                        .build())) {
            FileHeader header = archive.getFileHeaders().get(0);
            assertThat(header.isUseHashKey()).isTrue();
            archive.extractFile(header, new ByteArrayOutputStream());

            Object dataIO = privateField(Archive.class, "dataIO").get(archive);
            entryHashKey = (byte[]) privateField(dataIO.getClass(), "unpHashMacKey").get(dataIO);
            // Before-state: the entry really is holding a live hash key, detached from the cache.
            assertThat(entryHashKey).hasSize(32).isNotEqualTo(new byte[32]);
        }

        assertThat(entryHashKey).containsOnly((byte) 0);
    }

    /** The five zeroing assertions every wipe row shares: password, salt and all three keys. */
    private static void assertWiped(Object entry) throws Exception {
        assertThat(field(entry, "pwd")).containsOnly((byte) 0);
        assertThat(field(entry, "salt")).containsOnly((byte) 0);
        assertThat(kdfField(entry, "aesKey")).containsOnly((byte) 0);
        assertThat(kdfField(entry, "hashKey")).containsOnly((byte) 0);
        assertThat(kdfField(entry, "pswCheck")).containsOnly((byte) 0);
    }

    private static byte[] pwd() {
        return PASSWORD.getBytes(StandardCharsets.UTF_8);
    }

    /** The 16-byte RAR5 KDF salt, distinct per index. */
    private static byte[] salt(int index) {
        byte[] salt = new byte[16];
        for (int i = 0; i < salt.length; i++) {
            salt[i] = (byte) (index + 1);
        }
        return salt;
    }

    /** The live slot array, so eviction is observed on the object the cache actually drops. */
    private static Object[] slots(Object cache) throws Exception {
        return (Object[]) privateField(Rar5Crypt.Kdf5Cache.class, "cache").get(cache);
    }

    /** Read off the instance's own class so the private nested entry type is never named. */
    private static byte[] field(Object entry, String name) throws Exception {
        return (byte[]) privateField(entry.getClass(), name).get(entry);
    }

    private static byte[] kdfField(Object entry, String name) throws Exception {
        Object kdf = privateField(entry.getClass(), "kdf").get(entry);
        return (byte[]) privateField(kdf.getClass(), name).get(kdf);
    }

    private static Field privateField(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** Single-volume manager whose channel refuses to close. */
    private static final class UncloseableVolumeManager implements VolumeManager {

        private final InputStream inputStream;

        UncloseableVolumeManager(InputStream inputStream) {
            this.inputStream = inputStream;
        }

        @Override
        public Volume nextVolume(Archive archive, Volume lastVolume) {
            if (lastVolume != null) {
                return null;
            }
            return new InputStreamVolume(archive, inputStream, 1) {
                @Override
                public SeekableReadOnlyByteChannel getChannel() {
                    return new UncloseableChannel(super.getChannel());
                }
            };
        }
    }

    /** Reads like the real channel, throws on {@code close()}. */
    private static final class UncloseableChannel implements SeekableReadOnlyByteChannel {

        private final SeekableReadOnlyByteChannel delegate;

        UncloseableChannel(SeekableReadOnlyByteChannel delegate) {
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
            throw new IOException(CHANNEL_CLOSE_FAILURE);
        }
    }
}
