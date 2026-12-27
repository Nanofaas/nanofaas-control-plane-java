# Metriche, passo 4 (i moduli leggono da un solo posto): piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** `concurrency-control`, `autoscaler` e `p2p-discovery` leggono le metriche dal modulo comune, con una sola definizione di aumento, frequenza e tempo medio, che distingue «zero» da «non lo so».

**Architettura:** `:metrics-api` offre `MetricReadings`: un modulo chiede alcune metriche per nome e riceve una lettura di quel momento, per tutte le funzioni. Conserva la lettura precedente e chiede alla nuova che cosa è successo nel frattempo. Il modulo non tiene più contatori per funzione.

**Spec:** `docs/superpowers/specs/2026-12-26-metrics-core-design.md`, passo 4, sezioni Interfacce, Regole 2-4 e 9, Verifica; `2026-12-26-metrics-inventory.md`, Calcoli ripetuti.

**Base:** ramo `feat/metrics-readers`, nato da `refactor/quality-indicators` in entrambi i repository.

## Vincoli

- Stesse letture, stesse decisioni di oggi. Le sole differenze ammesse sono le scelte 2 e 3 qui sotto.
- Ciò che Prometheus mostra non cambia, in nessun profilo. Nessuna impostazione nuova, nessuna dipendenza nuova.
- Coda e richieste in corso restano letture dirette (Regola 9).
- `:metrics-api` non dipende da nulla: solo tipi del JDK.
- Per ogni attività: test che fallisce, codice, suite del modulo con `-PcontrolPlaneModules=all`, commit locale. In Java, analisi d'impatto GitNexus prima di modificare un simbolo.
- Push, pull request e unioni solo con la tua conferma.

## Scelte che precisano o cambiano la spec

1. **I moduli leggono sul momento, non dalla storia del passo 2.** La spec prevedeva la storia e accettava fino a 5 secondi di ritardo. Ci sono due motivi in più per non farlo: il periodo dei moduli è configurabile, e in Rust una prova documentata usa 250 ms; inoltre la storia scarta le letture in ritardo di oltre 0,75 s, quindi su una macchina carica l'autoscaler si fermerebbe proprio quando serve. La storia resta per le righe HTTP. `recent()` ed `every()` escono dalla spec.
2. **L'autoscaler non riduce le repliche se una metrica è sconosciuta.** Oggi la prima lettura delle richieste al secondo vale 0: dopo un riavvio del control plane, una funzione con 5 repliche e 20 richieste in corso scende a 1 (provato). La regola nuova è quella dell'HPA di Kubernetes: con una metrica sconosciuta non si riduce, si può aumentare se un'altra metrica lo chiede. *Aggiunto dopo la revisione finale:* le richieste sconosciute fanno partire anche l'attesa di 60 s prima di ridurre, perché i chiamanti possono tornare dopo il secondo ciclo.
3. **`ADAPTIVE_PER_POD` parte un ciclo dopo.** Oggi il primo intervallo è la media dall'avvio. Con la definizione comune la prima lettura non dice nulla e il limite resta fermo per un ciclo (5 s).
4. **Si legge dal registro Micrometer, non da quello di Prometheus.** Così le decisioni restano corrette anche con `management.prometheus.metrics.export.enabled=false`. Un solo lettore per la storia e per i moduli: `PrometheusExport.read` sparisce.
5. **Un solo elenco di nomi.** `MetricReader` elenca i nomi esposti (`function_latency_ms_seconds_count`), gli stessi che il modulo poi legge e che si usano in `nanofaas.metrics.keep`. Finora usava quelli interni di Micrometer.
6. **La memoria del nodo resta in `p2p-discovery`:** un solo produttore e un solo lettore, spostarla aggiungerebbe metriche che nessun altro chiede.
7. **In Rust cambia il calcolo, non la fonte.** `metric_snapshot` legge già i contatori da un solo posto, legati alla versione della funzione. La lettura per nome da parte dei moduli arriverà con il primo che ne ha bisogno, cioè lo scaling verticale. `p2p-discovery` in Rust non cambia: misura la CPU del cgroup, che è diversa da `system_cpu_usage`.

## Casi facili da sbagliare, ognuno con un test

- **Riavvio del control plane sotto carico:** le repliche non scendono al primo ciclo (attività 4 e 7).
- **Funzione cancellata e ricreata con lo stesso nome:** l'intervallo a cavallo è sconosciuto e lo stato del controllore riparte (attività 1 e 3).
- **Esportazione verso Prometheus spenta, o metrica nascosta:** le decisioni non cambiano (attività 2 e 3).
- **Nessuna richiesta nell'intervallo:** la frequenza è 0 e il tempo medio è sconosciuto. L'autoscaler può ridurre, i limiti di concorrenza restano fermi (attività 1, 3 e 4).
- **Funzione registrata tra due letture:** sconosciuta al primo ciclo, senza errori per le altre (attività 3 e 4).

## Parte A: Java

### Task 1: Una sola definizione

File: `Series`, `Sample`, `MetricReading`, `MetricReadings` in `:metrics-api`; `MetricHistory` usa le prime due, che oggi contiene; `MetricReadingTest`.

```java
public record Series(String name, Map<String, String> labels) { }          // etichetta vuota = assente
public record Sample(double value, boolean counter) {
    /** Vuoto se manca una delle due, se non è un contatore o se è sceso. */
    public static OptionalDouble increase(Sample earlier, Sample later);
}
public interface MetricReadings { MetricReading now(Set<String> names); }   // nomi esposti
public final class MetricReading {
    public static final MetricReading NONE;
    public MetricReading(long nanos, Map<String, Long> generations, Map<Series, Sample> samples);
    public Long generation(String function);                                // null se non registrata
    /** Somma delle serie con quelle etichette; vuoto se non ce ne sono o se una non è un numero. */
    public OptionalDouble sum(String name, Map<String, String> labels);
    public Interval since(MetricReading earlier, String function);
    public interface Interval {
        OptionalDouble perSecond(String counter);   // 0 se non è successo nulla
        OptionalDouble mean(String timer);          // secondi; vuoto se non è finito nulla
    }
}
```

`nanos` è l'orologio monotono: spostare l'ora non cambia le frequenze.

- [ ] Test: contatore 10 → 25 in 5 s = 3 al secondo; 25 → 25 = 0, non vuoto; prima lettura (`NONE`) → vuoto; versione diversa → vuoto; valore sceso → vuoto; tempo trascorso nullo → vuoto; timer con conteggio +10 e somma +0,2 s → media 0,02; conteggio fermo → media vuota; `sum` di due pool di memoria; `sum` con un `NaN` → vuoto.
- [ ] Codice. `MetricHistory.value` usa `Sample.increase`: una sola definizione anche per le righe HTTP.
- [ ] `./gradlew :metrics-api:test :metrics:test` verde. Commit.

### Task 2: Un solo lettore, dal registro

File: `MeterReadings implements MetricReadings` in `:metrics`; via `PrometheusExport.read` e `MetricSelection.asked`; `MetricHistoryConfiguration`, `MetricsProfileConfiguration`, `MetricReader`.

`MeterReadings(MeterRegistry registry, Supplier<Map<String, Long>> generations)`. Legge le versioni prima e dopo i valori: una funzione cambiata nel mezzo resta senza versione, quindi sconosciuta. I nomi richiesti dai moduli si aggiungono a quelli di `keep` nel costruttore di `PrometheusExport`, che continua a decidere che cosa registrare e che cosa nascondere.

- [ ] Test: i casi di `read` in `PrometheusExportTest` passano a `MeterReadingsTest` senza cambiare i valori attesi; contatori, gauge, timer (`_count`, `_sum`, `_max`), timer delle attività in corso; un registro `SimpleMeterRegistry` dà gli stessi valori di quello Prometheus.
- [ ] Test sull'applicazione, profilo `soak`, dopo un'invocazione: ogni serie del testo di Prometheus, esclusi `_bucket`, è uguale a quella letta per nome.
- [ ] Codice, suite di `:metrics` e `:control-plane`. Commit.

### Task 3: `concurrency-control`

File: `ConcurrencyGovernor`, `AdaptivePerPodConcurrencyController`, `AdaptiveConcurrencyState`, `BudgetedConcurrencyController`, `SojournConcurrencyController`, `ConcurrencyControlCoordinator`, `ConcurrencyControlConfiguration`; si cancella `LatencyIntervals`.

Il governatore legge una volta per ciclo e tiene la lettura precedente. I controllori ricevono il tempo medio e la frequenza già calcolati, in millisecondi e al secondo, invece di totali e orologio. Se cambia la versione di una funzione, il governatore azzera lo stato dei controllori come oggi.

- [ ] Prima, il confronto: vecchie classi copiate nello scratchpad, sequenze casuali di letture (traffico, pause, cancellazioni, ricreazioni, cicli di durata diversa) e stessi limiti decisi per `ADAPTIVE_PER_POD`, `BUDGETED` e `SOJOURN`. Unica differenza ammessa: la scelta 3.
- [ ] Test: `MeasuredWhileHiddenTest` anche con esportazione Prometheus spenta; funzione ricreata → stato nuovo; funzione senza lettura → limite fermo e le altre governate.
- [ ] Codice, suite del modulo, confronto su almeno 100.000 sequenze. Commit.

### Task 4: `autoscaler`

File: `ScalingMetricsReader`, `ScalingDecisionCalculator`, `ScalingDecision`, `InternalScaler`, `AutoscalerConfiguration`.

`ScalingMetricsReader.refresh()` legge una volta all'inizio del ciclo; `readMetric` restituisce `OptionalDouble`. `ScalingDecision` dice se mancava una metrica (`incomplete`).

- [ ] Test, rosso prima: 5 repliche, `rps`, primo ciclo con 20 richieste in corso → nessun cambio. Al secondo ciclo la decisione è quella di oggi.
- [ ] Test: `rps` sconosciuta e `queue_depth` che chiede 8 repliche → sale a 8; `rps` sconosciuta e `queue_depth` a 0 → resta ferma; `rps` nota e pari a 0 → riduce; decisione incompleta → la finestra di inattività per scendere a zero riparte e le metriche `function_scaling_*` non cambiano.
- [ ] Confronto vecchio/nuovo sulle stesse sequenze del task 3: differenze solo dove la metrica è sconosciuta. Suite del modulo. Commit.

### Task 5: `p2p-discovery`

File: `NodeInformationCollector`, `P2pService`, `P2pConfiguration`.

- [ ] Test: gli stessi valori di oggi per CPU e heap; metrica mancante o fuori da 0..1 → assente, non zero.
- [ ] `ratio` e `heap` usano `MetricReading.sum`. Suite del modulo. Commit.

### Task 6: Togliere il vecchio e provare davvero

- [ ] Si cancellano `InvocationObservations`, `Metrics.snapshot` e il loro test, dopo aver portato in `MeterReadingsTest` ciò che verificava: leggere non crea metriche e non fa ricomparire quelle di una funzione cancellata.
- [ ] Documentazione: come un modulo legge (`docs/control-plane.md`), la regola della metrica sconosciuta (README dell'autoscaler), spec e ricognizione corrette secondo le scelte.
- [ ] Prova su Docker: funzione con `rps` e 3 repliche sotto carico, riavvio del control plane, repliche campionate ogni secondo. Prima della modifica scendono, dopo no.
- [ ] Costo di una lettura con 1000 funzioni, profili `basic` e `advanced`: meno di 50 ms per ciclo, altrimenti si rivede il task 2.
- [ ] Esposizione identica nei tre profili prima e dopo; suite completa, gruppi della CI, immagine nativa. Commit.

## Parte B: Rust

### Task 7: Stessa definizione, stesse decisioni

File: `metrics.rs` di `nanofaas-core-api`; `scaling_observation.rs`, `scaling_decision.rs`, `worker.rs` dell'autoscaler; `controller.rs` e `api/mod.rs` di `concurrency-control`; `metric_history.rs`.

```rust
/// None quando non si sa: prima lettura, altra versione, contatore sceso, nessun tempo trascorso.
pub fn increase(earlier: f64, later: f64) -> Option<f64>;
pub struct TimerReading { pub generation: u64, pub count: u64, pub total_ms: f64, pub at_ms: i64 }
impl TimerReading {
    pub fn per_second_since(&self, earlier: Option<&Self>) -> Option<f64>;
    pub fn mean_ms_since(&self, earlier: Option<&Self>) -> Option<f64>;
}
```

- [ ] Test: gli stessi casi del task 1; `latency_intervals_match_original_oracle` resta con gli stessi numeri, con `None` al posto di `EMPTY`; i test nuovi dell'autoscaler del task 4.
- [ ] `ScalingObservation::rate`, `latency_interval` e `sample_degradation` usano la definizione comune; `ScalingMetrics.rps` diventa `Option<f64>`; stessa regola della scelta 2.
- [ ] Inventario dei test Java aggiornato, documentazione, corsie della CI dei moduli toccati, stessa prova su Docker del task 6. Commit.

## Chiusura

- [ ] Revisione dell'intero ramo da parte di un revisore indipendente, come nel passo 2, poi una sola passata di correzioni.
- [ ] NanoLab: nessuna modifica prevista, perché i nomi esposti non cambiano; si esegue `test_catalogue_coverage.py` sul ramo per conferma.
- [ ] Commit locali; push e pull request solo dopo la tua conferma.
