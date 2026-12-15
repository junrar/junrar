package com.github.junrar.unpack.vm;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code R[4]} is the filter block length as the compressed stream declared it
 * (Unpack.addVMCode copies it from the filter's BlockLength and then lets an InitMask
 * overwrite it with any 32-bit value), and the region {@link RarVM#execute} publishes from
 * it is read straight out of {@link RarVM#getMem()} by Unpack.UnpWriteBuf. unrar masks that
 * length with {@code VM_MEMMASK} before publishing it ({@code d861246:rarvm.cpp},
 * {@code RarVM::Execute}); these pin the same bound.
 */
class RarVMFilteredRegionBoundsTest {

    @ParameterizedTest
    @MethodSource("filterTypesAndDeclaredLengths")
    void publishedRegionStaysInsideVmMemory(
            final VMStandardFilters type, final int declaredBlockLength) {
        final RarVM vm = new RarVM();
        vm.init();

        final VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[0] = 1; // channel/width count, inside every filter's own limit
        program.getInitR()[4] = declaredBlockLength;
        program.setType(type);

        vm.execute(program);

        final int memLength = vm.getMem().length;
        assertThat(program.getFilteredDataSize()).isBetween(0, memLength);
        assertThat(program.getFilteredDataOffset()).isBetween(0, memLength);
        assertThat(program.getFilteredDataOffset() + program.getFilteredDataSize())
                .isLessThanOrEqualTo(memLength);
    }

    @Test
    void declaredLengthWrapsAtTheVmMemorySize() {
        final RarVM vm = new RarVM();
        vm.init();

        final VMPreparedProgram program = new VMPreparedProgram();
        program.getInitR()[4] = RarVM.VM_MEMSIZE + 5;
        program.setType(VMStandardFilters.VMSF_E8);

        vm.execute(program);

        assertThat(program.getFilteredDataSize()).isEqualTo(5);
        assertThat(program.getFilteredDataOffset()).isZero();
    }

    private static Stream<Arguments> filterTypesAndDeclaredLengths() {
        final int[] declaredLengths = {
            RarVM.VM_MEMSIZE, RarVM.VM_MEMSIZE + 5, 0x3fffff, Integer.MAX_VALUE, -1
        };
        return Arrays.stream(VMStandardFilters.values())
                .filter(type -> type != VMStandardFilters.VMSF_NONE)
                .flatMap(
                        type ->
                                IntStream.of(declaredLengths)
                                        .mapToObj(length -> Arguments.of(type, length)));
    }
}
