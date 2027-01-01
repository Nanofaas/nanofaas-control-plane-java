package it.unimib.datai.nanofaas.cli.commands.controlplane.config;

import it.unimib.datai.nanofaas.cli.commands.controlplane.ControlPlaneCommand;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.ControlPlaneHttpException;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

import java.util.function.Function;

@Command(
        name = "config",
        mixinStandardHelpOptions = true,
        description = "Administer control-plane runtime configuration.",
        subcommands = {
                ControlPlaneConfigGetCommand.class,
                ControlPlaneConfigValidateCommand.class,
                ControlPlaneConfigPatchCommand.class
        }
)
public class ControlPlaneConfigCommand {

    @ParentCommand
    ControlPlaneCommand parent;

    @SuppressWarnings("java:S106") // Machine-readable command output.
    void execute(Function<ControlPlaneClient, ?> operation) {
        var client = parent.root.controlPlaneClient();
        if (!client.capabilities().runtimeConfig()) {
            throw new IllegalStateException("Runtime configuration is not supported by this control-plane build");
        }
        try {
            System.out.println(new HttpJson().toJson(operation.apply(client)));
        } catch (ControlPlaneHttpException e) {
            throw RuntimeConfigErrorMapper.map(e);
        }
    }

    public static void register(CommandLine root) {
        ControlPlaneCommand.addSubcommand(root, new ControlPlaneConfigCommand());
    }
}
