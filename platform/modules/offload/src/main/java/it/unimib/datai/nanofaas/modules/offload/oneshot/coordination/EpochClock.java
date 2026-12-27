package it.unimib.datai.nanofaas.modules.offload.oneshot.coordination;

import java.time.Instant;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** The clocks of the one-shot code: the wall clock, whether it can be trusted, elapsed time. */
public record EpochClock(Supplier<Instant> wall, BooleanSupplier health, LongSupplier ticks) {
    public EpochClock {
        Objects.requireNonNull(wall);
        Objects.requireNonNull(health);
        Objects.requireNonNull(ticks);
    }

    public EpochClock(Supplier<Instant> wall, BooleanSupplier health) {
        this(wall, health, System::nanoTime);
    }

    public Instant now() {
        return wall.get();
    }

    public boolean healthy() {
        return health.getAsBoolean();
    }

    public long nanos() {
        return ticks.getAsLong();
    }
}
