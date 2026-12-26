package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "get", mixinStandardHelpOptions = true,
        description = "Get the CPU limit of a function and how many replicas run with it.")
public class FnCpuGetCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    FnCpuCommand parent;

    @Parameters(index = "0", description = "Function name")
    String name;

    @Override
    public void run() {
        ControlPlaneClient client = parent.parent.root.controlPlaneClient();
        if (!client.capabilities().cpu()) {
            throw new IllegalStateException("CPU control is not supported by this control-plane build");
        }
        System.out.println(new HttpJson().toJson(client.getCpu(name)));
    }
}
