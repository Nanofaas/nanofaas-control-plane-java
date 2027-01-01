package it.unimib.datai.nanofaas.cli.commands.controlplane.config;

import it.unimib.datai.nanofaas.cli.http.RuntimeConfigClient;
import it.unimib.datai.nanofaas.cli.http.RuntimeConfigPatchRequest;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;

@Command(name = "patch", mixinStandardHelpOptions = true,
        description = "Patch a runtime-configuration namespace.")
public class ControlPlaneConfigPatchCommand implements Runnable {

    @ParentCommand
    ControlPlaneConfigCommand parent;

    @Parameters(index = "0", description = "Runtime-config namespace.")
    String namespace;

    @Option(names = {"-f", "--file"}, required = true, description = "Path to values YAML.")
    Path file;

    @Override
    public void run() {
        parent.execute(client -> {
            var input = RuntimeConfigInput.load(file);
            long revision = input.expectedRevision() != null
                    ? input.expectedRevision()
                    : RuntimeConfigClient.getRuntimeConfig(client).revision();
            return RuntimeConfigClient.patchRuntimeConfig(client, namespace,
                    new RuntimeConfigPatchRequest(revision, input.values()));
        });
    }
}
