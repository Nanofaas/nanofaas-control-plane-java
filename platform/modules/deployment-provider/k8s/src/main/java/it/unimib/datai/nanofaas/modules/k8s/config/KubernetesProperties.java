package it.unimib.datai.nanofaas.modules.k8s.config;

import io.fabric8.kubernetes.api.model.PodSecurityContext;
import io.fabric8.kubernetes.api.model.PodSecurityContextBuilder;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "nanofaas.k8s")
public record KubernetesProperties(
        String namespace,
        String imagePullPolicy,
        boolean appArmor
) {
    public KubernetesProperties(String namespace) {
        this(namespace, null);
    }

    public KubernetesProperties(String namespace, String imagePullPolicy) {
        this(namespace, imagePullPolicy, false);
    }

    public PodSecurityContext podSecurityContext() {
        var context = new PodSecurityContextBuilder()
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile();
        if (appArmor) {
            context.withNewAppArmorProfile().withType("RuntimeDefault").endAppArmorProfile();
        }
        return context.build();
    }

    @ConstructorBinding
    public KubernetesProperties {
        if (imagePullPolicy == null || imagePullPolicy.isBlank()) {
            imagePullPolicy = "Always";
        }
        if (!java.util.Set.of("Always", "IfNotPresent", "Never").contains(imagePullPolicy)) {
            throw new IllegalArgumentException("nanofaas.k8s.image-pull-policy must be Always, IfNotPresent or Never, got "
                    + imagePullPolicy);
        }
    }
}
