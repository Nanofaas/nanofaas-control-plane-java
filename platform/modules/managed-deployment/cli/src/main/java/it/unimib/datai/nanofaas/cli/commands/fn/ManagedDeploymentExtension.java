package it.unimib.datai.nanofaas.cli.commands.fn;

import it.unimib.datai.nanofaas.cli.commands.RootCommand;
import it.unimib.datai.nanofaas.cli.http.ManagedDeploymentClient;
import picocli.CommandLine;

public final class ManagedDeploymentExtension {
    private ManagedDeploymentExtension() {}

    public static void register(CommandLine root) {
        CommandLine fn = root.getSubcommands().get("fn");
        fn.addSubcommand(new FnReplicasCommand());
        fn.addSubcommand(new FnResourcesCommand());
        RootCommand command = root.getCommand();
        command.functionApplier().onManagedReplace((client, name) -> {
            var deployment = new ManagedDeploymentClient(client);
            int replicas = deployment.getReplicas(name).desiredReplicas();
            return () -> deployment.setReplicas(name, replicas);
        });
    }
}
