# Metriche, passo 1 (registro, livelli e filtro): piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** ogni metrica dichiara il proprio livello dove nasce, e il profilo decide solo che cosa vede Prometheus, mai che cosa ricevono i moduli.

**Architettura:** in Java Micrometer resta il registro. Una metrica si registra se Prometheus deve mostrarla **o** se un modulo dichiara di leggerla; se serve solo a un modulo, viene tolta quando Prometheus legge. In Rust ogni famiglia diventa una dichiarazione accanto a chi la produce, e `management.rs` si limita a scorrere i produttori.

**Spec:** `docs/superpowers/specs/2026-12-26-metrics-core-design.md`, sezioni Profili e Regole 1-2. Inventario: `docs/superpowers/specs/2026-12-26-metrics-inventory.md`.

## Vincoli

- **Ogni profilo mostra le stesse famiglie, con gli stessi tipi ed etichette, di prima.** Si controlla con lo script dell'attività 1, non a occhio.
- In `basic` nessuna registrazione in più per richiesta rispetto a oggi.
- Nessuna dipendenza esterna nuova. In Rust nessuna crate nuova, come chiede `AGENTS.md`: il contratto sta in `nanofaas-core-api`.
- Qui non si fanno letture periodiche, storia e consumi: `MetricReadings`, `recent()` ed `every()` arrivano con il passo 2.
- I nomi nelle dichiarazioni sono quelli di registrazione (`function_latency_ms`, `jvm.gc.pause`), già usati da `management.metrics.enable` in Java e in Rust.
- Per ogni attività: test che fallisce, codice, suite del modulo, commit. In Java, analisi d'impatto GitNexus prima di modificare un simbolo, dopo aver aggiornato l'indice; se il rischio è HIGH o CRITICAL ti avviso.
- Push, pull request e unioni solo con la tua conferma.

## Casi facili da sbagliare, ognuno con un test

- **Metrica spenta ma letta da un modulo:** con `enable.function_latency_ms=false`, `concurrency-control` continua a ricevere conteggi veri (attività 4).
- **Massimo dimenticato:** nascondendo un tempo sparisce anche la sua famiglia `_max` (attività 4).
- **`enable.all=true`:** non è una scelta su una metrica, quindi `basic` resta `basic`. `all=false` nasconde tutto ciò che non è acceso per nome, ma i moduli continuano a leggere (attività 2 e 4).
- **Limite di Spring sulle etichette HTTP:** il nuovo filtro non deve scavalcarlo, altrimenti le serie possono crescere senza limite (attività 4).
- **Modulo esterno che non dichiara nulla:** le sue metriche compaiono da `advanced`, con un solo avviso per nome nei log (attività 4).

## Parte A: Java

### Task 1: Confronto automatico

File: `scripts/metrics_exposition.py`, `scripts/tests/test_metrics_exposition.py`.

- [ ] `capture DIR ETICHETTA -- COMANDO…`: avvia il control plane nei tre profili in parallelo, registra una funzione `EXTERNAL` servita dallo script stesso, invia 20 chiamate sincrone e 5 asincrone e salva `DIR/ETICHETTA-PROFILO.prom`. Fallisce se una chiamata non va a buon fine. Ferma sempre ciò che ha avviato.
- [ ] `diff DIR PRIMA DOPO [--ignore REGEX]`: confronta famiglie, tipi ed etichette, non i valori né i numeri di porta. Elenca ogni differenza ed esce con 1 se ne trova.
- [ ] Test di `diff` su testi brevi: uguali con etichette in ordine diverso; serie in più; tipo cambiato; differenza ignorata.
- [ ] Salvare la situazione di partenza da `main`, con `-PcontrolPlaneModules=all`, in `build/metrics-exposition/` (non versionata). Atteso: 212, 1013 e 1018 serie, a meno delle poche che dipendono dai moduli scelti.

### Task 2: Contratto e regola di scelta

File: `platform/control-plane/core/metrics/api` (`:metrics-api`, package `metricsapi`), `platform/control-plane/core/metrics` (`:metrics`), `settings.gradle`, `gradle/module-contracts.gradle`, `RepositoryModuleDescriptorsTest`.

- [ ] In `:metrics-api`, senza dipendenze:

```java
public enum MetricLevel { BASIC, ADVANCED, SOAK }
public record MetricDeclaration(String name, boolean perFunction, MetricLevel level, MetricLevel histogramFrom) {
    public static MetricDeclaration of(String name, MetricLevel level);
    public static MetricDeclaration perFunction(String name, MetricLevel level);              // solo le serie con etichetta function
    public static MetricDeclaration timer(String name, MetricLevel level, MetricLevel histogramFrom);
}
public interface MetricProducer { List<MetricDeclaration> metrics(); }
public interface MetricReader { Set<String> current(); }
```

- [ ] In `:metrics`, `MetricSelection(MetricLevel profile, Map<String, Boolean> enable, List<MetricProducer>, List<MetricReader>)` con `shown(String name, boolean perFunction)`, `asked(String name)`, `histogram(String name)`, `declared(String name, boolean perFunction)`. `shown` decide in quest'ordine:
  1. l'impostazione `enable` più vicina al nome, togliendo un segmento dopo il punto alla volta, senza considerare `all`;
  2. `all=false`: nascosta;
  3. livello dichiarato, cercato con la stessa regola dei segmenti e prima tra quelli per funzione; se manca vale `ADVANCED`. Si mostra se non supera il profilo.
- [ ] Test: ogni metrica di prova contro i tre profili; `true` e `false` contro ogni profilo; `jvm` che copre `jvm.gc.pause` ma non `jvm_gc_time_fraction`; `sync_queue_depth` globale in `basic` e per funzione da `advanced`; `enable=true` in `basic` senza istogramma; due dichiarazioni diverse della stessa metrica fermano l'avvio e il messaggio la nomina.
- [ ] Grafo: `:metrics-api` non dipende da nessun progetto, `:metrics` solo da `:metrics-api`. Un modulo può usare `:metrics-api`, mai `:metrics`.
- [ ] Verifica: `./gradlew :metrics-api:test :metrics:test verifyModuleContracts` e i test di `tools/build-tests`.

### Task 3: Ogni metrica dichiara il livello

Solo dichiarazioni: il comportamento non cambia ancora. Ogni classe che registra espone una costante `METRICS`; la sua configurazione la pubblica con un `@Bean static MetricProducer`, statico perché il registro nasce dopo.

| Dove | `BASIC` | Livello diverso |
| --- | --- | --- |
| `Metrics` | i nove contatori `function_*_total`, `admitted`, `refused`, `replayed`; `nanofaas.offload` | `function_latency_ms`, `function_e2e_latency_ms`: `BASIC`, istogramma `ADVANCED`. `function_init_duration_ms`, `function_queue_wait_ms`, `function_completion_latency_ms`: `ADVANCED` entrambi |
| `WorkloadMetricNames` | `function_queue_depth`, `function_inFlight`, `function_dispatchable_backlog` | `function_effective_concurrency`: `ADVANCED` |
| `SchedulerConfiguration` | `scheduler_pending`, `_claimed`, `_submitting`, `_delayed`, `_active`, `_switch_total` | `scheduler_switch_duration`: `BASIC`, istogramma `ADVANCED` |
| `ExecutionStore`, `IdempotencyStore` | le quattro esistenti | |
| `ReplicaSnapshotMeters`, `DeploymentWakeUpCoordinator`, `DeploymentWakeUpGate`, `DispatchConnectionPool`, `GcMetricsConfiguration`, `JfrGcMetrics` | tutte | |
| `SoakMetricsConfiguration` | | le cinque: `SOAK` |
| `MetricsProfileConfiguration` | `nanofaas_metrics_profile_info` e le librerie: `jvm`, `process`, `system`, `disk`, `http.server`, `reactor.netty`, `executor`, `logback`, `application` | |
| `sync-queue` | `sync_queue_depth`, `sync_queue_capacity` globali | le stesse due per funzione, più `admitted`, `rejected`, `rejected_by_reason`: `ADVANCED` |
| `autoscaler` | le quattro `function_scaling_*` | `gateway_service_target_load`: `ADVANCED` |
| `concurrency-control` | | `function_target_inflight_per_pod`, `function_concurrency_controller_mode`: `ADVANCED` |
| `runtime-config` | | le tre `controlplane_runtime_config_*`: `ADVANCED` |
| `p2p-discovery`, `offload` | le tre `p2p_*`; le quattro `nanofaas_oneshot_*` | |

- [ ] Lettori, come `@Bean static MetricReader`: `concurrency-control` legge `function_latency_ms` e `function_e2e_latency_ms`; `autoscaler` `function_dispatch_total`; `p2p-discovery` `system.cpu.usage`, `process.cpu.usage`, `jvm.memory.used`, `jvm.memory.max`.
- [ ] Test Spring nell'app: con tutti i moduli della build, una funzione registrata e chiamata, **ogni metrica presente nel registro è dichiarata**. Il messaggio elenca quelle mancanti.
- [ ] Le metriche create solo al primo uso (offload, one-shot, `scheduler_switch_total`, `p2p_peer_rtt_ms`, JFR) si controllano nei test già esistenti di chi le registra.
- [ ] Test: `function_dispatch_total`, `function_inFlight` e `function_queue_depth` sono `BASIC`, perché l'HPA le legge da Prometheus.
- [ ] Verifica: `./gradlew :control-plane:test :execution-runtime:test -PcontrolPlaneModules=all --no-parallel` e le suite dei sei moduli toccati.

### Task 4: Il filtro

File: `MetricsProfileConfiguration`, nuovo `PrometheusExport` nello stesso package, `SoakMetricsConfiguration` e i loro test.

- [ ] `PrometheusExport implements MeterFilter`, con `@Order(-1)` per precedere il filtro delle proprietà di Spring:

| Mostrata | Letta da un modulo | Risposta |
| --- | --- | --- |
| sì | – | `NEUTRAL`: gli altri filtri, compreso il limite sulle etichette, restano attivi |
| no | no | `DENY`: non si registra e non costa nulla, come oggi in `basic` |
| no | sì | `ACCEPT`, e il nome esportato entra tra quelli nascosti |

- [ ] Il nome esportato si ricava con `PrometheusNamingConvention`; per tempi e distribuzioni si aggiunge anche quello con `_max`. `configure` attiva l'istogramma quando `histogram(name)`.
- [ ] Un bean `PrometheusRegistry` al posto di quello di Spring ridefinisce `scrape(PrometheusScrapeRequest)` e `scrape(Predicate, PrometheusScrapeRequest)`, da cui passano tutte le letture, e toglie le famiglie nascoste. Per `GaugeSnapshot` toglie le singole serie, così `sync_queue_depth` globale resta anche se quella per funzione è nascosta.
- [ ] Spariscono i tre elenchi, la condizione su `sync_queue_` e `@ConditionalOnProperty` di `SoakMetricsConfiguration`. Resta l'errore sui profili sconosciuti.
- [ ] Un avviso per ogni nome registrato e non dichiarato, una volta sola.
- [ ] Test con un vero `PrometheusMeterRegistry`: in `basic` un lettore chiede `function_target_inflight_per_pod`, legge 3 e il testo non la contiene; lo stesso con `enable=false`, `_max` compreso; metrica nascosta e non letta assente dal registro; `http.server.requests` ancora soggetta al limite.
- [ ] Test Spring in `concurrency-control`: con `enable.function_latency_ms=false`, dopo una chiamata `InvocationObservations.snapshot` ha conteggio 1 e il testo esportato non contiene la metrica. Oggi fallisce.
- [ ] Il nuovo test sulle dichiarazioni sostituisce `everyMeterAControlLoopReadsSurvivesBasic`. Gli altri casi di `MetricsProfileConfigurationTest` e `SoakMetricsConfigurationTest` restano, adattati.
- [ ] Verifica: suite dell'app con tutti i moduli, poi `diff` con la situazione di partenza: nessuna differenza nei tre profili.

### Task 5: Avviso per l'HPA

File: `MetricsProfileConfiguration`, o una classe accanto se supera una ventina di righe.

- [ ] Un `FunctionRegistrationListener`: se la funzione usa la strategia `HPA` con una metrica `queue_depth`, `in_flight` o `rps`, e la famiglia corrispondente non è mostrata, scrive un avviso con funzione, metrica e impostazione da togliere. Non rifiuta la funzione.
- [ ] Test: avviso con `enable.function_inFlight=false` e metrica `in_flight`; nessuno con strategia `INTERNAL`, con sola `cpu` o con la metrica visibile.

### Task 6: Documentazione e chiusura Java

- [ ] `docs/observability.md`: livelli, precedenza dell'impostazione esplicita, tabella dei profili completa; le metriche `soak` del control plane sono cinque, non nove. `docs/control-plane.md`: come un modulo dichiara e legge metriche. `docs/recipes.md`: nelle immagini native il profilo `soak` non va più scelto alla compilazione.
- [ ] `./gradlew build`, `test --no-parallel` con tutti i moduli e con nessuno, `scripts/tests`, `verify-java-selection.py`, e `test_catalogue_coverage.py` di NanoLab su questo ramo.
- [ ] Immagine nativa: `capture` con `soak` mostra le cinque metriche anche se compilata senza quel profilo.
- [ ] Analisi GitNexus delle modifiche, revisione finale con contesto nuovo. **Mi fermo per la conferma** di push, pull request e unione.

## Parte B: Rust

### Task 7: Famiglie e scelta

File: `core/core-api/src/metrics.rs`, `app/src/shared/prometheus.rs`, `core/config/config.rs`, `http_server.rs`.

- [ ] In `nanofaas-core-api`: `enum Level { Basic, Advanced, Soak }` e `struct Family { meter, name, help, kind, level, per_function: Option<Level>, histogram_from: Option<Level> }`, costanti accanto a chi le produce. `meter` è il nome Java.
- [ ] `Exposition`, unico punto che scrive il testo: riceve profilo ed `enable`, scrive intestazione e valori solo se la famiglia è mostrata, con le stesse regole dell'attività 2.
- [ ] Si cancellano `retain_enabled`, `DOTTED_FAMILIES` e la ricerca per suffissi in `allows`, che servivano a indovinare il nome Java. `HttpServerMetrics` chiede alla stessa regola se deve registrare.
- [ ] Test: gli stessi casi dell'attività 2, con gli stessi nomi e risultati.

### Task 8: I produttori lasciano `management.rs`

- [ ] `trait MetricSource { fn collect(…, &mut Exposition) }`, asincrono perché quello di `p2p-discovery` attende un lock. L'elenco si compone all'avvio in `AppState`; `management.rs` lo scorre e non nomina più nessun modulo.
- [ ] Un commit per gruppo: core e pool; tempi e contatori delle funzioni; scheduler e coda sincrona; autoscaler; `concurrency-control`; `runtime-config`; p2p e one-shot, che sostituiscono `management_router_with_metrics`; `soak`.
- [ ] Dopo ogni gruppo, i test esistenti sul testo esportato passano senza modifiche.
- [ ] Test: due famiglie con lo stesso nome tra i produttori composti fanno fallire la suite.

### Task 9: Tempi dettagliati e HPA

- [ ] `FunctionTimers::new(wall_ms, detailed, histogram)`: i tre tempi aggiuntivi si conservano se almeno uno è mostrato, i bucket solo da `advanced`. `CapacityRegistry` e la coda ricevono i due valori invece del profilo.
- [ ] Test: in `basic` con `enable.function_queue_wait_ms=true` compaiono conteggio e somma, senza bucket; con `basic` semplice non si conserva nulla in più.
- [ ] Lo stesso avviso per l'HPA dell'attività 5, con gli stessi casi.

### Task 10: Chiusura Rust

- [ ] `diff` con la situazione di partenza Rust: nessuna differenza. `diff` tra Java e Rust nei tre profili: solo le famiglie di JVM, `executor_*`, Netty interne e `system_cpu_usage`.
- [ ] Le stesse impostazioni `enable` (accesa in `basic`, spenta in `advanced`, `all=false`) danno lo stesso elenco in Java e in Rust.
- [ ] Documentazione (`observability-progress.md`, corrispondenza dei test Java), controlli di architettura e suite complete del repository.
- [ ] Revisione finale con contesto nuovo. **Mi fermo per la conferma** di push, pull request e unione.
