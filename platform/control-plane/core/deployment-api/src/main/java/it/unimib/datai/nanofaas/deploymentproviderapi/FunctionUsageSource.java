package it.unimib.datai.nanofaas.deploymentproviderapi;

import java.time.Duration;

/** Implemented by a deployment backend that can say how much CPU and memory its replicas use. */
public interface FunctionUsageSource {
    /**
     * Reads every running replica and returns within {@code timeout}, with what is known by then. A
     * replica whose previous reading has not ended is not read again. It never throws for a failed
     * reading: the answer says what is missing and why.
     */
    FunctionUsage usage(String functionName, Duration timeout);
}
