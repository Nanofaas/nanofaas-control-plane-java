# Metriche esposte oggi: ricognizione

Data: 26 dicembre 2026. Accompagna [Un solo posto per le metriche](2026-12-26-metrics-core-design.md). Fotografa i profili prima del [passo 5](../plans/2026-12-27-metrics-profiles-contents.md), che ne ha cambiato i contenuti.

## Come è stata fatta

Java `bf859ec6a` e Rust `a986c86`, compilati con gli stessi dieci moduli (code, autoscaler, concurrency-control, runtime-config, build-metadata, forecasting, offload, p2p-discovery, provider Docker) e avviati in ciascun profilo. A ognuno una funzione `EXTERNAL`, 20 chiamate sincrone e 5 asincrone, poi la lettura di `/actuator/prometheus`.

**Non esercitate**, quindi note solo dal codice: `function_scaling_*` e `gateway_service_target_load` (serve una funzione gestita), `nanofaas_offload*`, `nanofaas_oneshot_*`, `p2p_*`, `nanofaas_jfr_*` (solo immagine nativa).

## Quanto si espone

| Profilo | Famiglie Java | Serie Java | Famiglie Rust | Serie Rust | Serie per funzione |
| --- | --- | --- | --- | --- | --- |
| `basic` | 117 | 212 | 76 | 121 | 24 |
| `advanced` | 132 | 1013 | 91 | 922 | 752 |
| `soak` | 137 | 1018 | 96 | 927 | 752 |

- **Java e Rust coincidono**: escluse le famiglie che dipendono dalla JVM, da Netty o dal sistema operativo, nomi ed etichette sono identici in tutti i profili.
- **In `basic` 149 serie Java su 212 non sono di nanofaas**: JVM, Netty, HTTP, processo, sistema, log.
- **In `advanced` 690 serie per funzione su 752 sono intervalli di istogrammi.** La sola `function_completion_latency_ms` ne usa 432: sei istogrammi, uno per ogni coppia di percorso ed esito. Con 100 funzioni sono circa 75.000 serie, contro 2.400 in `basic`.

## Famiglie di nanofaas

«Letta da» considera NanoLab e il chart della piattaforma; «–» significa nessuno dei due.

| Gruppo | Famiglie | Da quale profilo | Letta da |
| --- | --- | --- | --- |
| Decisioni dell'HPA | `function_dispatch_total`, `function_inFlight`, `function_queue_depth` | `basic` | **HPA**, chart, NanoLab |
| Esiti | `function_success_total`, `_error_total`, `_timeout_total`, `_queue_rejected_total` | `basic` | chart, NanoLab |
| Esiti | `function_retry_total`, `_enqueue_total`, `_cold_start_total`, `_warm_start_total`, `_admitted_total{path}` | `basic` | NanoLab |
| Esiti | `function_refused_total{path}`, `function_replayed_total{path}` | `basic` | – |
| Tempi | `function_latency_ms`, `function_e2e_latency_ms` (somma e conteggio) | `basic`; istogramma da `advanced` | `concurrency-control`, chart, NanoLab |
| Tempi | `function_queue_wait_ms`, `function_init_duration_ms`, `function_completion_latency_ms` | `advanced` | NanoLab |
| Capacità | `function_dispatchable_backlog` | `basic` | NanoLab |
| Capacità | `function_effective_concurrency`, `function_target_inflight_per_pod` | `advanced` | NanoLab |
| Capacità | `function_concurrency_controller_mode` | `advanced` | – |
| Scaling | `function_scaling_recommended_replicas`, `_desired_replicas`, `_limited`, `_ratio_milli` | `basic` | NanoLab |
| Scaling | `gateway_service_target_load` | `advanced` | chart |
| Coda sincrona | `sync_queue_depth`, `sync_queue_capacity` | globale `basic`, per funzione `advanced` | NanoLab |
| Coda sincrona | `sync_queue_admitted_total`, `_rejected_total`, `_rejected_by_reason_total` | `advanced` | NanoLab |
| Scheduler | `scheduler_active`, `scheduler_switch_total`, `scheduler_switch_duration` | `basic`; istogramma da `advanced` | NanoLab |
| Scheduler | `scheduler_pending`, `_claimed`, `_submitting`, `_delayed` | `basic` | – (NanoLab dal 27 dicembre) |
| Esecuzioni | `execution_store_size`, `execution_in_flight_records`, `idempotency_keys_held`, `idempotency_key_budget_rejections_total` | `basic` | NanoLab |
| Repliche | `replica_snapshot_*` (7 famiglie) | `basic` | NanoLab |
| Repliche | `deployment_wakeup_*`, `deployment_wakeups_in_flight` | `basic` | – |
| Connessioni | `nanofaas_http_pool_*` (5 famiglie) | `basic` | NanoLab |
| Configurazione | `controlplane_runtime_config_*` | `advanced` | – |
| Durata prove | `execution_waiters_retained`, `execution_expiry_queue_depth`, `function_capacity_retired_generations`, `invocation_execution_reservations`, `invocation_canonical_input_bytes` | `soak` | NanoLab |
| Moduli | `nanofaas_offload*`, `nanofaas_oneshot_*`, `p2p_*` | `basic` | NanoLab in parte |
| Informazione | `nanofaas_metrics_profile`, `nanofaas_gc_metrics_source` | `basic` | NanoLab la seconda |

## Calcoli ripetuti

La stessa grandezza ricavata più volte, dentro e fuori dal control plane.

| Grandezza | Dove si calcola oggi | Dopo |
| --- | --- | --- |
| Richieste inviate al secondo | `autoscaler` (tra due letture, 5 s); regola dell'HPA nel chart (1 minuto); regole in stile OpenFaaS nel chart (30 s, su esiti e non su invii) | `autoscaler` usa la definizione comune. L'HPA resta com'è: vede un altro periodo e va documentato |
| Tempo medio e completamenti al secondo | `concurrency-control`, quattro stati separati: `LatencyIntervals` in tre copie e un calcolo proprio in `AdaptivePerPodConcurrencyController` | una definizione comune |
| Invii in una finestra di 30 s | `sync-queue`, `WaitEstimator` | resta: serve a ogni richiesta |
| Arrivi per finestra | `forecasting`, `WindowedForecastSource` | resta: conta arrivi singoli |
| Previsione del carico (Holt) | `forecasting` sugli arrivi, `concurrency-control` sui completamenti | la formula è già in comune; il secondo prende la frequenza dalla definizione comune |
| CPU e memoria del nodo | Micrometer; `p2p-discovery` la cerca per nome e legge la memoria da sé | `p2p-discovery` legge CPU e heap come gli altri moduli; la memoria del nodo resta lì, perché ha un solo lettore |

In Rust gli stessi calcoli sono in `scaling_observation.rs` (autoscaler) e in due punti di `controller.rs` (concurrency-control).

## Metriche che si ripetono

| Coppia | Relazione | Proposta |
| --- | --- | --- |
| `function_e2e_latency_ms` e `function_completion_latency_ms` | registrate insieme, stesso valore; la prima è la somma della seconda su percorso ed esito | tenere entrambe: la prima serve in `basic` e a `concurrency-control` |
| `sync_queue_rejected_total` e `sync_queue_rejected_by_reason_total` | la prima è la somma della seconda | tenere entrambe, si ricava la prima dalla seconda |
| `function_queue_rejected_total` e `function_refused_total{path}` | la prima comprende anche i tentativi ripetuti rifiutati | diverse: documentare |
| `function_enqueue_total` e `function_admitted_total{path}` | la prima conta anche i tentativi ripetuti, la seconda anche chi non passa da una coda | diverse: documentare |
| `sync_queue_depth{function}` e `function_queue_depth` | stesso scheduler; la prima vale zero se la strategia attiva non è quella sincrona | tenere, la seconda è quella da usare |
| `http_server_requests_seconds` e `reactor_netty_http_server_response_time_seconds` | le stesse richieste in ingresso, misurate da Spring e da Netty | la seconda può uscire da `basic` |
| `jvm_gc_collection_*`, `jvm_gc_pause_*`, `nanofaas_jfr_*`; `jvm_gc_time_fraction` e `jvm_gc_overhead` | volute: su immagine nativa alcune mancano | nessuna modifica |

## Problemi del meccanismo dei profili

1. **`basic` è «tutto tranne un elenco».** Una metrica nuova vi entra senza che nessuno lo decida.
2. **Le regole sono sparse.** In Java tre elenchi, una condizione sull'etichetta e una classe a parte per `soak`. In Rust il profilo è consultato in sette punti di `management.rs`, più `capacity.rs` e la coda.
3. **In Java nascondere significa non misurare.** Lo stesso vale per `management.metrics.enable.<nome>=false`.
4. **Non si può aggiungere una sola metrica a `basic`.** Provato: `enable=true` su una metrica di `advanced` non ha effetto, né in Java né in Rust.
5. **L'HPA decide leggendo da Prometheus** tre metriche. Nasconderle ferma lo scaling, e nulla lo segnala.
6. **Regole vuote nel chart.** Le regole in stile OpenFaaS richiedono `gateway_service_target_load`, che è di `advanced`; il chart non imposta il profilo, quindi con i valori predefiniti non producono il carico corrente.
