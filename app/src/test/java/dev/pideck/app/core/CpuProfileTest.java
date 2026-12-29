package dev.pideck.app.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import static org.junit.Assert.assertNull;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;

public class CpuProfileTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test
    public void intersectsThreadCpusetAndOnlineMaskBeforeRanking() throws Exception {
        Path root = temporary.getRoot().toPath();
        writeFixture(root.resolve("online"), "0-3,5,7-9\n");
        for (int cpu = 0; cpu < 10; cpu++) {
            Path dir = Files.createDirectories(root.resolve("cpu" + cpu + "/cpufreq"));
            writeFixture(dir.resolve("cpuinfo_max_freq"), cpu == 0 || cpu == 4 ? "4000000" : "2000000");
            writeFixture(dir.getParent().resolve("cpu_capacity"), cpu == 1 || cpu == 3 ? "1024" : "400");
        }
        CpuProfile profile = CpuProfile.detect(root, "Name: app\nCpus_allowed_list:\t1,3-5,7,9\n", 10);
        assertEquals(5, profile.decodeThreads);
        assertEquals("1,3,5,7,9", profile.decodeCpuSet);
        assertEquals("0x2aa", profile.decodeMask);
        assertEquals("CPU 1,3,5,7,9 @ 2000 MHz", profile.topology());
        CpuProfile smaller = profile.withDecodeThreads(2);
        assertEquals("1,3", smaller.decodeCpuSet);
        assertEquals("0xa", smaller.decodeMask);
        assertEquals("0x2aa", smaller.batchMask);
        assertEquals(5, smaller.batchThreads);
        assertEquals(1, profile.withDecodeThreads(0).decodeThreads);
        assertEquals(5, profile.withDecodeThreads(99).decodeThreads);
    }

    @Test
    public void largestCoresRemainInBothPoolsOnTenCoreSoc() {
        CpuProfile profile = CpuProfile.fromMaxFrequencies(new long[]{1, 1, 3, 3, 3, 1, 1, 1, 4, 4});
        assertEquals("2-4,8-9", profile.decodeCpuSet);
        assertEquals("2-9", profile.batchCpuSet);
        assertEquals("0x31c", profile.decodeMask);
        assertEquals("0x3fc", profile.batchMask);
        assertEquals("8-9", profile.withDecodeThreads(2).decodeCpuSet);
    }

    @Test
    public void highCpuIdsStayExactAndSingleCpuDoesNotOversubscribe() throws Exception {
        Path root = temporary.getRoot().toPath();
        writeFixture(root.resolve("online"), "0,64");
        CpuProfile profile = CpuProfile.detect(root, "Cpus_allowed_list: 64", 8);
        assertEquals(1, profile.decodeThreads);
        assertEquals(1, profile.batchThreads);
        assertEquals("64", profile.decodeCpuSet);
        assertEquals("0x10000000000000000", profile.decodeMask);
    }

    @Test
    public void incompleteOrMalformedTopologyUsesSchedulerWithoutPinning() throws Exception {
        Path root = temporary.getRoot().toPath();
        CpuProfile hidden = CpuProfile.detect(root, "Cpus_allowed_list: 3,5", 8);
        assertEquals(2, hidden.decodeThreads);
        assertEquals("auto", hidden.topology());
        assertEquals("auto", hidden.decodeCpuSet);
        assertFalse(hidden.strictAffinity);
        assertNull(hidden.decodeMask);
        assertNull(hidden.batchMask);
        writeFixture(root.resolve("online"), "0-7");
        for (String mask : new String[]{"", "8-9", "1-0", "0,2-", "3,", "3,-4", "512", "999999999999"}) {
            CpuProfile p = CpuProfile.detect(root, "Cpus_allowed_list: " + mask, 8);
            assertFalse(mask, p.strictAffinity);
            assertNull(mask, p.withDecodeThreads(2).decodeMask);
        }
        assertEquals(3, CpuProfile.detect(root, null, 3).batchThreads);
    }

    @Test
    public void arm64AuxvDecodesCapabilitiesAndRequiresATerminator() {
        ByteBuffer data = ByteBuffer.allocate(48).order(ByteOrder.LITTLE_ENDIAN);
        data.putLong(16).putLong((1L << 20) | (1L << 10));
        data.putLong(26).putLong(1L << 13);
        ArmCapabilities supported = ArmCapabilities.fromAuxv(data.array());
        assertTrue(supported.i8mm);
        assertEquals("", supported.missingDotFp16());
        data.putLong(8, 1L << 10);
        assertEquals("DotProd", ArmCapabilities.fromAuxv(data.array()).missingDotFp16());
        data.putLong(8, 1L << 20);
        assertEquals("FP16", ArmCapabilities.fromAuxv(data.array()).missingDotFp16());
        data.putLong(8, 0);
        data.putLong(24, 0);
        assertEquals("DotProd + FP16", ArmCapabilities.fromAuxv(data.array()).missingDotFp16());
        assertFalse(ArmCapabilities.fromAuxv(data.array()).i8mm);
        assertNull(ArmCapabilities.fromAuxv(java.util.Arrays.copyOf(data.array(), 32)));
        assertNull(ArmCapabilities.fromAuxv(new byte[16]));
    }

    @Test
    public void dotAndHalfMayBeAvailableWithoutI8mm() {
        String baseline = "Features: asimddp asimdhp\n";
        assertTrue(CpuProfile.supportsDotFp16(baseline));
        assertFalse(CpuProfile.supportsI8mm(baseline));
        assertFalse(CpuProfile.supportsDotFp16(baseline + "Features: asimddp\n"));
        assertFalse(CpuProfile.supportsDotFp16("Features: asimddpx asimdhp"));
        assertFalse(CpuProfile.supportsDotFp16(null));
    }

    @Test
    public void snapdragonEightCoreProfileUsesFivePerformanceCores() {
        CpuProfile profile = CpuProfile.fromMaxFrequencies(new long[]{
                2_016_000, 2_016_000, 2_016_000,
                2_803_000, 2_803_000, 2_803_000, 2_803_000,
                3_360_000
        });
        assertEquals(5, profile.decodeThreads);
        assertEquals(8, profile.batchThreads);
        assertEquals("3-7", profile.decodeCpuSet);
        assertEquals("0-7", profile.batchCpuSet);
    }

    @Test
    public void optimizedRuntimeRequiresEveryReportedCpuToSupportTheInstructions() {
        assertTrue(CpuProfile.supportsI8mm("Features : fp asimd asimddp asimdhp i8mm\n"));
        assertFalse(CpuProfile.supportsI8mm("Features : fp asimd asimddp asimdhp\n"));
        assertFalse(CpuProfile.supportsI8mm("Features : asimddp asimdhp i8mm\nFeatures : asimd\n"));
        assertFalse(CpuProfile.supportsI8mm("Hardware : unknown\n"));
    }

    @Test
    public void smallerPhoneNeverReferencesMissingCpus() {
        CpuProfile profile = CpuProfile.fromMaxFrequencies(new long[]{
                1_800_000, 1_800_000, 2_400_000, 2_400_000
        });
        assertEquals(4, profile.decodeThreads);
        assertEquals(4, profile.batchThreads);
        assertEquals("0-3", profile.decodeCpuSet);
        assertEquals("0-3", profile.batchCpuSet);
    }

    @Test
    public void hiddenFrequenciesStillYieldDeterministicBoundedProfile() {
        CpuProfile profile = CpuProfile.fromMaxFrequencies(new long[8]);
        assertEquals(5, profile.decodeThreads);
        assertEquals("3-7", profile.decodeCpuSet);
    }
    private static void writeFixture(java.nio.file.Path path, String value) throws java.io.IOException {
        Files.write(path, value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
