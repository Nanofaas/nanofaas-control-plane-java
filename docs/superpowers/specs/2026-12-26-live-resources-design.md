# CPU e memoria modificabili a caldo con un'unica operazione

Stato: **approvato**. Data: 26 dicembre 2026. Estende e in parte sostituisce [Quota CPU modificabile a caldo](2026-12-25-cpu-quota-resize-design.md): ciò che qui non è citato resta com'è.

## Obiettivo e motivo

Cambiare anche il limite di memoria di una funzione in esecuzione, senza ricreare né riavviare le repliche. Come per la CPU, è la base del futuro modulo di **scaling verticale**, che deciderà CPU e memoria insieme.

**Riuscita:** stesso container o pod di prima, zero riavvii, `memory.max` cambiato nel cgroup, repliche nuove con il nuovo limite. Abbassare il limite non uccide una replica che in quel momento usa più memoria.

## Approcci considerati

- **A. Gemella della CPU:** `/memory` e `setMemory` accanto a `/cpu` e `setCpu`. Raddoppia quasi tutto il codice e costringe lo scaler a due chiamate, di cui una può fallire.
- **B. Un'unica operazione. Scelto.** Sostituisce `/cpu`, `setCpu` e `fn cpu`, che non sono in nessuna release e non hanno altri utilizzatori.

Il resto del progetto è stato proposto e approvato insieme.

## Interfacce

```
PUT /v1/functions/{name}/resources   {"limits": {"cpu": 1.5, "memoryMiB": 512}}
GET /v1/functions/{name}/resources   {"function":"greet","limits":{"cpu":1.5,"memoryMiB":512},"replicas":3,"appliedReplicas":2}
```

I nomi sono quelli di `resources.limits` nella specifica. Serve almeno uno dei due valori; quello omesso resta com'è. `appliedReplicas` conta le repliche che hanno **entrambi** i limiti.

```java
// ManagedDeploymentProvider: sostituiscono i quattro metodi della CPU
default boolean supportsResourceControl() { return false; }
default void validateLimits(String functionName, ResourceQuantity limits) { }
default void setResources(String functionName, ResourceQuantity limits) { throw new UnsupportedOperationException(...); }
default ResourceStatus getResourceStatus(String functionName) { throw new UnsupportedOperationException(...); }

// ManagedReplicaControl: sostituiscono setCpu e getCpuStatus
boolean setResources(FunctionGeneration expected, ManagedDeploymentTarget target, ResourceQuantity limits);
ResourceStatus getResourceStatus(ManagedDeploymentTarget target);
```

Il coordinator completa il valore omesso, quindi i provider ricevono sempre i limiti completi. CLI: `fn resources get NOME` e `fn resources set NOME --cpu 1.5 --memory 512`. L'errore 501 diventa `RESOURCE_CONTROL_UNSUPPORTED`; gli altri codici non cambiano.

## Regole

1. **Quelle della CPU valgono anche per la memoria:** il limite deve essere dichiarato; una `request` uguale al limite si muove con lui, una diversa resta ferma e deve essere minore; prima si salva, poi si applica; una lease attiva blocca la modifica.
2. **Mai sotto la memoria in uso.** Prima di abbassare il limite di una replica si legge la memoria che usa. Se è pari o superiore al nuovo limite, quella replica non viene toccata e risulta non applicata.
3. **Ogni replica cambia tutta o per niente:** se la memoria non si può applicare, non cambia nemmeno la sua CPU.
4. **Il valore resta salvato anche se una replica lo rifiuta.** Docker e containerd rispondono 503 e si riprova ripetendo la richiesta. Kubernetes risponde 200 e riprova da solo.

La memoria in uso comprende la cache dei file, come nel controllo di Kubernetes. È una misura prudente: può rifiutare una riduzione che sarebbe riuscita.

## Rischi che restano

- **Il controllo non è una garanzia.** Il consumo può salire subito dopo.
- **Alcuni runtime si dimensionano all'avvio.** Una JVM già attiva non aumenta l'heap se il limite sale. Se scende, può crescere più tardi fino al vecchio massimo e venire uccisa, anche se il controllo era passato. Con Docker e containerd le repliche nuove si dimensionano sul nuovo limite; su Kubernetes no, vedi sotto. Si documenta; non si corregge qui.
- **Un limite troppo basso vale anche per le repliche nuove**, che potrebbero non riuscire a partire. Il control plane non torna indietro da solo.

## Persistenza

`DeploymentMetadata` conserva `desiredCpu` e riceve `desiredMemoryMiB`, facoltativo e omesso quando assente. Nessuna migrazione. Un control plane precedente rifiuta un catalogo che contiene il nuovo campo, come già accade per la CPU.

## Provider

**Docker e Podman.** Un solo `update` con CPU, memoria, riserva e swap. Lo swap va aggiornato insieme, altrimenti Docker rifiuta l'aumento: uguale al limite con `strict-memory`, altrimenti il doppio, come all'avvio. La memoria in uso si legge dalle statistiche del container. Docker impone un minimo di 6 MiB, da verificare prima di salvare.

**Kubernetes.** La stessa patch su `resize` porta CPU e memoria. Il permesso esiste già nel chart. Dalla 1.34 il kubelet salta la riduzione se la memoria in uso è superiore e riprova. La 1.33 non permette di abbassare il limite: il provider lo riconosce dalla versione del server e risponde 400 prima di salvare. Gli aumenti funzionano su entrambe. I pod nuovi nascono ancora con il limite dichiarato e vengono allineati quando sono pronti, perché cambiare il template riavvierebbe tutto. Due conseguenze: la funzione deve riuscire a partire con la memoria dichiarata, e una JVM dimensiona sempre l'heap su quella. Per cambiarla davvero serve aggiornare la specifica, con un rollout.

**containerd.** La memoria in uso si legge con `Tasks.Metrics`, già presente nei client Java e Rust. Il controllo interno di `crun` (`checkBeforeUpdate`) non basta: con i cgroup di systemd, nelle versioni esaminate dalla 1.21 alla 1.28, scatta dopo che il limite è già stato applicato. In Java serve `containerd-java` 0.28.0, con un aggiornamento che accetta CPU e memoria; `updateCpu` resta. In Rust si modifica `crates/containerd`.

**Modulo offload.** `ReplicaPlanActuator` confronta il profilo con la memoria dichiarata: deve usare quella effettiva, come già fa `ProfileEpochInputFactory`.

## Repository e ordine

1. `containerd-java`: nuova versione. **La pubblicazione su Maven Central richiede conferma.**
2. Control plane Java: core, Docker, Podman e Kubernetes; poi containerd, che dipende dal punto 1.
3. Control plane Rust: parità completa, compresa la CLI.
4. Piattaforma: aggiornamento di `bom.yaml`.

## Fuori ambito

La logica di scaling verticale, le metriche di consumo esposte dall'API, la modifica delle `request` e il ridimensionamento dell'heap dentro la funzione.

## Verifica

- **Unit:** regola request/limite per la memoria, valore omesso, solo CPU, solo memoria, rifiuto sotto la memoria in uso, replica cambiata tutta o per niente, catalogo con e senza `desiredMemoryMiB`.
- **Provider:** comandi e chiamate esatti, swap con e senza `strict-memory`, Kubernetes 1.33 e 1.34.
- **Reale:** Docker, Podman, k3s e containerd. Per ognuno: aumento, riduzione possibile, riduzione rifiutata con il processo ancora vivo, stesso ID o UID e zero riavvii.
- **Java e Rust:** stesse risposte, con lo script di parità della CLI esteso a `resources`.
