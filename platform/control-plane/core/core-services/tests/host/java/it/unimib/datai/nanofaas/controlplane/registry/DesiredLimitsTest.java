package it.unimib.datai.nanofaas.controlplane.registry;

import it.unimib.datai.nanofaas.common.model.ExecutionMode;
import it.unimib.datai.nanofaas.common.model.FunctionSpec;
import it.unimib.datai.nanofaas.common.model.ResourceQuantity;
import it.unimib.datai.nanofaas.common.model.ResourceSpec;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProperties;
import it.unimib.datai.nanofaas.controlplane.deployment.DeploymentProviderResolver;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogCodec;
import it.unimib.datai.nanofaas.controlplaneapi.registry.DeploymentMetadata;
import it.unimib.datai.nanofaas.controlplaneapi.registry.FunctionRegistrationListener;
import it.unimib.datai.nanofaas.controlplaneapi.registry.RegisteredFunction;
import it.unimib.datai.nanofaas.deploymentproviderapi.ManagedDeploymentProvider;
import it.unimib.datai.nanofaas.deploymentproviderapi.ProvisionResult;
import jakarta.validation.Validation;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The limits set on a running function: where they are kept and who gets to see them. */
class DesiredLimitsTest {
    private static final ProvisionResult RECONCILED = new ProvisionResult(null, "local", Map.of("object", "new"));

    // As strict as the mapper application.yml configures.
    private final FunctionCatalogCodec codec = new FunctionCatalogCodec(
            JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build(),
            Validation.buildDefaultValidatorFactory().getValidator());

    @Test
    void theCatalogKeepsTheDesiredCpuBesideTheDeclaredOne() {
        RegisteredFunction changed = managed("fn").withLimits(new ResourceQuantity(cpu("1.5"), null));

        RegisteredFunction loaded = codec.decode(codec.encodeValidated(List.of(changed))).getFirst();

        assertThat(loaded).isEqualTo(changed);
        assertThat(loaded.deploymentMetadata().desiredCpu()).isEqualTo(cpu("1.5"));
        assertThat(loaded.spec().resources().limits().cpu()).isEqualTo(cpu("1"));
    }

    @Test
    void aFunctionWhoseLimitsNeverChangedIsWrittenAsBefore() {
        String json = new String(codec.encodeValidated(List.of(managed("fn"))), StandardCharsets.UTF_8);

        // An earlier control plane refuses unknown fields: it must still load such a catalog.
        assertThat(json).doesNotContain("desiredCpu").doesNotContain("desiredMemoryMiB").doesNotContain("effectiveSpec");
        assertThat(codec.decode(json.getBytes(StandardCharsets.UTF_8))).containsExactly(managed("fn"));
    }

    @Test
    void onlyTheLimitThatChangedIsWritten() {
        RegisteredFunction cpuOnly = managed("fn").withLimits(new ResourceQuantity(cpu("2"), null));
        RegisteredFunction memoryOnly = managed("fn").withLimits(new ResourceQuantity(null, 512));
        RegisteredFunction external = RegisteredFunction.nonManaged(managed("external").spec()
                .withEndpoint("http://external", ExecutionMode.EXTERNAL));

        // A control plane that knows the CPU alone must still load the first one.
        assertThat(json(cpuOnly)).contains("\"desiredCpu\":2").doesNotContain("desiredMemoryMiB");
        assertThat(json(memoryOnly)).contains("\"desiredMemoryMiB\":512").doesNotContain("desiredCpu");
        assertThat(json(external)).contains("\"desiredReplicas\":null");
        for (RegisteredFunction function : List.of(cpuOnly, memoryOnly, external)) {
            assertThat(codec.decode(codec.encodeValidated(List.of(function)))).containsExactly(function);
        }
    }

    @Test
    void aLimitLeftOutStaysAsItIsInForce() {
        RegisteredFunction changed = managed("fn").withLimits(new ResourceQuantity(null, 512))
                .withLimits(new ResourceQuantity(cpu("2.0"), null));

        assertThat(changed.effectiveSpec().resources().limits()).isEqualTo(new ResourceQuantity(cpu("2"), 512));
        assertThat(changed.effectiveSpec().resources().requests()).isEqualTo(new ResourceQuantity(cpu("0.25"), 128));
        assertThat(changed.withDesiredReplicas(5).withProvisionResult(RECONCILED).effectiveSpec().resources())
                .isEqualTo(changed.effectiveSpec().resources());
    }

    @Test
    void scalingAndReconcilingKeepTheDesiredCpu() {
        RegisteredFunction changed = managed("fn").withLimits(new ResourceQuantity(cpu("2"), null));

        assertThat(changed.withDesiredReplicas(5).deploymentMetadata().desiredCpu()).isEqualTo(cpu("2"));
        assertThat(changed.withProvisionResult(RECONCILED).deploymentMetadata().desiredCpu()).isEqualTo(cpu("2"));
        assertThat(changed.desiredReplicas()).isEqualTo(managed("fn").desiredReplicas());
    }

    @Test
    void theEffectiveSpecCarriesTheDesiredCpuAndNothingElseChanges() {
        RegisteredFunction declared = managed("fn");

        assertThat(declared.effectiveSpec()).isEqualTo(declared.spec());
        RegisteredFunction changed = declared.withLimits(new ResourceQuantity(cpu("2"), null));
        assertThat(changed.spec()).isEqualTo(declared.spec());
        assertThat(changed.effectiveSpec()).isEqualTo(
                declared.spec().withResources(declared.spec().resources().withLimits(new ResourceQuantity(cpu("2"), null))));
    }

    @Test
    void onlyAManagedDeploymentHasDesiredLimits() {
        DeploymentMetadata external = DeploymentMetadata.nonManaged(ExecutionMode.EXTERNAL);

        assertThatIllegalArgumentException().isThrownBy(() -> external.withDesiredLimits(cpu("1"), null));
        assertThatIllegalArgumentException().isThrownBy(() -> external.withDesiredLimits(null, 512));
    }

    @Test
    void aRestartReconcilesTowardTheDesiredCpuWhileListenersSeeTheDeclaredSpec() {
        FunctionRegistry registry = RegistryFixtures.registry();
        registry.put(managed("fn").withLimits(new ResourceQuantity(cpu("2"), null)));
        ManagedDeploymentProvider provider = provider();
        when(provider.reconcile(any(), anyInt(), anyMap())).thenReturn(RECONCILED);
        FunctionRegistrationListener listener = mock(FunctionRegistrationListener.class);

        try (var restorer = RegistryFixtures.restorer(registry, resolver(provider), List.of(listener))) {
            restorer.run(new DefaultApplicationArguments());
        }

        verify(provider).reconcile(argThat(spec -> limitOf(spec).equals(cpu("2"))), eq(1), anyMap());
        verify(listener).onRegister(argThat(spec -> limitOf(spec).equals(cpu("1"))));
        assertThat(registry.getRegistered("fn").orElseThrow().deploymentMetadata().desiredCpu()).isEqualTo(cpu("2"));
    }

    @Test
    void aPatchOfAnotherFieldHandsTheBackendTheDesiredCpu() {
        FunctionRegistry registry = RegistryFixtures.registry();
        registry.put(managed("fn").withLimits(new ResourceQuantity(cpu("2"), null)));
        ManagedDeploymentProvider provider = provider();
        FunctionService service = RegistryFixtures.functionService(registry, new FunctionDefaults(1_000, 1, 1, 0),
                _ -> { }, List.of(), resolver(provider));

        RegisteredFunction updated = service.update("fn", new FunctionUpdateRequest(8, null, null, null)).orElseThrow();

        verify(provider).updateSpec(argThat(spec -> spec.concurrency() == 8 && limitOf(spec).equals(cpu("2"))));
        assertThat(limitOf(updated.spec())).isEqualTo(cpu("1"));
        assertThat(updated.deploymentMetadata().desiredCpu()).isEqualTo(cpu("2"));
    }

    private String json(RegisteredFunction function) {
        return new String(codec.encodeValidated(List.of(function)), StandardCharsets.UTF_8);
    }

    static RegisteredFunction managed(String name) {
        var resources = new ResourceSpec(new ResourceQuantity(cpu("0.25"), 128), new ResourceQuantity(cpu("1"), 256));
        var spec = new FunctionSpec(name, "image", null, null, resources, 1_000, 1, 1, 0, null,
                ExecutionMode.DEPLOYMENT, null, null, null);
        return new RegisteredFunction(spec, new DeploymentMetadata(ExecutionMode.DEPLOYMENT, ExecutionMode.DEPLOYMENT,
                "local", null, null, Map.of("object", "old")).withDesiredReplicas(1));
    }

    static ManagedDeploymentProvider provider() {
        ManagedDeploymentProvider provider = mock(ManagedDeploymentProvider.class);
        when(provider.backendId()).thenReturn("local");
        return provider;
    }

    static DeploymentProviderResolver resolver(ManagedDeploymentProvider provider) {
        return new DeploymentProviderResolver(List.of(provider), new DeploymentProperties(null));
    }

    static BigDecimal cpu(String cores) {
        return new BigDecimal(cores);
    }

    private static BigDecimal limitOf(FunctionSpec spec) {
        return spec.resources().limits().cpu();
    }
}
