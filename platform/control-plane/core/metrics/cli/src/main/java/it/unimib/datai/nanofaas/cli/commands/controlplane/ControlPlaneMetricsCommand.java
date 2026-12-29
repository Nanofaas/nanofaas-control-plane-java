package it.unimib.datai.nanofaas.cli.commands.controlplane;

import it.unimib.datai.nanofaas.cli.http.ControlPlaneClient;
import it.unimib.datai.nanofaas.cli.http.HttpJson;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.ParentCommand;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@SuppressWarnings("java:S106") // CLI product output must go to stdout for pipes/scripts; a logger is wrong here.
@Command(name = "metrics", mixinStandardHelpOptions = true,
        description = "Print the recent past of the metrics listed in nanofaas.metrics.keep.")
public class ControlPlaneMetricsCommand implements Runnable {

    @ParentCommand
    ControlPlaneCommand parent;

    @Option(names = "--name", required = true, description = "Metric, as Prometheus names it. Repeatable.")
    List<String> names;

    @Option(names = "--label", description = "Label the metrics must have, such as function=echo. Repeatable.")
    Map<String, String> labels = new LinkedHashMap<>();

    @Option(names = "--period", description = "How far back to go, such as 5m. Default and maximum: 10m.")
    String period;

    @Option(names = "--step", description = "Length of a row, a multiple of 5s. Default: 15s.")
    String step;

    @Override
    public void run() {
        var query = new ArrayList<String>();
        names.forEach(name -> add(query, "name", name));
        labels.forEach((label, value) -> add(query, label, value));
        add(query, "period", period);
        add(query, "step", step);
        System.out.println(new HttpJson().toJson(
                parent.root.controlPlaneClient().getJson("v1/metrics?" + String.join("&", query))));
    }

    private static void add(List<String> query, String name, String value) {
        if (value != null) {
            query.add(ControlPlaneClient.encodePathSegment(name) + "=" + ControlPlaneClient.encodePathSegment(value));
        }
    }
}
