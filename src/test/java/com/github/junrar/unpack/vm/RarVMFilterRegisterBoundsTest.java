package com.github.junrar.unpack.vm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The RGB and AUDIO standard filters take Width/PosR/Channels from the filter announcement's
 * optional init registers ({@code Unpack.addVMCode}'s InitMask loop), so every value here is
 * archive-controlled. unrar bounds them in {@code rarvm.cpp} with {@code DataSize<3 ||
 * Width>DataSize || PosR>2} and {@code Channels>128 || Channels==0}; this pins the same
 * rejections, and that a block whose parameters are in range still transforms byte for byte.
 */
class RarVMFilterRegisterBoundsTest {

    private static final int DATA_SIZE = 16;

    @ParameterizedTest
    @MethodSource("outOfRangeRgbParameters")
    void rgbFilterRejectsOutOfRangeParameters(final int r0, final int posR, final int dataSize) {
        RarVM vm = filterVm();
        byte[] untouched = Arrays.copyOfRange(vm.getMem(), 0, 3 * DATA_SIZE);

        VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = r0;
        program.getInitR()[1] = posR;
        program.getInitR()[4] = dataSize;
        program.setType(VMStandardFilters.VMSF_RGB);

        vm.execute(program);

        assertThat(Arrays.copyOfRange(vm.getMem(), 0, 3 * DATA_SIZE)).containsExactly(untouched);
    }

    private static Stream<Arguments> outOfRangeRgbParameters() {
        return Stream.of(
                // Width wider than the block: the predictor's `i - width` would read past the
                // destination region, and far enough past the end of mem to leave it entirely.
                Arguments.of(20, 0, DATA_SIZE),
                Arguments.of(0, 0, DATA_SIZE),
                Arguments.of(-RarVM.VM_MEMSIZE, 0, DATA_SIZE),
                // PosR beyond the third channel, and a block too short to carry the 3-byte pixel.
                Arguments.of(7, 3, DATA_SIZE),
                Arguments.of(7, 0, 2));
    }

    @Test
    void rgbFilterHonorsWidthInsideTheBlock() {
        RarVM vm = filterVm();

        VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = 7; // width 4, so the upper-row predictor is reached
        program.getInitR()[4] = DATA_SIZE;
        program.setType(VMStandardFilters.VMSF_RGB);

        vm.execute(program);

        assertThat(Arrays.copyOfRange(vm.getMem(), DATA_SIZE, 2 * DATA_SIZE))
                .containsExactly(
                        bytes(
                                0xd4, 0xd5, 0x87, 0x9a, 0xa3, 0x00, 0x52, 0x6a, 0x6b, 0xfc, 0x2a,
                                0xc8, 0x98, 0xe3, 0xe3, 0x91));
    }

    @Test
    void rgbFilterAcceptsWidthEqualToTheBlock() {
        RarVM vm = filterVm();

        VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = DATA_SIZE + 3; // width == dataSize, the last accepted value
        program.getInitR()[4] = DATA_SIZE;
        program.setType(VMStandardFilters.VMSF_RGB);

        vm.execute(program);

        assertThat(Arrays.copyOfRange(vm.getMem(), DATA_SIZE, 2 * DATA_SIZE))
                .containsExactly(
                        bytes(
                                0xd4, 0xd5, 0x87, 0x9a, 0xa3, 0x00, 0x52, 0x6a, 0x6b, 0xfc, 0x2a,
                                0xc8, 0x98, 0xe3, 0x17, 0x91));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 129, Integer.MAX_VALUE, -1})
    void audioFilterRejectsOutOfRangeChannelCount(final int channels) {
        RarVM vm = filterVm();
        byte[] untouched = Arrays.copyOfRange(vm.getMem(), 0, 3 * DATA_SIZE);

        VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = channels;
        program.getInitR()[4] = DATA_SIZE;
        program.setType(VMStandardFilters.VMSF_AUDIO);

        vm.execute(program);

        assertThat(Arrays.copyOfRange(vm.getMem(), 0, 3 * DATA_SIZE)).containsExactly(untouched);
    }

    @ParameterizedTest
    @MethodSource("audioChannels")
    void audioFilterHonorsChannelCount(final int channels, final byte[] expected) {
        RarVM vm = filterVm();

        VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = channels;
        program.getInitR()[4] = DATA_SIZE;
        program.setType(VMStandardFilters.VMSF_AUDIO);

        vm.execute(program);

        assertThat(Arrays.copyOfRange(vm.getMem(), DATA_SIZE, 2 * DATA_SIZE))
                .containsExactly(expected);
    }

    private static Stream<Arguments> audioChannels() {
        return Stream.of(
                Arguments.of(
                        1,
                        bytes(
                                0xff, 0xf7, 0xe8, 0xd2, 0xb5, 0x91, 0x66, 0x34, 0xfb, 0xbb, 0x74,
                                0x26, 0xd1, 0x75, 0x12, 0xa8)),
                Arguments.of(
                        4,
                        bytes(
                                0xff, 0xe3, 0xc7, 0xab, 0xf7, 0xbf, 0x87, 0x4f, 0xe8, 0x94, 0x40,
                                0xec, 0xd2, 0x62, 0xf2, 0x82)));
    }

    /** A VM whose first block holds 16 distinguishable bytes and whose tail is 0x55 filler. */
    private static RarVM filterVm() {
        RarVM vm = new RarVM();
        vm.init();
        Arrays.fill(vm.getMem(), 0, 3 * DATA_SIZE, (byte) 0x55);
        for (int i = 0; i < DATA_SIZE; i++) {
            vm.getMem()[i] = (byte) (i * 7 + 1);
        }
        return vm;
    }

    private static byte[] bytes(final int... values) {
        byte[] result = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            result[i] = (byte) values[i];
        }
        return result;
    }
}
