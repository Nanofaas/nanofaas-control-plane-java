package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.http.ManagedDeploymentClient;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.ArgGroup;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.math.BigDecimal;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "set", mixinStandardHelpOptions = true,
        description = "Change the CPU and memory limits of a function without restarting its replicas."
                + " The one left out stays as it is.")
public class FnResourcesSetCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    FnResourcesCommand parent;

    @Parameters(index = "0", description = "Function name")
    String name;

    @ArgGroup(exclusive = false, multiplicity = "1")
    Limits limits;

    static class Limits {
        @Option(names = "--cpu", description = "CPU limit in cores, for example 1.5")
        BigDecimal cpu;

        @Option(names = "--memory", description = "Memory limit in MiB, for example 512")
        Integer memoryMiB;
    }

    @Override
    public void run() {
        var client = new ManagedDeploymentClient(parent.parent.root.controlPlaneClient());
        if (!client.capabilities().resources()) {
            throw new IllegalStateException("resource control is not supported by this control-plane build");
        }
        System.out.println(new HttpJson().toJson(client.setResources(name, limits.cpu, limits.memoryMiB)));
    }
}
