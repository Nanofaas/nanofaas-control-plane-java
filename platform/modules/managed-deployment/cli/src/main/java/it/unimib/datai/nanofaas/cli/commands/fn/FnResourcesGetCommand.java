package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.http.ManagedDeploymentClient;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "get", mixinStandardHelpOptions = true,
        description = "Get the CPU and memory limits of a function and how many replicas run with them.")
public class FnResourcesGetCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    FnResourcesCommand parent;

    @Parameters(index = "0", description = "Function name")
    String name;

    @Override
    public void run() {
        var client = new ManagedDeploymentClient(parent.parent.root.controlPlaneClient());
        if (!client.capabilities().resources()) {
            throw new IllegalStateException("resource control is not supported by this control-plane build");
        }
        System.out.println(new HttpJson().toJson(client.getResources(name)));
    }
}
