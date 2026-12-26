package it.unimib.datai.nanofaas.cli.commands.fn;

import picocli.CommandLine.Command;
import picocli.CommandLine.ParentCommand;

@Command(
        name = "resources",
        mixinStandardHelpOptions = true,
        description = "Manage the CPU and memory limits of a running function.",
        subcommands = {
                FnResourcesGetCommand.class,
                FnResourcesSetCommand.class
        }
)
public class FnResourcesCommand {

    @ParentCommand
    FnCommand parent;
}
