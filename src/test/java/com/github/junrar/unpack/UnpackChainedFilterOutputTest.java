package com.github.junrar.unpack;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.junrar.unpack.decode.Compress;
import com.github.junrar.unpack.vm.RarVM;
import com.github.junrar.unpack.vm.VMPreparedProgram;
import com.github.junrar.unpack.vm.VMStandardFilters;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pins the second stage of the RAR3 "apply several filters to same data block" sweep in
 * {@code Unpack.UnpWriteBuf}: a chained filter leaves its output in the VM memory, not in the
 * program's global-data area. The filter queue is driven directly, the way {@link
 * UnpackFilterStackLimitTest} drives the filter stack, so the boundary stays deterministic
 * without shipping a chained-filter archive.
 */
class UnpackChainedFilterOutputTest {

    private static final int BLOCK_LENGTH = 128;
    private static final int CHANNELS = 1;

    @Test
    void givenTwoFiltersOnSameBlock_whenWritingBuf_thenWritesTheSecondFiltersOutput()
            throws Exception {
        final ByteArrayOutputStream written = new ByteArrayOutputStream();
        final Unpack unpack = chainedFilterUnpack(written);

        unpWriteBuf(unpack);

        assertThat(written.toByteArray()).isEqualTo(twiceFilteredOracle(blockBytes()));
        assertThat(prgStack(unpack)).containsOnlyNulls();
    }

    /** A window holding one block, with both filters of the chain queued over it. */
    private Unpack chainedFilterUnpack(final ByteArrayOutputStream written) throws Exception {
        final ComprDataIO io = new ComprDataIO(null);
        io.init(written);
        io.setSkipUnpCRC(true);

        final Unpack unpack = new Unpack(io);
        unpack.init(null);
        unpack.setDestSize(Compress.MAXWINSIZE);
        System.arraycopy(blockBytes(), 0, unpack.window, 0, BLOCK_LENGTH);
        unpack.unpPtr = BLOCK_LENGTH;
        unpack.wrPtr = 0;
        rarVm(unpack).init();

        filters(unpack).add(deltaFilter(0));
        filters(unpack).add(deltaFilter(1));
        prgStack(unpack).add(deltaFilter(0));
        prgStack(unpack).add(deltaFilter(1));
        return unpack;
    }

    /** A delta filter over the whole block, as {@code addVMCode} would have queued it. */
    private static UnpackFilter deltaFilter(final int parent) {
        final UnpackFilter filter = new UnpackFilter();
        filter.setParentFilter(parent);
        filter.setBlockStart(0);
        filter.setBlockLength(BLOCK_LENGTH);
        filter.setPrg(deltaProgram());
        return filter;
    }

    private static VMPreparedProgram deltaProgram() {
        final VMPreparedProgram prg = new VMPreparedProgram();
        prg.setType(VMStandardFilters.VMSF_DELTA);
        prg.getGlobalData().setSize(RarVM.VM_FIXEDGLOBALSIZE);
        prg.getInitR()[0] = CHANNELS;
        prg.getInitR()[3] = RarVM.VM_GLOBALMEMADDR;
        prg.getInitR()[4] = BLOCK_LENGTH;
        return prg;
    }

    /** An independent VM, run twice over the same block, is the oracle for the sweep. */
    private static byte[] twiceFilteredOracle(final byte[] block) {
        final RarVM vm = new RarVM();
        vm.init();
        byte[] stage = block;
        for (int pass = 0; pass < 2; pass++) {
            vm.setMemory(0, stage, 0, stage.length);
            final VMPreparedProgram prg = deltaProgram();
            vm.execute(prg);
            stage =
                    Arrays.copyOfRange(
                            vm.getMem(),
                            prg.getFilteredDataOffset(),
                            prg.getFilteredDataOffset() + prg.getFilteredDataSize());
        }
        return stage;
    }

    private static byte[] blockBytes() {
        final byte[] block = new byte[BLOCK_LENGTH];
        for (int i = 0; i < block.length; i++) {
            block[i] = (byte) (i * 7 + 1);
        }
        return block;
    }

    private static void unpWriteBuf(final Unpack unpack) throws Exception {
        final Method method = Unpack.class.getDeclaredMethod("UnpWriteBuf");
        method.setAccessible(true);
        method.invoke(unpack);
    }

    @SuppressWarnings("unchecked")
    private static List<UnpackFilter> filters(final Unpack unpack) throws Exception {
        return (List<UnpackFilter>) field("filters").get(unpack);
    }

    @SuppressWarnings("unchecked")
    private static List<UnpackFilter> prgStack(final Unpack unpack) throws Exception {
        return (List<UnpackFilter>) field("prgStack").get(unpack);
    }

    private static RarVM rarVm(final Unpack unpack) throws Exception {
        return (RarVM) field("rarVM").get(unpack);
    }

    private static Field field(final String name) throws Exception {
        final Field field = Unpack.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
