# Metriche, passo 5 (che cosa mostra ogni profilo): piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** `basic` mostra ciò che serve in produzione: escono le misure interne e i doppioni, entra la metrica senza la quale le regole del chart restano vuote. `advanced` mostra tutto, comprese le cinque metriche che oggi sono solo di `soak`.

**Architettura:** dopo il passo 1 ogni metrica dichiara il proprio livello accanto al codice che la registra. Qui cambiano solo quelle dichiarazioni, uguali in Java e in Rust. Nessuna classe nuova, nessuna impostazione nuova.

**Spec:** `docs/superpowers/specs/2026-12-26-metrics-core-design.md`, sezione Profili e passo 5; `2026-12-26-metrics-inventory.md`.

**Base:** ramo `feat/metrics-profiles`, nato da `feat/metrics-readers` in entrambi i repository.

## Vincoli

- `soak` mostra esattamente ciò che mostra oggi; `advanced` mostra ciò che mostra oggi più le cinque metriche di `soak`.
- Nessun nome, tipo o etichetta cambia e nessuna metrica viene eliminata.
- Le decisioni dei moduli non cambiano: leggono ciò che serve anche se è nascosto (passo 4).
- Java e Rust mostrano le stesse metriche, tolte quelle che dipendono dalla JVM o da Netty.
- Push, pull request e unioni solo con la tua conferma.

## Che cosa cambia

| Metriche | Oggi | Dopo | Perché |
| --- | --- | --- | --- |
| `reactor_netty_http_server_response_time_seconds`, `_data_sent_time_seconds`, `_data_received_time_seconds` | `basic` | `advanced` | Tempi delle stesse richieste già misurate da `http_server_requests_seconds`. Nessuno li legge |
| `reactor_netty_http_server_data_sent_bytes`, `_data_received_bytes` | `basic` | `advanced` | Nessuno li legge |
| `scheduler_pending`, `_claimed`, `_submitting`, `_delayed` | `basic` | `advanced` | Stato interno dello scheduler. La coda di ogni funzione resta in `basic` con `function_queue_depth` |
| `gateway_service_target_load` | `advanced` | `basic` | Tre regole del chart la richiedono, e il chart non imposta il profilo: oggi restano vuote |
| `execution_waiters_retained`, `execution_expiry_queue_depth`, `function_capacity_retired_generations`, `invocation_execution_reservations`, `invocation_canonical_input_bytes` | `soak` | `advanced` | Cinque serie in tutto, qualunque sia il numero di funzioni. Leggono contatori che il control plane tiene già |

Misurato in Java con dieci moduli e una funzione `EXTERNAL`: `basic` passa da 117 a 103 famiglie e da 218 a 187 serie; `advanced` da 132 a 137 famiglie. In più, una serie per ogni metrica di scaling di ogni funzione: di solito una, sulle 24 per funzione di oggi.

## Scelte che precisano la spec

1. **I byte non sono doppioni.** La spec li chiama così, ma Spring misura solo i tempi: con `basic` il volume dei corpi HTTP non si vedrà più. Lo confermo lo stesso, perché nessun lettore lo usa e si riaccende con `--management.metrics.enable.reactor.netty.http.server=true`.
2. **Le quattro metriche dello scheduler ora hanno un lettore.** La spec diceva «nessuno». Dal 27 dicembre NanoLab le raccoglie (#163), ma avvia sempre la piattaforma con `advanced` o `soak`, quindi non perde nulla.
3. **Restano in `basic` le connessioni di Netty** (`reactor_netty_http_server_connections*`): NanoLab le legge e Spring non le misura.
4. **Non si sposta altro.** CPU e memoria delle funzioni restano in `advanced`: sono sei serie per funzione e si possono accendere una alla volta.
5. **`soak` resta un nome valido e mostra le stesse cose di `advanced`.** Toglierlo romperebbe chi lo usa: gli scenari di durata e gli script di misura di NanoLab lo impostano e lo controllano per nome, e l'SDK Java lo usa per accendere `runtime_active_handlers` nelle funzioni. Quella metrica sta in `nanofaas-sdks` e non cambia qui.
6. **Nessun revisore indipendente questa volta.** Sono poche dichiarazioni per server e il confronto automatico di ciò che si espone, prima e dopo, mostra ogni differenza. Se lo vuoi, lo aggiungo.

## Casi facili da sbagliare, ognuno con un test

- **Il gruppo e i suoi membri:** `reactor.netty` resta in `basic` mentre due suoi sottogruppi salgono; le connessioni devono restare visibili (attività 1 e 3).
- **Impostazione esplicita:** `enable.reactor.netty.http.server=true` con `basic` mostra di nuovo le cinque metriche, in entrambi i server (attività 1 e 3).
- **Build senza moduli di coda o senza autoscaler:** le dichiarazioni mancano insieme alle metriche, e l'avvio non ne risente (attività 1).
- **Funzione cancellata:** la sua serie `gateway_service_target_load` sparisce anche in `basic` (attività 1 e 3).

## Attività

### Task 1: Java

File: `MetricsProfileConfiguration` (metriche delle librerie), `SchedulerConfiguration`, `AutoscalerConfiguration`, `SoakMetricsConfiguration`, `MetricLevel`; test `DeclaredMetricsTest`, `EngineWorkloadMetricsTest`.

- [ ] Test, rosso prima, in `DeclaredMetricsTest`, che gira con i moduli scelti dalla build: con `basic` le nove metriche sono nascoste, le connessioni di Netty e `gateway_service_target_load` sono visibili; con `advanced` sono visibili tutte, comprese le cinque di `soak`; `advanced` e `soak` mostrano gli stessi nomi; con l'impostazione esplicita tornano visibili in `basic`.
- [ ] `libraryMetrics` aggiunge `reactor.netty.http.server.data` e `reactor.netty.http.server.response` ad `ADVANCED`; le quattro `scheduler_*` passano ad `ADVANCED`; `gateway_service_target_load` entra nell'elenco `BASIC` dell'autoscaler e `targetLoadLevel` sparisce; le cinque di `SoakMetricsConfiguration` passano ad `ADVANCED`. `MetricLevel.SOAK` resta come nome di profilo, e il commento dice che non ha metriche proprie.
- [ ] `EngineWorkloadMetricsTest` verifica le quattro metriche dello scheduler, quindi usa il profilo `advanced`.
- [ ] Suite del modulo e del control plane. Commit.

### Task 2: Prova sul server vero e documentazione

- [ ] `scripts/metrics_exposition.py`, prima e dopo, dieci moduli: in `basic` spariscono solo le famiglie della tabella; in `advanced` compaiono solo le cinque di `soak`; `soak` è identico.
- [ ] Regole del chart: Prometheus in un contenitore locale, con le regole prese dal chart, legge un control plane in `basic` con una funzione su Docker. Prima della modifica `job:function_current_load:sum` è vuota, dopo ha un valore.
- [ ] `docs/observability.md`: tabella dei profili e delle cinque metriche, elenco di `basic`, come riaccendere le metriche spostate, e una tabella per le coppie che si confondono, come chiedeva la ricognizione: `function_queue_rejected_total` conta anche i tentativi ripetuti, `function_refused_total{path}` no; `function_enqueue_total` conta anche i tentativi ripetuti, `function_admitted_total{path}` anche chi non passa da una coda.
- [ ] Spec e ricognizione corrette secondo le scelte 1 e 2.
- [ ] Suite completa con tutti i moduli, gruppi della CI, immagine nativa. Commit.

### Task 3: Rust

File: `http_server.rs`, `queue_metrics.rs`, `scaling_metrics.rs`, `invocation_metrics.rs`, `metrics.rs` di `nanofaas-core-api`; test in `management.rs`, `observability.rs` e nei moduli; `docs/testing/observability-progress.md`.

- [ ] Test, rosso prima: gli stessi casi del task 1 in `management.rs`.
- [ ] `.level(Level::Advanced)` sulle nove famiglie; `gateway_service_target_load` torna al livello predefinito; le cinque di `soak` passano ad `Advanced`, e i test che le volevano solo in `soak` ora le vogliono fuori da `basic`.
- [ ] Stesso confronto del task 2, più Java contro Rust in `basic`: le sole differenze sono le famiglie di JVM e Netty già elencate nella documentazione.
- [ ] Corsie della CI dei moduli toccati. Commit.

## Chiusura

- [ ] NanoLab: nessuna modifica, perché con `advanced` non pretende le cinque metriche e con `soak` le trova come oggi; si esegue `test_catalogue_coverage.py` sul ramo.
- [ ] Commit locali; push e pull request solo dopo la tua conferma. L'ordine di unione è dopo #450 (Java) e #56 (Rust).
