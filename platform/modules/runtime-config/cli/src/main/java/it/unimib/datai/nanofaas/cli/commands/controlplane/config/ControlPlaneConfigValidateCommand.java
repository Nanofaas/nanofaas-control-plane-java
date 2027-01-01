package it.unimib.datai.nanofaas.cli.commands.controlplane.config;

import it.unimib.datai.nanofaas.cli.http.RuntimeConfigClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;

@Command(name = "validate", mixinStandardHelpOptions = true,
        description = "Validate a runtime-configuration patch for a namespace.")
public class ControlPlaneConfigValidateCommand implements Runnable {

    @ParentCommand
    ControlPlaneConfigCommand parent;

    @Parameters(index = "0", description = "Runtime-config namespace.")
    String namespace;

    @Option(names = {"-f", "--file"}, required = true, description = "Path to values YAML.")
    Path file;

    @Override
    public void run() {
        parent.execute(client -> RuntimeConfigClient.validateRuntimeConfig(
                client, namespace, RuntimeConfigInput.load(file).values()));
    }
}
