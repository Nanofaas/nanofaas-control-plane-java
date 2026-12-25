package it.unimib.datai.nanofaas.cli.commands.fn;

import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

@Command(
        name = "cpu",
        mixinStandardHelpOptions = true,
        description = "Manage the CPU limit of a running function.",
        subcommands = {
                FnCpuGetCommand.class,
                FnCpuSetCommand.class
        }
)
public class FnCpuCommand {

    @ParentCommand
    FnCommand parent;
}
