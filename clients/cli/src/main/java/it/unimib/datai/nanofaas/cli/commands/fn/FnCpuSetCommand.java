package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.math.BigDecimal;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "set", mixinStandardHelpOptions = true,
        description = "Change the CPU limit of a function without restarting its replicas.")
public class FnCpuSetCommand implements Runnable {

    @picocli.CommandLine.ParentCommand
    FnCpuCommand parent;

    @Parameters(index = "0", description = "Function name")
    String name;

    @Parameters(index = "1", description = "CPU limit in cores, for example 1.5")
    BigDecimal limit;

    @Override
    public void run() {
        ControlPlaneClient client = parent.parent.root.controlPlaneClient();
        if (!client.capabilities().cpu()) {
            throw new IllegalStateException("CPU control is not supported by this control-plane build");
        }
        System.out.println(new HttpJson().toJson(client.setCpu(name, limit)));
    }
}
