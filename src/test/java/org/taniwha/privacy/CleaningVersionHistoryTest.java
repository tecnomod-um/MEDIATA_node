package org.taniwha.privacy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.stream.*;
import static org.assertj.core.api.Assertions.*;

class CleaningVersionHistoryTest {
    @TempDir Path base;
    private BitSet cohort(int from,int to) { BitSet selected=new BitSet(); selected.set(from,to); return selected; }
    private Path fixture() throws Exception {
        Files.createDirectories(base.resolve("datasets"));
        return Files.writeString(base.resolve("datasets/source.csv"),csv(24));
    }
    private String csv(int rows) { return "Age\n"+IntStream.range(0,rows).mapToObj(row->Integer.toString(20+row)).collect(Collectors.joining("\n"))+"\n"; }
    private int release(DiscoveryQueryLedger ledger,Path file,int rows,BitSet selected) {
        return ledger.release(ledger.begin(file),rows,selected,partition->selected.cardinality());
    }
    private void derive(DiscoveryQueryLedger ledger,Path source,Path output,int input,int retained,int[] changed,String data) throws Exception {
        Path staged=Files.writeString(base.resolve(UUID.randomUUID()+".csv"),data);
        ledger.installCleanedVersion(source,DiscoveryDatasetVersion.fingerprint(source),input,IntStream.range(0,retained).toArray(),changed,
                output,staged,UUID.randomUUID().toString(),()->Files.copy(staged,output,StandardCopyOption.REPLACE_EXISTING));
    }
    @Test void newAndOldVersionsShareFutureQueryRefinementsAcrossRestarts() throws Exception {
        Path original=fixture(), alias=original.resolveSibling("old.csv"); Files.copy(original,alias);
        var ledger=new DiscoveryQueryLedger(base.toString()); release(ledger,original,24,cohort(0,24));
        derive(ledger,original,original,24,18,new int[0],csv(18));
        release(ledger,original,18,cohort(0,6));
        var restarted=new DiscoveryQueryLedger(base.toString());
        assertThatThrownBy(()->release(restarted,alias,24,cohort(0,7))).isInstanceOf(DiscoveryDisclosureBlockedException.class);
        assertThat(release(restarted,alias,24,cohort(0,6))).isEqualTo(6);
        assertThat(release(restarted,original,18,cohort(0,18))).isEqualTo(18);
    }
    @Test void physicalRemovalOfOneRowIsAllowedButDifferencingStatisticsAreWithheld() throws Exception {
        Path source=fixture(); var ledger=new DiscoveryQueryLedger(base.toString());
        release(ledger,source,24,cohort(0,24));
        derive(ledger,source,source,24,23,new int[0],csv(23));
        assertThat(Files.readAllLines(source)).hasSize(24);
        assertThatThrownBy(()->release(ledger,source,23,cohort(0,23))).isInstanceOf(DiscoveryDisclosureBlockedException.class);
    }
    @Test void changingOneValueDoesNotDiscardPreviouslyReleasedPartitions() throws Exception {
        Path source=fixture(); var ledger=new DiscoveryQueryLedger(base.toString());
        release(ledger,source,24,cohort(0,12));
        derive(ledger,source,source,24,24,new int[]{0},csv(24).replace("20\n","90\n"));
        assertThatThrownBy(()->release(ledger,source,24,cohort(0,24))).isInstanceOf(DiscoveryDisclosureBlockedException.class);
    }
    @Test void restoringOriginalBytesRetainsEarlierHistoryAndMissingLineageFailsClosed() throws Exception {
        Path source=fixture(); String before=Files.readString(source); var ledger=new DiscoveryQueryLedger(base.toString());
        release(ledger,source,24,cohort(0,12));
        derive(ledger,source,source,24,18,new int[0],csv(18));
        String child=DiscoveryDatasetVersion.fingerprint(source);
        Files.delete(base.resolve("discovery-privacy/family-"+child+".json"));
        assertThatThrownBy(()->release(ledger,source,18,cohort(0,18))).isInstanceOf(DiscoveryDisclosureBlockedException.class);
        Files.writeString(source,before);
        assertThatThrownBy(()->release(ledger,source,24,cohort(0,11))).isInstanceOf(DiscoveryDisclosureBlockedException.class);
        assertThat(release(ledger,source,24,cohort(0,12))).isEqualTo(12);
    }
}
