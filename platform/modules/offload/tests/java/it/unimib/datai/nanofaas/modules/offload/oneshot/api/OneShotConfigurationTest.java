package it.unimib.datai.nanofaas.modules.offload.oneshot.api;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.net.URI;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
class OneShotConfigurationTest {
    static OneShotSettings config() {
        return new OneShotSettings(1,"profile","sha256:"+"a".repeat(64),"workflow-validation",true,URI.create("http://cloud:8080"),8,1,Duration.ofMinutes(5),Duration.ofSeconds(20),false,Instant.EPOCH,Duration.ofSeconds(2),.1,1,Map.of("f",new OneShotSettings.Function(3,"sha256:"+"b".repeat(64),"sha256:"+"c".repeat(64),.8,1,.9,.1)));
    }
    @Test void updatesAreAtomicAndFrozenSnapshotDoesNotChange() {
        var store=new OneShotConfigurationStore();
        var first=store.replace(0,config());
        var second=store.replace(1,config());
        assertThat(first.revision()).isEqualTo(1);assertThat(second.revision()).isEqualTo(2);
        assertThatThrownBy(()->store.replace(1,config())).isInstanceOf(OneShotConfigurationStore.RevisionConflict.class);
    }

    private static OneShotSettings replace(String purpose, URI uri, Map<String, OneShotSettings.Function> functions) {
        var base = config();
        return new OneShotSettings(
                base.schemaVersion(), base.profileId(), base.environmentFingerprint(), purpose,
                base.allowSynthetic(), uri, base.memoryCapacityMiB(), base.flowQuantum(),
                base.period(), base.leadTime(), base.scheduled(), base.anchor(),
                base.preparationBudget(), base.maxOperationalFraction(), base.burst(), functions);
    }

    @Test
    void rejectsMissingPurposeAndRelativeCloudUriAsInvalidConfiguration() {
        var base = config();
        assertThatIllegalArgumentException().isThrownBy(() -> replace(null, base.cloudUri(), base.functions()));
        assertThatIllegalArgumentException().isThrownBy(() -> replace(base.purpose(), URI.create("/relative"), base.functions()));
    }

    @Test
    void validatesFunctionEntriesBeforeFreezingTheMap() {
        var base = config();
        var functions = new HashMap<>(base.functions());
        var settings = replace(base.purpose(), base.cloudUri(), functions);
        functions.put("invalid", null);
        assertThat(settings.functions()).isEqualTo(base.functions());
        assertThatIllegalArgumentException().isThrownBy(() -> replace(base.purpose(), base.cloudUri(), functions));
        functions.remove("invalid");
        functions.put(null, base.functions().get("f"));
        assertThatIllegalArgumentException().isThrownBy(() -> replace(base.purpose(), base.cloudUri(), functions));
    }
}
