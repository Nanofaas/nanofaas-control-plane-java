package it.unimib.datai.nanofaas.modules.runtimeconfig;

import it.unimib.datai.nanofaas.runtimeconfigapi.PreparedRuntimeConfigChange;
import it.unimib.datai.nanofaas.runtimeconfigapi.RuntimeConfigExtension;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerControl;
import it.unimib.datai.nanofaas.executionruntimeapi.SchedulerSelection;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Publishes the engine's active scheduling strategy under the {@code scheduler} runtime
 * config namespace and lets it be hot-switched through {@link SchedulerControl}.
 *
 * The active strategy is changed only by the prepared commit.
 */
public final class SchedulerRuntimeConfigExtension implements RuntimeConfigExtension {
    private static final String STRATEGY_KEY = "strategy";
    private static final String AVAILABLE_KEY = "available";
    private static final String PERSISTENCE_KEY = "persistence";
    /** A switch does not outlive the process: on restart the configured initial strategy wins. */
    private static final String PERSISTENCE = "restart";

    private final SchedulerControl control;

    public SchedulerRuntimeConfigExtension(SchedulerControl control) {
        this.control = Objects.requireNonNull(control, "control must not be null");
    }

    @Override
    public String namespace() {
        return "scheduler";
    }

    @Override
    public Map<String, Object> snapshot() {
        return toSnapshot(control.snapshot());
    }

    @Override
    public List<String> validate(Map<String, Object> patch) {
        List<String> errors = new ArrayList<>();
        if (patch.size() != 1 || !patch.containsKey(STRATEGY_KEY)) {
            errors.add("patch must contain exactly one field: " + STRATEGY_KEY);
            return errors;
        }
        Object value = patch.get(STRATEGY_KEY);
        if (!(value instanceof String target) || target.isBlank()) {
            errors.add(STRATEGY_KEY + " must be a non-blank string");
            return errors;
        }
        if (!control.snapshot().available().contains(target)) {
            errors.add(STRATEGY_KEY + " must be one of the available strategies");
        }
        return errors;
    }

    @Override
    public PreparedRuntimeConfigChange prepare(Map<String, Object> patch) {
        String target = (String) patch.get(STRATEGY_KEY);
        // validate() already refused an unavailable target; switchTo re-checks it anyway.
        SchedulerSelection current = control.snapshot();
        Map<String, Object> snapshotAfterCommit = toSnapshot(
                new SchedulerSelection(target, current.available()));
        return new PreparedRuntimeConfigChange.Publication(snapshotAfterCommit, () -> control.switchTo(target));
    }

    private static Map<String, Object> toSnapshot(SchedulerSelection selection) {
        return Map.of(STRATEGY_KEY, selection.strategy(),
                AVAILABLE_KEY, selection.available(), PERSISTENCE_KEY, PERSISTENCE);
    }
}
