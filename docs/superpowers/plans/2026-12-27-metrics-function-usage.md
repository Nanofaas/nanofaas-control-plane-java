# Metriche, passo 2 (storia, righe HTTP e consumi su Docker): piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** con una sola richiesta HTTP si ottengono, per una funzione su Docker, carico, tempi, CPU, memoria e limiti degli stessi intervalli.

**Architettura:** un campionatore legge dal registro, ogni 5 secondi, solo le metriche elencate in `nanofaas.metrics.keep` e le conserva per 10 minuti. Ogni 15 secondi un produttore comune chiede i consumi al provider e li pubblica come metriche normali. `GET /v1/metrics` trasforma la storia in righe.

**Spec:** `docs/superpowers/specs/2026-12-26-metrics-core-design.md`, sezioni Interfacce, Regole 1 e 3-8, Provider (righe Docker), Verifica.

**Base:** ramo `feat/function-usage`, nato da `feat/metrics-registry` in entrambi i repository, o da `main` se il passo 1 è già unito.

## Vincoli

- Con `keep` vuoto e profilo `basic`, cioè la configurazione predefinita: nessun thread, nessuna storia, nessuna chiamata al provider.
- Le famiglie esistenti restano identiche in ogni profilo. Le sole nuove sono le sei dei consumi, da `advanced` e solo per funzioni gestite.
- Nessuna dipendenza esterna nuova.
- Costanti, non impostazioni: 5 s, 15 s, 10 minuti, 5000 serie, 4 s di tempo massimo per i consumi, 4 funzioni alla volta.
- Qui solo Docker, via API e a riga di comando. Podman, containerd e Kubernetes rispondono «non disponibile» con il motivo (passo 3).
- `concurrency-control`, `autoscaler` e `p2p-discovery` non cambiano (passo 4).
- Per ogni attività: test che fallisce, codice, suite del modulo, commit locale. In Java, analisi d'impatto GitNexus prima di modificare un simbolo.
- Push, pull request e unioni solo con la tua conferma.

## Scelte che precisano o cambiano la spec

1. **`MetricReadings`, `recent()` ed `every()` restano al passo 4**, quando il primo modulo li userà. Qui l'unico lettore della storia è la richiesta HTTP.
2. **In Rust nessuna crate nuova:** storia e campionatore stanno in `core/observability/` dell'app, accanto alle sorgenti che leggono. `AGENTS.md` chiede un motivo concreto per una crate, e oggi non c'è.
3. **I nomi sono quelli esposti**, quindi per un tempo si scrive `function_latency_ms_seconds_count` e `..._sum`, sia in `keep` sia nella richiesta.
4. **Ogni parametro diverso da `name`, `period` e `step` è un'etichetta.** Vince la serie che ha esattamente quelle etichette: `sync_queue_depth` senza `function` è il totale, anche se esiste una serie per ogni funzione. In Java il totale è esposto con `function=""`: un'etichetta vuota vale come assente. Se nessuna coincide e per un nome restano più serie, la risposta è 400 e dice quale etichetta aggiungere (per esempio `path`). Nessuna somma nascosta.
5. **Le righe finiscono all'ultimo istante completo:** finché i consumi di un istante non sono arrivati, quell'istante non compare. Così una riga già letta non cambia più.
6. **Lettura dei consumi fallita, vista da Prometheus:** la memoria è `NaN`, `function_replicas_measured` dice quante repliche hanno risposto, la CPU resta all'ultimo totale. Nella storia sono tutte `null`.
7. **Un comando nella CLI**, perché il controllo `verify-cli-api.py` pretende un comando per ogni operazione HTTP: `nanofaas control-plane metrics`.

## Casi facili da sbagliare, ognuno con un test

- **Control plane appena avviato:** le righe partono dalla prima lettura, non da 40 righe vuote (attività 1).
- **Funzione cancellata e ricreata con lo stesso nome:** l'intervallo a cavallo è `null`, mai un aumento negativo (attività 1).
- **Computer sospeso od orologio spostato:** gli istanti saltati sono `null`; se l'orologio torna indietro non si riscrive il passato (attività 1 e 2).
- **Docker bloccato:** le metriche interne si perdono al più per un istante, le invocazioni non aspettano, non si accumulano chiamate (attività 2 e 5).
- **Container riavviato o funzione scalata a zero:** il totale di CPU non scende; con zero repliche la memoria è 0, non `null` (attività 5).

## Parte A: Java

### Task 1: Storia

File: `MetricHistory` in `:metrics`, `MetricHistoryTest`.

Interfaccia, usata dalle attività 2 e 3:

```java
public final class MetricHistory {
    public static final Duration TICK = Duration.ofSeconds(5), USAGE_TICK = Duration.ofSeconds(15), KEPT = Duration.ofMinutes(10);
    public record Series(String name, Map<String, String> labels) { }
    public record Sample(double value, boolean counter) { }
    /** Ciò che rende confrontabili due letture della stessa funzione. */
    public record Configuration(long generation, BigDecimal cpuLimit, Integer memoryLimitMiB) { }
    public record Row(Instant from, Instant to, Long generation, boolean configurationChanged, List<Double> values) { }

    void record(long tick, Map<Series, Sample> samples, Map<String, Configuration> functions);   // istanti crescenti
    public List<Row> rows(List<String> names, Map<String, String> labels, Duration period, Duration step);
}
```

`tick` è `istante / 5 s`. Ogni serie è un vettore circolare di 121 `double`, `NaN` se manca.

- [ ] Test, con letture scritte a mano:
  - contatore 10, 25, 25 → aumenti 15 e 0; gauge → ultima lettura; mai scritto → `null`, diverso da 0;
  - passo di 15 s su letture ogni 5 s: usa solo i due estremi; se ne manca uno la riga è `null`, se manca una lettura in mezzo no;
  - versione diversa ai due estremi → contatori `null` e `configurationChanged`; limiti cambiati in un istante qualsiasi dell'intervallo → `configurationChanged` con i valori presenti;
  - valore che scende con la stessa versione → `null`;
  - `record` con un istante uguale o precedente all'ultimo: ignorato;
  - prima lettura 1 minuto fa e `period` 10 minuti → 4 righe da 15 s;
  - serie numero 5001 → non conservata, un solo avviso; una serie non più scritta da 10 minuti libera il posto;
  - totale e serie per funzione con lo stesso nome: senza `function` si ha il totale, anche se la sua etichetta è vuota;
  - due serie per lo stesso nome e nessuna con esattamente quelle etichette → `IllegalArgumentException` che nomina l'etichetta che le distingue.
- [ ] Codice, suite di `:metrics`, commit.

### Task 2: Campionatore e `nanofaas.metrics.keep`

File: `MetricSampler` in `:metrics`; `PrometheusExport`, `MetricSelection`; `MetricsProfileConfiguration`.

Produce: `Map<MetricHistory.Series, MetricHistory.Sample> PrometheusExport.read(Set<String> names)`.

- [ ] Test di `read`: contatore, gauge e tempo (`_count`, `_sum`, `_max`) con i nomi esposti; una metrica nascosta ma in `keep` c'è, e non compare in `scrape`; i gauge non richiesti non vengono valutati. Il registro filtra per famiglia (`function_success`, senza `_total`): provato, 1,7 ms con 1000 funzioni.
- [ ] Test di `accept`: con `keep=function_latency_ms_seconds_sum` in `basic` e `enable.all=false`, `function_latency_ms` si registra e non si mostra.
- [ ] Test di `MetricSampler(InstantSource, ScheduledExecutorService, …)` con orologio finto: istanti allineati ai multipli di 5 s; istante saltato dopo una pausa; orologio all'indietro senza effetti; un'eccezione in una lettura non ferma le successive.
- [ ] Test di contesto Spring: con `keep` vuoto il bean del campionatore non esiste.
- [ ] Codice, suite, commit.

### Task 3: Righe HTTP e comando

File: `MetricsController` e record di risposta in `controlplane/api`; `openapi/core.yaml`; `clients/cli/.../controlplane/ControlPlaneMetricsCommand`; `scripts/verify-cli-api.py`.

- [ ] Test HTTP: la risposta d'esempio della spec, con orari ISO completi e `null` espliciti; `generation` assente per metriche senza funzione.
- [ ] Test degli errori, tutti 400 con `ApiErrorResponses`: nessun `name` o più di 20; nome non in `keep` (il messaggio nomina `nanofaas.metrics.keep`); `step` non multiplo di 5 s, oppure non di 15 s se c'è un consumo; `period` oltre 10 minuti o minore di `step`; durata diversa da `<intero>s` o `<intero>m`; più serie per un nome. Se nessun nome ha una serie con quelle etichette: 404.
- [ ] Predefiniti: `period=10m`, `step=15s`.
- [ ] CLI: `control-plane metrics --name N… [--label k=v…] [--period 10m] [--step 15s]` stampa la risposta; aggiungere la prova in `verify-cli-api.py`. Hint per l'eseguibile nativo come in `FunctionController`.
- [ ] Suite dell'app e della CLI, `OpenApiRouteCoverageTest`, commit.

### Task 4: Consumi da Docker

File: `FunctionUsageSource`, `FunctionUsage`, `ReplicaUsage` in `:deployment-provider-api`, come nella spec; `ContainerRuntimeAdapter`, `LocalManagedDeploymentProvider`; `DockerJavaContainerRuntimeAdapter`, `CliContainerRuntimeAdapter`.

- [ ] `ContainerRuntimeAdapter.usage(String containerName)` restituisce `ReplicaUsage`; di base lancia `UnsupportedOperationException` con il motivo.
- [ ] API Docker, da `stats?stream=false&one-shot=true` (provato: 2,5 ms): CPU `cpu_stats.cpu_usage.total_usage` in nanosecondi; memoria `usage` meno `stats.inactive_file`, o `stats.total_inactive_file` con cgroup v1; istante `read`. Test su una risposta vera di Docker, su container fermo e su risposta senza memoria: gli ultimi due sono errori, non zero.
- [ ] Riga di comando: alla prima lettura chiede l'indirizzo con `docker context inspect --format '{{.Endpoints.docker.Host}}'`, che rispetta `DOCKER_HOST` e `DOCKER_CONTEXT` (provato), e poi usa la stessa lettura via API. Un indirizzo che non è `unix://` o `tcp://` senza TLS, o un comando che non è Docker: non disponibile con il motivo.
- [ ] `LocalManagedDeploymentProvider implements FunctionUsageSource`: tutte le repliche in esecuzione in parallelo entro `timeout`; `PARTIAL` se ne manca una; se la lettura precedente della funzione è ancora bloccata non ne avvia un'altra.
- [ ] Suite dei tre moduli, commit.

### Task 5: Produttore comune dei consumi

File: `FunctionUsageProducer` in `:metrics`, che ora dipende da `:control-plane-api`; collegamento in `MetricsProfileConfiguration`.

- [ ] Sei metriche, tutte `ADVANCED`, con etichetta `function`: `function_cpu_seconds_total`, `function_memory_working_set_bytes`, `function_memory_working_set_max_bytes`, `function_replicas_measured`, `function_cpu_limit_cores`, `function_memory_limit_bytes`. I limiti vengono da `RegisteredFunction.effectiveSpec()`; se non dichiarati la serie non esiste.
- [ ] Test con un provider finto: somma e massimo delle repliche; replica nuova conta per intero; valore che scende = riavvio, si somma il nuovo valore; replica sparita non fa scendere il totale; `PARTIAL` e `UNAVAILABLE` → `null` nella storia e i numeri della scelta 6 in Prometheus, poi il recupero comprende ciò che era mancato; zero repliche → memoria 0; funzione rimossa → serie rimosse; funzioni `EXTERNAL` ignorate.
- [ ] Test di chi fa partire le letture: nessuna se tutte e sei sono nascoste e assenti da `keep`; basta un `enable=true`, un nome in `keep` o il profilo `advanced`.
- [ ] Test con un provider che non risponde: dopo 4 s l'istante si chiude e il successivo parte regolarmente.
- [ ] `DeclaredMetricsTest` verde con tutti i moduli; suite, commit.

### Task 6: Prova reale, documenti e revisione

File: `scripts/function_usage_check.py` e il suo test; `docs/observability.md`, `docs/control-plane.md`.

- [ ] Lo script registra una funzione che consuma CPU e memoria note, la chiama per un minuto e confronta `/v1/metrics` con `cpu.stat` e `memory.current - inactive_file` del container. Tolleranza: 5% sulla CPU, 10% sulla memoria. Poi cambia i limiti a caldo e controlla `configurationChanged`. Accetta qualsiasi control plane già compilato: servirà uguale per Rust e per i provider del passo 3.
- [ ] Verde con `runtime-adapter=docker` e `docker-java` su Docker Desktop, dove il contesto attivo non è quello predefinito.
- [ ] Costo: con la configurazione predefinita `metrics_exposition.py diff` dà 0 differenze e il numero di thread non cambia; con 100 funzioni e `advanced`, tempo di una lettura completa dei consumi.
- [ ] Eseguibile nativo: `/v1/metrics` risponde e i consumi arrivano.
- [ ] Build predefinita, tutti i moduli e `verify-java-selection.py` per ogni composizione. Revisione indipendente della parte Java.

## Parte B: Rust

### Task 7: Storia, lettura dei valori e campionatore

File: `core/observability/metric_history.rs` e `metric_sampler.rs`; `shared/prometheus.rs`; configurazione `nanofaas.metrics.keep` (`NANOFAAS_METRICS_KEEP`).

- [ ] Stessi casi dei Task 1 e 2, con gli stessi nomi di test. `Exposition` acquista una seconda uscita: i valori delle famiglie richieste, raccolti dalle stesse sorgenti senza interrogare le altre.
- [ ] Il campionatore è un'attività Tokio avviata da `bootstrap/server.rs` solo se serve e fermata con il server.

### Task 8: Righe HTTP e comando

- [ ] Stessi casi del Task 3, stesso corpo e stessi codici di errore; `openapi/core.json`; comando in `crates/cli`; prova in `verify-cli-api.py`.

### Task 9: Consumi da Docker

- [ ] Stessi casi dei Task 4 e 5 in `docker_engine.rs`, `cli_container.rs`, `docker_runtime.rs`, `docker_provider.rs` e in una `MetricSource` `FunctionUsageMetrics`. Il client Rust parla solo con socket Unix: gli altri indirizzi sono non disponibili con il motivo.

### Task 10: Parità, documenti e revisione

- [ ] `function_usage_check.py` verde con API e riga di comando. Stessa richiesta a Java e Rust: stessi nomi, stesse etichette, stessa forma delle righe.
- [ ] Corsie della CI in locale, compresa la composizione containerd in un container Linux; controllo di architettura con i file nuovi; mappa dei test Java. Revisione indipendente della parte Rust.
- [ ] La pull request Rust va aperta dopo l'unione di quella Java: il controllo della CLI in CI è fissato a un commit Java.

## Parte C: NanoLab

### Task 11: Catalogo

- [ ] `test_catalogue_coverage.py` fallisce finché le sei metriche non sono nel catalogo: aggiungerle a `catalogue.py`, su un ramo di `nanolab`. L'uso di `/v1/metrics` per stimare i modelli è un lavoro a parte.

## Alla fine

Mi fermo prima di push, pull request e unioni. Restano fuori: Podman, containerd e Kubernetes (passo 3), spostamento dei lettori (passo 4), contenuti dei profili (passo 5).
