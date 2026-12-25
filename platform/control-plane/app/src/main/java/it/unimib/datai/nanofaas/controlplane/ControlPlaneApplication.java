package it.unimib.datai.nanofaas.controlplane;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.ImportRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.config.CaffeineRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.config.NettyEpollRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.config.ProcessorMetricsRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.config.InvocationLifecycleRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.registry.catalog.FunctionCatalogRuntimeHints;
import it.unimib.datai.nanofaas.controlplane.registry.FunctionDefaults;

@SpringBootApplication
@ConfigurationPropertiesScan
@EnableConfigurationProperties(FunctionDefaults.class)
@ImportRuntimeHints({CaffeineRuntimeHints.class, ProcessorMetricsRuntimeHints.class, FunctionCatalogRuntimeHints.class,
        InvocationLifecycleRuntimeHints.class, NettyEpollRuntimeHints.class})
public class ControlPlaneApplication {

    // A replaced replica keeps its name and may get another address. The JVM would hand the readiness
    // probe the old one for 30 s, and "unknown" for 10 s to a name asked too early. Resolving again is
    // cheap: Docker and the nodes answer from their own resolver.
    static {
        java.security.Security.setProperty("networkaddress.cache.ttl", "0");
        java.security.Security.setProperty("networkaddress.cache.negative.ttl", "0");
    }

    public static void main(String[] args) {
        SpringApplication.run(ControlPlaneApplication.class, args);
    }

}
