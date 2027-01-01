package it.unimib.datai.nanofaas.cli.commands.controlplane.config;

import it.unimib.datai.nanofaas.cli.http.RuntimeConfigClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Parameters;

@Command(name = "get", mixinStandardHelpOptions = true,
        description = "Print runtime configuration for a namespace, or the whole snapshot.")
public class ControlPlaneConfigGetCommand implements Runnable {

    @ParentCommand
    ControlPlaneConfigCommand parent;

    @Parameters(index = "0", arity = "0..1", description = "Runtime-config namespace (omit for the whole snapshot).")
    String namespace;

    @Override
    public void run() {
        parent.execute(client -> namespace == null
                ? RuntimeConfigClient.getRuntimeConfig(client)
                : RuntimeConfigClient.getRuntimeConfig(client, namespace));
    }
}
