package it.unimib.datai.nanofaas.controlplane.api;

import it.unimib.datai.nanofaas.controlplane.config.MetricHistoryProperties;
import it.unimib.datai.nanofaas.metrics.FunctionUsageProducer;
import it.unimib.datai.nanofaas.metrics.MetricHistory;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebInputException;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.regex.Pattern;

/** The recent past of the metrics listed in {@code nanofaas.metrics.keep}, as rows. */
@RestController
@RegisterReflectionForBinding(MetricsResponse.class)
public class MetricsController {
    private static final int MAX_NAMES = 20;
    private static final Pattern DURATION = Pattern.compile("(\\d{1,6})([sm])");

    private final MetricHistory history;
    private final MetricHistoryProperties settings;

    public MetricsController(MetricHistory history, MetricHistoryProperties settings) {
        this.history = history;
        this.settings = settings;
    }

    /** Every parameter that is not {@code name}, {@code period} or {@code step} is a label. */
    @GetMapping("/v1/metrics")
    public MetricsResponse metrics(@RequestParam MultiValueMap<String, String> query) {
        List<String> names = names(query);
        Map<String, String> labels = labels(query);
        Duration period = duration("period", labels.remove("period"), MetricHistory.KEPT);
        Duration step = duration("step", labels.remove("step"), MetricHistory.USAGE_TICK);
        boolean usage = names.stream().anyMatch(FunctionUsageProducer.NAMES::contains);
        long tick = (usage ? MetricHistory.USAGE_TICK : MetricHistory.TICK).toSeconds();
        if (step.isZero() || step.toSeconds() % tick != 0) {
            throw new ServerWebInputException("step must be a multiple of " + tick + "s"
                    + (usage ? ", how often the usage of functions is read" : ""));
        }
        if (period.compareTo(step) < 0 || period.compareTo(MetricHistory.KEPT) > 0) {
            throw new ServerWebInputException("period must be from one step to " + MetricHistory.KEPT.toMinutes() + "m");
        }
        return rows(names, Map.copyOf(labels), period, step);
    }

    private List<String> names(MultiValueMap<String, String> query) {
        List<String> names = query.getOrDefault("name", List.of());
        if (names.isEmpty() || names.size() > MAX_NAMES || names.contains(null)) {
            throw new ServerWebInputException("name must be given from 1 to " + MAX_NAMES + " times");
        }
        for (String name : names) {
            if (!settings.keep().contains(name)) {
                throw new ServerWebInputException(name + " is not kept: add it to nanofaas.metrics.keep");
            }
        }
        return names;
    }

    /** The parameters other than {@code name}, still with the period and the step. */
    private static Map<String, String> labels(MultiValueMap<String, String> query) {
        var labels = new HashMap<String, String>();
        query.forEach((label, values) -> {
            if (label.equals("name")) {
                return;
            }
            if (values.size() > 1) {
                throw new ServerWebInputException(label + " is given more than once");
            }
            labels.put(label, values.getFirst() == null ? "" : values.getFirst());
        });
        return labels;
    }

    private MetricsResponse rows(List<String> names, Map<String, String> labels, Duration period, Duration step) {
        try {
            return new MetricsResponse(labels, names,
                    history.rows(names, labels, period, step).stream().map(MetricsResponse.Row::from).toList());
        } catch (NoSuchElementException none) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, none.getMessage(), none);
        } catch (IllegalArgumentException ambiguous) {
            throw new ServerWebInputException(ambiguous.getMessage(), null, ambiguous);
        }
    }

    private static Duration duration(String name, String value, Duration otherwise) {
        if (value == null) {
            return otherwise;
        }
        var parts = DURATION.matcher(value);
        if (!parts.matches()) {
            throw new ServerWebInputException(name + " must be a number of seconds or minutes, such as 15s or 10m");
        }
        long amount = Long.parseLong(parts.group(1));
        return parts.group(2).equals("s") ? Duration.ofSeconds(amount) : Duration.ofMinutes(amount);
    }
}
