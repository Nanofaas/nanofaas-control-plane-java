# Metriche, passo 3 (consumi su Podman, containerd e Kubernetes): piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** CPU e memoria delle funzioni si leggono su ogni provider, con lo stesso significato e gli stessi nomi che hanno già su Docker.

**Architettura:** ogni provider risponde al contratto che esiste già, `FunctionUsageSource`: una misura per replica, con l'istante in cui è stata presa. Il produttore comune usa quell'istante per ricavare il valore alla scadenza dei 15 secondi, perché il kubelet misura quando vuole lui. Nessuna metrica, impostazione o rotta nuova; nel chart c'è un permesso facoltativo.

**Spec:** `docs/superpowers/specs/2026-12-26-metrics-core-design.md`, sezioni Regole, Provider, Rischi, Verifica.

**Base:** `main` in tutti i repository. Rami: `feat/usage` in `containerd-java`, `feat/metrics-providers` negli altri.

## Vincoli

- Le sei metriche dei consumi e il corpo di `GET /v1/metrics` non cambiano forma. Su Docker i valori restano quelli di oggi.
- Una misura esiste solo se ha lo stesso significato ovunque: CPU accumulata, memoria del cgroup meno `inactive_file`.
- Una replica in esecuzione non misurata rende sconosciuta la somma, con il motivo; mai zero.
- Un provider o un nodo bloccato non ritarda le altre funzioni né le invocazioni.
- La lettura prudente della memoria che precede una riduzione del limite (`memoryUsageBytes`) non cambia.
- Nessuna dipendenza nuova, a parte `containerd-java` 0.29.0.
- Per ogni attività: test che fallisce, codice, suite del modulo con `-PcontrolPlaneModules=all`, commit locale. In Java, analisi d'impatto GitNexus prima di modificare un simbolo.
- Push, pull request, unioni e pubblicazione su Maven Central solo con la tua conferma.

## Che cosa ho provato prima di scrivere

In una VM usa e getta, ora eliminata: Podman 4.9.3 e k3s 1.37.

| Domanda della spec | Risposta |
| --- | --- |
| La memoria di `podman stats` comprende la cache? | No, ma conta solo la memoria anonima: 53,4 MB dove il cgroup, tolta la cache liberabile, dice 56,6. Non è la stessa misura |
| Il certificato del kubelet è verificabile? | Su k3s sì: è firmato dalla CA che il pod ha già, e vale per l'indirizzo del nodo |
| Basta `get` su `nodes/metrics`? | Sì, da un pod e in 6-9 ms. Senza permesso: 403 |
| Il client Kubernetes di Java può chiamare il kubelet? | Sì, con lo stesso token e la stessa CA |
| Quanto è vecchia la misura del kubelet? | Fino a 19 secondi: si aggiorna ogni 11-20. Vale per tutte le sue rotte |

L'ultima riga conta più delle altre. Una replica con un carico che cambia ogni 40 secondi, per cinque minuti e mezzo, errore in punti percentuali di una CPU:

| Come si ricava una riga | 15 s: mediana, 90%, massimo | 30 s | Righe vuote a 15 s |
| --- | --- | --- | --- |
| ultima misura disponibile, come dice la spec | 10, 29, 61 | 9, 24, 31 | 9% |
| interpolando tra le misure attorno alla scadenza | 3, 7, 11 | 1, 5, 6 | nessuna |

## Scelte che precisano o cambiano la spec

1. **Si interpola, invece di usare l'ultima misura.** Il contatore di CPU alla scadenza si ricava dalle due misure che la circondano; lo stesso vale per la memoria. **Conseguenza:** su Kubernetes la misura successiva arriva dopo, quindi le righe che contengono CPU o memoria finiscono da 15 a 30 secondi prima delle altre. Nessuna riga già letta cambia. L'alternativa è lasciare la regola della spec e consigliare righe da 60 secondi, che però sbagliano ancora di 4 punti in mediana e 13 al 90%.
2. **Una regola sola per tutti.** Una misura entro 0,75 s dalla scadenza vale come misura della scadenza: è il caso di Docker, Podman e containerd, che restano senza ritardo. Una lettura di Docker più lenta, che oggi dà `null`, viene interpolata.
3. **Dopo 30 secondi senza una misura la scadenza è sconosciuta** (`null`), e il log lo dice una volta per funzione.
4. **Podman si legge dal cgroup, non da `podman stats`.** `podman container inspect` dà il percorso, poi si leggono tre file. Il numero è esatto e costa meno: `podman stats` richiede un processo per container a ogni lettura, qui solo alla prima. Non funziona se Podman è su un'altra macchina, come `podman machine` sul Mac: non disponibile, con il motivo.
5. **Nessuna opzione per saltare la verifica del certificato del kubelet**, perché il control plane gli manda il proprio token. Sui cluster dove il kubelet usa un certificato autofirmato, come quelli creati da `kubeadm` senza `serverTLSBootstrap`, il consumo è non disponibile e il motivo lo spiega.
6. **Il permesso nel chart è spento** (`rbac.nodeMetrics: false`), perché vale per l'intero cluster. NanoLab lo accende.
7. **Porta 10250 fissa.** Leggerla dal nodo richiederebbe un altro permesso.

## Casi che la spec non nomina, ognuno con un test

- **Un nodo spento o irraggiungibile:** solo le funzioni che hanno repliche lì sono sconosciute; le altre rispondono subito (attività 5 e 9).
- **Replica sostituita con lo stesso nome,** come fanno Podman e containerd: il suo consumo conta per intero, non come differenza dal container precedente (attività 3, 4 e 8).
- **Replica riavviata tra due misure:** il contatore scende e non si interpola tra il vecchio e il nuovo valore (attività 2 e 7).
- **Orologio del nodo diverso da quello del control plane:** di pochi secondi, i valori restano; di molto, `null` e mai un aumento negativo (attività 2 e 7).
- **Pod in avvio, non ancora misurato dal kubelet, o in chiusura:** il primo rende sconosciuta la somma, il secondo non conta tra le repliche (attività 5 e 9).

## Parte A: libreria

### Task 1: `containerd-java` 0.29.0

File: `ContainerUsage.java` (nuovo), `spi/Containers.java`, `internal/ContainersServiceImpl.java`, `internal/TasksServiceImpl.java`, README, versione in `build.gradle.kts`.

```java
/** What a running container has used. Its CPU time starts again from zero with its process. */
public record ContainerUsage(Instant measuredAt, Duration cpuTime, long memoryBytes, long inactiveFileBytes) { }
ContainerUsage usage(String id);   // in Containers
```

- [ ] Test, come quelli di `memoryUsage`, su un messaggio `io.containerd.cgroups.v2.Metrics`: CPU campo 2.1 in microsecondi, memoria 4.32, `inactive_file` 4.13, istante da `Metric.timestamp`. `inactive_file` assente vale 0, perché protobuf omette gli zeri; CPU o memoria assenti, cgroup v1 e metrica di un altro container sono errori.
- [ ] `memoryUsage` resta com'è e usa la stessa chiamata.
- [ ] Prova in `ContainerLifecycleIT`: CPU e memoria coincidono con `cpu.stat` e `memory.current` del container.
- [ ] Build in un container Linux (sul Mac serve un disco che distingua le maiuscole). Commit.
- [ ] **Conferma** per pull request, unione ed etichetta `v0.29.0`, che pubblica su Maven Central. Intanto la parte B usa la libreria costruita dai sorgenti con `scripts/bootstrap-containerd-dependencies.sh`.

## Parte B: Java

### Task 2: Il valore alla scadenza

File: `UsageTimeline` (nuovo), `FunctionUsageProducer`, `MetricHistory`, `MetricSampler` in `:metrics`; `MetricHistoryConfiguration`.

```java
/** What a function had used at a given moment, from measurements taken around it. */
final class UsageTimeline {
    record Total(double cpuSeconds, double memoryBytes, double memoryMaxBytes, int replicas) { }
    void add(Instant tick, List<ReplicaUsage> replicas);   // one complete reading, asked at tick
    Optional<Total> at(Instant tick);                      // empty until it is known
}
// FunctionUsageProducer
/** @param known what became known, by tick  @param awaited the oldest tick each series still waits for */
public record Reading(Map<Long, Map<Series, Sample>> known, Map<Series, Long> awaited) { }
public Reading read(long tick);
// MetricHistory
public synchronized void complete(Map<Long, Map<Series, Sample>> known, Map<Series, Long> awaited);
```

Regole di `UsageTimeline`: per ogni replica si conservano le misure con la CPU già accumulata, cioè un valore che scende conta per intero; il valore a un istante è la misura entro `MetricHistory.LATE`, altrimenti la retta tra la precedente e la successiva; una replica sparita tiene l'ultimo valore; le misure più vecchie di quella che precede la prima scadenza in attesa si scartano.

- [ ] Test di `UsageTimeline`, con misure scritte a mano:
  - misure a −3 s (CPU 10) e +12 s (CPU 25) → alla scadenza 13; prima della seconda misura, vuoto;
  - misura a +0,3 s → quel valore, subito; a +3 s con una precedente → interpolata, subito; a +3 s senza una precedente → sconosciuto;
  - 100, poi 2 dopo un riavvio, poi 5 → l'accumulato è 100, 102, 105 e non scende mai;
  - due repliche misurate in istanti diversi → la somma è alla stessa scadenza;
  - replica sparita tra due scadenze → il totale non scende; replica nuova → conta per intero;
  - misure in anticipo o in ritardo di 5 s per l'orologio del nodo → nessun aumento negativo.
- [ ] Test del produttore: una lettura fallita rende sconosciuta la sua scadenza e non quella precedente ancora in attesa; dopo 30 s la scadenza in attesa diventa sconosciuta, con un solo avviso; Prometheus riceve sempre l'ultimo totale misurato, come oggi; i limiti si registrano subito.
- [ ] Test della storia: con una scadenza in attesa, le righe che chiedono CPU o memoria di quella funzione finiscono prima e quelle con altre colonne no; quando il valore arriva compaiono nuove righe e quelle già lette restano uguali; `complete` su un istante uscito dalla storia non ha effetto.
- [ ] I test di oggi per Docker restano verdi senza modifiche ai valori attesi, tranne quello sulla lettura in ritardo (scelta 2).
- [ ] Codice, suite di `:metrics` e dell'app, commit.

### Task 3: Podman

File: `CgroupUsage` (nuovo) e `CliContainerRuntimeAdapter` in `:container-deployment-provider`.

Produce: `static ReplicaUsage CgroupUsage.read(Path cgroup, String replicaId) throws IOException`, da `cpu.stat` (`usage_usec`), `memory.current` e `memory.stat` (`inactive_file`).

- [ ] Test di `CgroupUsage` su una cartella con i file veri raccolti nella prova: CPU 0,270801 s, memoria 120909824 − 64839680. File mancante o senza una delle voci: errore che nomina il file.
- [ ] Test dell'adattatore: quando `context inspect` non dà un indirizzo di Docker, chiede `container inspect --format '{{.Id}} {{.State.CgroupPath}}'` una sola volta per container; se i file non ci sono più lo richiede una volta, e un ID diverso è una replica diversa; `removeContainer` dimentica il percorso.
- [ ] Test dei motivi: Docker con contesto `ssh://` mantiene quello di oggi; percorso assente su questa macchina: «Podman runs on another machine or uses version 1 of cgroups».
- [ ] Codice, suite del modulo, commit.

### Task 4: containerd

File: `ContainerdRuntimeAdapter`, `build.gradle`, `scripts/containerd/dependencies.env`, `docs/deployment-containerd.md`, i doppi di prova del modulo.

- [ ] Test: `usage` dà CPU in secondi, `memoryBytes` meno `inactiveFileBytes` e mai negativo, istante della libreria. L'ID della replica è nome più PID del processo, da `inspect`, perché il nome si riusa. Errore del demone: motivo, non zero.
- [ ] Codice, suite del modulo, commit. Prima di aprire la pull request la versione deve essere su Maven Central.

### Task 5: Kubernetes

File: `KubeletUsageReader` (nuovo, nel pacchetto `deployment`), `KubernetesManagedDeploymentProvider implements FunctionUsageSource`.

```java
final class KubeletUsageReader {
    KubeletUsageReader(KubernetesClient client, String namespace, UnaryOperator<String> kubeletUrl);   // da hostIP
    FunctionUsage usage(String functionName, Duration timeout);
}
```

Una fotografia vale 5 secondi ed è condivisa da tutte le funzioni della stessa scadenza: un elenco dei pod `app=nanofaas` con `resourceVersion=0` e una richiesta asincrona per ogni nodo che ne ospita. Ogni funzione aspetta solo i propri nodi. Le richieste passano da `client.getHttpClient()`, che ha già token e CA. Un nodo ancora in attesa non viene interrogato di nuovo.

- [ ] Test con il server finto di Fabric8 e un kubelet finto:
  - tre funzioni su due nodi: un elenco e due richieste in tutto; di nuovo dopo 15 s;
  - si leggono solo le righe con `container="function"` e il namespace giusto, compreso l'istante in millisecondi; un container aggiunto da altri non conta;
  - contano i pod in fase `Running` e non in chiusura; uno assente dalla risposta: `PARTIAL` e motivo; nessun pod: disponibile e vuoto;
  - un nodo che non risponde: le funzioni dell'altro nodo rispondono entro 0,75 s;
  - 401 e 403: il motivo nomina `get` su `nodes/metrics` e `rbac.nodeMetrics`; certificato di un'altra CA: il motivo lo dice e il token non viene inviato; elenco dei pod rifiutato: motivo;
  - `hostIP` IPv6 tra parentesi quadre.
- [ ] Codice, suite del modulo, commit.

### Task 6: Prova reale, documenti e revisione

File: `scripts/function_usage_check.py` e il suo test; `docs/observability.md`, `docs/k8s.md`, `docs/deployment-containerd.md`, il commento di `MetricSampler`.

- [ ] Lo script non cerca più il container: la funzione risponde a ogni invocazione con i dati del proprio cgroup, quindi funziona con qualunque provider e `--runtime` sparisce. Aspetta le righe al più 60 s dopo l'ultima scadenza. Tolleranze uguali per tutti e invariate: 5% sulla CPU, 10% sulla memoria. Se un provider non ci sta, mi fermo e lo riporto: non allargo la tolleranza.
- [ ] Verde su Docker (API e riga di comando), Podman 4.9 e 5 senza privilegi, containerd senza privilegi, k3s. Su k3s due volte: come processo e **in un pod con il solo permesso del chart**. VM usa e getta, una alla volta.
- [ ] Su k3s per dieci minuti con carico variabile: quante righe `null` e quale errore, da confrontare con la tabella qui sopra.
- [ ] Costo di una lettura con 100 repliche per provider: sotto 0,75 s, altrimenti lo riporto. Con la configurazione predefinita nessuna chiamata al provider.
- [ ] Documenti: tabella dei provider con che cosa serve a ciascuno; su Kubernetes, permesso, ritardo delle righe e `step=30s` consigliato per stimare modelli.
- [ ] Eseguibile nativo con ciascun provider. Tutte le composizioni di moduli della CI. Revisione indipendente della parte Java.

## Parte C: Rust

### Task 7: Il valore alla scadenza

File: `core/execution-runtime/src/usage.rs` (`ReplicaUsage` acquista `at: SystemTime`), `core/observability/{usage_timeline,function_usage,metric_history,metric_sampler}.rs`, `docker_engine.rs`.

- [ ] Stessi casi e stessi nomi di test dell'attività 2. Per Docker `at` è l'istante in cui arriva la risposta.

### Task 8: Podman e containerd

File: `cgroup_usage.rs` (nuovo) e `cli_container.rs`; `crates/containerd/src/task.rs`; `containerd_usage.rs` (nuovo) nel modulo containerd; `catalog_coordinator.rs` (`usage`).

- [ ] Podman: stessi casi dell'attività 3.
- [ ] `Task::usage(&self, client, timeout) -> Result<TaskUsage, TaskError>`, con gli stessi campi e casi dell'attività 1.
- [ ] `ContainerdDriver::usage(&self, objects, max_bytes, deadline) -> FunctionUsage`: solo i tentativi `Published`, al più 16 insieme, l'ID della replica è quello del tentativo. Test con repliche in avvio e in chiusura, e con una che non risponde.

### Task 9: Kubernetes

File: `kubelet_usage.rs` (nuovo), `kubernetes_client.rs`, `kubernetes_provider.rs`; `managed.rs` dell'app.

- [ ] Stessi casi dell'attività 5. Il client di ogni nodo ha indirizzo proprio ma CA e credenziali di quello esistente, compreso il rinnovo del token: test con un token cambiato tra due letture. Si scarta quando il nodo non ospita più repliche.

### Task 10: Parità, documenti e revisione

- [ ] `function_usage_check.py` verde con Docker, Podman, containerd e k3s in container locali: `AGENTS.md` vieta le VM. Stessa richiesta a Java e Rust: stesse righe, `null` e motivi.
- [ ] Controllo di architettura, mappa dei test Java, corsie della CI in locale. Revisione indipendente della parte Rust. La pull request segue quella Java, con il riferimento al nuovo commit.

## Parte D: piattaforma e NanoLab

### Task 11: Chart e `bom.yaml`

File in `Nanofaas/nanofaas`: `deploy/helm/nanofaas/templates/node-metrics-rbac.yaml`, `values.yaml`, `values.schema.json`, README; `bom.yaml`.

- [ ] `rbac.nodeMetrics: false`. Se vero, `ClusterRole` e `ClusterRoleBinding` con il solo `get` su `nodes/metrics`, con lo stesso schema di nomi di `p2p-image-inventory-rbac.yaml`. Test con `helm template`: spento non cambia nulla; acceso aggiunge solo quei due oggetti.
- [ ] `bom.yaml` ai nuovi commit di Java e Rust, controlli della piattaforma.

### Task 12: NanoLab

File: `metrics/catalogue.py`, `tasks/components/helm.py`, i loro test, riferimento alla piattaforma.

- [ ] `k8s-deployment-provider` e `containerd-deployment-provider` passano a `_function_usage_queries`; il commento che dice «gli altri non misurano ancora» sparisce.
- [ ] I valori di Helm accendono `rbac.nodeMetrics` insieme al profilo `advanced`. Ogni piano che raccoglie metriche su k3s o containerd deve usare `advanced`: una metrica richiesta e assente fa fallire la raccolta. Un test lo verifica.
- [ ] Uno scenario k3s vero e breve: i consumi arrivano nella raccolta.

## Alla fine

Mi fermo prima di push, pull request, pubblicazione e unioni. Ordine di unione: `containerd-java`, Java, Rust, piattaforma, NanoLab. Restano fuori: stima dei modelli, scaling verticale, Podman su un'altra macchina, kubelet con certificato autofirmato.
