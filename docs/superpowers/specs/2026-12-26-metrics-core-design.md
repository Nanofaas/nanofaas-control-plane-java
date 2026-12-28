# Un solo posto per le metriche: `core/metrics`

Stato: **approvato**. La sezione [Profili](#profili) e il passo 5 vengono dalla [ricognizione delle metriche esposte oggi](2026-12-26-metrics-inventory.md). Data: 26 dicembre 2026.

## Obiettivo e motivo

Mettere ordine nelle metriche della piattaforma: un solo posto dove chi misura pubblica e chi ha bisogno di un numero lo legge, distinguendo «zero» da «non lo so». Vale per tutte le metriche: funzioni, code, repliche, nodo, control plane e moduli.

Il primo uso nuovo è raccogliere CPU e memoria delle funzioni insieme al carico, per stimare modelli di prestazione. Il secondo sarà lo scaling verticale.

Oggi, nel codice Java:

- **Lo stesso calcolo è ripetuto.** `autoscaler` e `concurrency-control` tengono ognuno le proprie letture precedenti per ricavare frequenze e tempi medi, e restituiscono 0 anche quando il dato manca.
- **Le decisioni dipendono dall'esportazione.** Il profilo `basic` elimina alcune metriche alla registrazione. In passato `concurrency-control` ha deciso su valori a zero per questo motivo.
- **Il consumo delle funzioni non c'è.** La CPU usata non si legge mai, la memoria solo quando si abbassa un limite.
- **Java e Rust si comportano in modo diverso.** `management.metrics.enable.<nome>=false` in Rust nasconde la metrica solo a Prometheus; in Java la elimina alla registrazione, quindi la toglie anche ai moduli.

In Rust manca un registro: quasi tutto il testo per Prometheus nasce in `core/http/management.rs`, che conosce i moduli per nome.

**Riuscita:** un modulo nuovo pubblica e legge metriche senza modificare `core/metrics`; cambiare ciò che Prometheus mostra non cambia nessuna decisione del control plane; con una sola richiesta HTTP si ottengono, per una funzione, carico, tempi, CPU, memoria e limiti degli stessi intervalli.

## Approcci considerati

- **A. Registro esistente più un progetto obbligatorio del core. Scelto.** In Java il registro resta Micrometer; in Rust si crea l'equivalente. `core/metrics` aggiunge letture periodiche, storia breve e contratto comune.
- **B. Registro nostro, uguale nei due linguaggi.** Più uniforme, ma riscrive ogni registrazione Java e tocca il percorso di ogni richiesta.
- **C. Modulo opzionale.** Obbliga ogni lettore a gestire il caso «non installato». Il motivo per preferirlo era il costo di letture inutili, che la regola 1 elimina.
- **D. Usare Prometheus.** La piattaforma dipenderebbe da un server esterno per decidere.

## Struttura

```
produttori ──pubblicano──▶ registro ──▶ core/metrics ──▶ lettori
```

| Dove | Cosa |
| --- | --- |
| `core/metrics/api` (`:metrics-api`) | contratto per i lettori |
| `core/metrics` (`:metrics`) | letture periodiche, storia, produttori comuni (consumi delle funzioni, nodo) |
| `core/deployment-api` | `FunctionUsageSource`: ciò che ogni provider risponde sui consumi |
| provider | la lettura vera, su Docker, Podman, containerd e Kubernetes |
| moduli | pubblicano le proprie metriche e leggono quelle degli altri |

Come `execution-runtime`, i due progetti sono presenti in ogni build e non hanno `module.properties`. In Rust il contratto sta in `nanofaas-core-api`; una crate `core/metrics` nasce solo al passo 2, con le letture periodiche. `core/metrics` non conosce nessun modulo per nome.

**Il provider è il produttore dei numeri grezzi.** Un unico produttore comune interroga quello attivo, somma le repliche e pubblica con un solo nome e una sola definizione. Un provider nuovo implementa soltanto `FunctionUsageSource`.

**Lettori previsti:** Prometheus, `concurrency-control`, `autoscaler`, `p2p-discovery`, la richiesta HTTP e, in futuro, lo scaling verticale. Un modulo può essere produttore e lettore.

## Interfacce

```java
// :metrics-api
interface MetricReadings { MetricReading now(Set<String> names); }
final class MetricReading {
    Long generation(String function);
    OptionalDouble sum(String name, Map<String, String> labels);
    Interval since(MetricReading earlier, String function);   // perSecond(contatore), mean(timer)
}

// ogni lettore dichiara che cosa gli serve
interface MetricReader { Set<String> current(); }

// :deployment-provider-api
interface FunctionUsageSource { FunctionUsage usage(String functionName, Duration timeout); }
record FunctionUsage(Status status, String reasonCode, List<ReplicaUsage> replicas) { }   // AVAILABLE, PARTIAL, UNAVAILABLE
record ReplicaUsage(String replicaId, Instant at, double cpuSeconds, long memoryBytes) { }
```

`:metrics-api` contiene anche le definizioni comuni, cioè aumento, frequenza al secondo e tempo medio tra due letture. **I moduli leggono sul momento, non dalla storia** (deciso al passo 4): il loro periodo è configurabile, e la storia scarta le letture in ritardo proprio quando la macchina è carica. La storia serve alle righe HTTP. Un valore sconosciuto è vuoto, e un modulo che ne ha bisogno per decidere lascia le cose come stanno: l'autoscaler non toglie repliche. I nomi sono quelli che si vedono su `/actuator/prometheus`, uguali in Java e Rust.

**Metriche nuove**, con etichetta `function`:

| Nome | Significato |
| --- | --- |
| `function_cpu_seconds_total` | CPU usata, somma delle repliche |
| `function_memory_working_set_bytes` | memoria, somma delle repliche |
| `function_memory_working_set_max_bytes` | memoria della replica che ne usa di più |
| `function_replicas_measured` | repliche comprese nella misura |
| `function_cpu_limit_cores`, `function_memory_limit_bytes` | limiti in vigore per replica |

Una metrica di consumo esiste solo se **tutti** i provider la danno con lo stesso significato. La memoria è sempre quella in uso **senza la cache dei file che il kernel può liberare**, come in Kubernetes e in NanoLab. Il controllo che precede la riduzione di un limite resta quello prudente di oggi, con la cache.

**Righe per i modelli:**

```
GET /v1/metrics?name=function_success_total&name=function_cpu_seconds_total&function=word-stats&period=10m&step=15s

{"labels": {"function": "word-stats"},
 "names": ["function_success_total", "function_cpu_seconds_total"],
 "rows": [
   {"from": "14:05:00Z", "to": "14:05:15Z", "generation": 7, "configurationChanged": false, "values": [178, 8.9]},
   {"from": "14:05:15Z", "to": "14:05:30Z", "generation": 7, "configurationChanged": true,  "values": [181, null]}]}
```

(Orari abbreviati nell'esempio.) Per un contatore il valore è l'aumento nell'intervallo, per gli altri è l'ultima lettura. `null` significa «non lo so». `step` vale 15 secondi se omesso; un valore più breve è ammesso solo se tra i nomi non ci sono consumi, altrimenti la risposta è 400.

Si possono chiedere solo metriche con storia: quelle da conservare per questo uso si elencano in `nanofaas.metrics.keep`, vuoto in partenza. Una metrica non conservata dà 400 e il messaggio nomina l'impostazione.

**Istogrammi e percentili.** `core/metrics` non li calcola e non ne conserva la storia. Gli intervalli li conta chi registra il tempo, a ogni evento: Micrometer in Java, i timer già esistenti in Rust. I percentili li ricava Prometheus. Nella storia vanno solo conteggio e somma, da cui si ottiene la media dell'intervallo: è ciò che usano oggi `autoscaler` e `concurrency-control`. L'unico percentile usato per decidere è in `offload`: il p99 della durata dei propri cicli one-shot, che resta lì. Se un lettore avrà bisogno di un p95, si aggiungerà con pochi intervalli scelti per quello scopo, non con i 69 dell'esportazione.

## Regole

1. **Si legge solo ciò che qualcuno chiede.** Senza lettori non partono letture periodiche e non si conserva storia. Una metrica che costa si registra se almeno un lettore la chiede.
2. **Prometheus è un lettore.** Il profilo e `management.metrics.enable` decidono che cosa mostra, mai che cosa ricevono gli altri. Il filtro agisce sul testo esportato, in Java come già in Rust per `enable`. Ciò che è registrato per un altro lettore non compare se il profilo non lo prevede. I dettagli sono in [Profili](#profili).
3. **Zero e «non lo so» sono diversi.** Se manca anche una sola replica nella lettura, la somma di quell'istante è mancante, non parziale, e sono `null` le due righe che la usano. Così un aumento non finisce mai nell'intervallo sbagliato.
4. **Mai differenze tra versioni diverse della funzione.** Se nell'intervallo cambiano i limiti, la riga è segnata con `configurationChanged` e chi stima la scarta.
5. **Una replica riavviata riparte da zero:** il produttore comune somma gli aumenti replica per replica, quindi il totale non scende mai.
6. **Un provider lento non blocca nessuno.** Lo interroga solo il modulo, con un tempo massimo e una lettura alla volta; i lettori ricevono l'ultimo valore con la sua età.
7. **Due periodi, uguali per tutti i provider.** Le metriche interne si leggono al periodo più breve chiesto, di norma 5 secondi. I consumi si leggono **ogni 15 secondi ovunque**: è la risoluzione con cui li calcola Kubernetes, e leggerli più spesso solo su Docker darebbe dati non confrontabili.
8. **La memoria ha un tetto:** 10 minuti di storia e 5000 serie, circa 10 MB stimati. Oltre il tetto le serie nuove risultano mancanti e si scrive un avviso.
9. **Coda e richieste in corso restano letture dirette**, come oggi.

## Profili

Restano tre, ognuno comprende il precedente: `basic` (predefinito), `advanced`, `soak`. Dal passo 5 `soak` mostra le stesse metriche di `advanced`. Restano fissati all'avvio. Cambia il modo in cui si decide chi ne fa parte.

**Ogni metrica dichiara il proprio livello dove viene pubblicata**, non in un elenco centrale:

```java
// :metrics-api. Un MetricProducer per ogni produttore
record MetricDeclaration(String name, boolean perFunction, MetricLevel level, MetricLevel histogramFrom) { }   // histogramFrom null = mai istogramma

List.of(MetricDeclaration.of("function_target_inflight_per_pod", ADVANCED),
        MetricDeclaration.timer("function_latency_ms", BASIC, ADVANCED));
```

Se la stessa metrica ha un livello diverso per la serie globale e per quella di una funzione, come `sync_queue_depth`, si dichiara due volte, con e senza etichetta `function`. Per le librerie (JVM, Netty, HTTP, processo) dichiara il core, per prefisso.

Che cosa mostra Prometheus:

1. le metriche dichiarate al livello del profilo o sotto;
2. più quelle accese con `management.metrics.enable.<nome>=true`;
3. meno quelle spente con `=false`.

`enable.all=true` non cambia nulla, perché non riguarda una metrica precisa; `all=false` nasconde tutto ciò che non è acceso per nome.

In Java una metrica si registra se Prometheus la mostra o se un modulo dichiara di leggerla. Se serve solo al modulo, viene tolta quando Prometheus legge. In `basic` il costo per richiesta resta quello di oggi.

**L'impostazione esplicita vince sul profilo, in entrambi i versi.** Così si può avere `basic` con in più la sola CPU delle funzioni, senza gli istogrammi di `advanced`. Oggi non è possibile.

**Una metrica non dichiarata non entra in `basic`**: compare da `advanced`, e un test fallisce finché non viene dichiarata.

**I consumi delle funzioni** sono di livello `advanced`, perché costano una lettura dal provider.

**Le tre metriche lette dall'HPA** (`function_dispatch_total`, `function_inFlight`, `function_queue_depth`) sono l'unico caso in cui ciò che si mostra decide qualcosa, perché l'HPA sta fuori dal control plane. Un test le vincola a `basic`; se vengono spente a mano e si registra una funzione con HPA, il control plane scrive un avviso.

## Provider

Tutti rispondono la stessa cosa: **secondi di CPU accumulati** e **memoria senza la cache liberabile**, con l'istante della misura.

| Provider | CPU | Memoria |
| --- | --- | --- |
| Docker via API | `cpu_stats.cpu_usage.total_usage` | `usage` meno `inactive_file` |
| Docker a riga di comando | come sopra, dall'API dello stesso Docker | come sopra |
| Podman | `cpu.stat` del cgroup | `memory.current` meno `inactive_file`, dal cgroup |
| containerd | `Tasks.Metrics` | `usage` meno `inactive_file`, da `Tasks.Metrics` |
| Kubernetes | `container_cpu_usage_seconds_total` | `container_memory_working_set_bytes` |

**Docker a riga di comando** è l'adattatore predefinito, ma [`docker stats`](https://docs.docker.com/reference/cli/docker/container/stats/) mostra solo una percentuale e memoria arrotondata. Per i consumi si interroga quindi l'API dello stesso Docker, con il client che il modulo contiene già. L'indirizzo va preso dal contesto attivo del comando, altrimenti si rischia di interrogare un altro Docker. Il resto dell'adattatore non cambia.

**Podman.** [`podman stats`](https://docs.podman.io/en/latest/markdown/podman-stats.1.html) fornisce il tempo di CPU totale, ma provato sulla versione 4.9 conta solo la memoria anonima, che non è la misura degli altri. Si leggono quindi i file del cgroup, il cui percorso è in `podman container inspect`.

**containerd.** `containerd-java` 0.28.0 espone solo la memoria con la cache: serve una versione nuova. In Rust si modifica `crates/containerd`.

**Kubernetes.** Si legge direttamente il kubelet di ogni nodo che ospita repliche, su `/metrics/resource`: [contatore di CPU, memoria e istante della misura](https://github.com/kubernetes/kubernetes/blob/master/pkg/kubelet/metrics/collectors/resource_metrics.go) per ogni container, con una sola chiamata per nodo.

- Il permesso è [`get` su `nodes/metrics`](https://kubernetes.io/docs/reference/access-authn-authz/kubelet-authn-authz/), di sola lettura. Nel chart è facoltativo, come già `rbac.nodeImageInventory`.
- L'indirizzo del nodo è in `status.hostIP` del pod, che il provider può già leggere.
- metrics-server non serve. È stato scartato perché dà una media su una finestra invece di un contatore.
- Provato su k3s 1.37 da un pod: il certificato è firmato dalla CA del cluster e la porta 10250 risponde in meno di 10 ms.
- Il kubelet aggiorna la misura ogni 11-20 secondi. Il valore alla scadenza si ricava interpolando tra le due misure che la circondano, quindi le righe con CPU o memoria arrivano da 15 a 30 secondi dopo ([piano](../plans/2026-12-28-metrics-providers.md), con le misure).

Senza permesso, API o porta raggiungibile, il consumo è non disponibile **con il motivo**, e il carico continua a essere registrato.

## Ordine

Ogni passo si unisce da solo, prima in Java e poi in Rust, e ha un piano proprio.

1. **Registro e filtro.** `core/metrics` con il contratto; il profilo agisce solo su ciò che si esporta. In Rust nasce il registro e le famiglie lasciano `management.rs` una alla volta. I livelli si dichiarano come sono oggi: **ogni profilo mostra esattamente ciò che mostra adesso**.
2. **Consumi su Docker e righe HTTP.** Da qui NanoLab può stimare modelli.
3. **Podman, containerd, Kubernetes.** Richiede una versione di `containerd-java` (**la pubblicazione richiede conferma**) e il permesso nel chart.
4. **Spostare i lettori esistenti** ([piano](../plans/2026-12-27-metrics-readers.md)): `concurrency-control`, poi `autoscaler`, poi `p2p-discovery`. Si cancellano `LatencyIntervals`, le letture precedenti nei due moduli e `InvocationObservations`, che resta senza utilizzatori. Senza questo passo avremmo solo aggiunto un altro posto. Quali calcoli spariscono e quali restano è nella [ricognizione](2026-12-26-metrics-inventory.md#calcoli-ripetuti).
5. **Rivedere i contenuti dei profili**, da solo e per ultimo, perché cambia ciò che gli utenti vedono. Da `basic` escono i tempi e i byte HTTP di Netty (i tempi ripetono `http_server_requests_seconds`, i byte no ma nessuno li legge) e le quattro metriche interne dello scheduler, che NanoLab legge solo con `advanced` o `soak`; `gateway_service_target_load` vi entra, così le regole del chart funzionano con i valori predefiniti. Le cinque metriche di `soak` passano ad `advanced`: `soak` resta come altro nome dello stesso profilo ([piano](../plans/2026-12-27-metrics-profiles-contents.md)). Nessun nome viene eliminato.

## Rischi che restano

- **Picchi non visti.** La memoria massima è la più alta tra le letture, non il vero picco.
- **Repliche che spariscono.** Si perde la CPU usata dopo la loro ultima lettura, al più un periodo.
- **Kubelet in ritardo.** Tra due misure si suppone un consumo costante: con un carico che cambia, una riga da 15 secondi sbaglia di circa 3 punti di CPU in mediana. Senza una misura entro 30 secondi il consumo è `null`.
- **Dati poco vari.** Se carico e limiti non cambiano mai, nessun modello è stimabile: la varietà va creata con le prove.

## Fuori ambito

La stima dei modelli, lo scaling verticale, disco, linguaggio di interrogazione, allarmi e grafici. Anche il tempo di attesa imposto dal limite di CPU: `podman stats` e `/metrics/resource` non lo danno, quindi non avrebbe lo stesso significato ovunque. Restano dove sono la stima d'attesa di `sync-queue`, che serve a ogni richiesta, e le finestre di `forecasting`, che contano arrivi singoli.

## Verifica

- **Unit:** nessun lettore quindi nessuna lettura; replica riavviata, sparita o non letta; cambio di versione e di limiti; provider lento; tetto delle serie; `null` diverso da zero.
- **Filtro:** con `basic`, una metrica avanzata chiesta da un modulo arriva al modulo e non compare in Prometheus. Lo stesso con `management.metrics.enable.<nome>=false`. Questi test sostituiscono l'elenco mantenuto a mano in `MetricsProfileConfigurationTest`.
- **Esportazione:** nomi, tipi ed etichette identici prima e dopo il passo 1, in ogni profilo, e identici tra Java e Rust. È lo stesso confronto della ricognizione, che dura meno di un minuto.
- **Profili:** metrica non dichiarata assente da `basic`; `enable=true` e `=false` contro ogni profilo; le tre metriche dell'HPA in `basic`; avviso quando sono spente.
- **NanoLab:** `test_catalogue_coverage.py` cerca i nomi nel codice Java (`Counter`, `Gauge`, `Timer.builder`). Le metriche nuove devono restare visibili a quel controllo, o va aggiornato insieme.
- **Passo 4:** con la stessa sequenza di letture, vecchio e nuovo calcolo danno le stesse decisioni.
- **Stessa prova per tutti i provider:** una funzione con consumo noto di CPU e memoria su Docker (API e riga di comando), Podman, containerd e k3s. I valori devono coincidere con quelli del cgroup entro una tolleranza unica. Un provider nuovo deve superarla.
- **Costo:** latenza e memoria del control plane senza lettori, prima e dopo.

## Lasciato a chi costruisce

Come applicare il filtro in Java (Micrometer sa già limitare l'esportazione a un elenco di nomi), la struttura del registro in Rust, il tempo massimo e il parallelismo delle letture dai provider.
