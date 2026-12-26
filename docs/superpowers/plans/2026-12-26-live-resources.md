# CPU e memoria modificabili a caldo: piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans, un'attività alla volta.

**Obiettivo:** cambiare CPU e memoria di una funzione in esecuzione con un'unica operazione e senza riavviare le repliche.

**Architettura:** `PUT /v1/functions/{name}/resources` e il futuro scaling verticale passano da `ManagedReplicaControl`. Il core salva i limiti e chiama `ManagedDeploymentProvider.setResources`. L'operazione sostituisce quella sulla sola CPU.

**Spec:** `docs/superpowers/specs/2026-12-26-live-resources-design.md`

## Vincoli

- Nessun riavvio di repliche, nemmeno come ripiego. Il template del Deployment non cambia.
- Mai abbassare il limite di una replica che usa una quantità di memoria pari o superiore. In quel caso non cambia nemmeno la sua CPU.
- Prima si salva, poi si applica. Ripetere la stessa richiesta riapplica i limiti.
- `/cpu`, `setCpu` e `fn cpu` spariscono: nessun alias. Il campo `desiredCpu` del catalogo resta.
- Nessuna nuova dipendenza, a parte `containerd-java` 0.28.0.
- Per ogni attività: test che fallisce, codice, suite del modulo, commit. In Java, analisi d'impatto GitNexus prima di modificare un simbolo; se il rischio è HIGH o CRITICAL ti avviso.
- Push, pull request, unioni e pubblicazione solo con la tua conferma.

## Casi facili da sbagliare, ognuno con un test

- **Riavvio del control plane:** il limite reale di un container adottato non è noto, quindi si legge la memoria in uso prima di riapplicare quello salvato (attività 4 e 7).
- **Replica rifiutata e poi scarica:** ripetendo la richiesta riceve sia CPU sia memoria (attività 4 e 7).
- **Solo la CPU nella richiesta:** la memoria già modificata non torna al valore dichiarato (attività 2).
- **Aumento con lo swap predefinito di Docker:** l'aggiornamento non viene rifiutato (attività 4 e 7).
- **Kubernetes 1.33:** una riduzione risponde 400 e non viene salvata, altrimenti si ritenterebbe ogni 30 secondi per sempre (attività 5 e 8).

## Parte A: libreria `containerd-java`

### Task 1: `containerd-java` 0.28.0

File: `Containers.java`, `ContainersServiceImpl.java`, `OciSpecBuilder.java`, il servizio dei task, `metrics.proto` di `containerd/cgroups` v2, README e CHANGELOG.

- [ ] `void updateResources(String id, ResourceUpdate update)`, con `ResourceUpdate(cpuShares, cpuQuotaMicros, cpuPeriodMicros, memoryLimitBytes, memoryReservationBytes)`; 0 lascia il valore com'è. `updateCpu` resta e la richiama.
- [ ] `long memoryUsage(String id)`: `Tasks.Metrics`, campo `memory.usage` di `io.containerd.cgroups.v2.Metrics`. Task assente o formato diverso: eccezione, mai 0.
- [ ] Test unitari come `ContainerCpuUpdateTest`: valori inviati, spec salvata dopo il task, rifiuto del runtime che non cambia la spec, metriche mancanti.
- [ ] Prova reale su containerd: `memory.max` cambia, stesso PID, `memoryUsage` coincide con `memory.current` a meno di piccole variazioni.
- [ ] **Mi fermo per la conferma** di pull request, unione e pubblicazione. Nel frattempo le attività Java usano la versione preparata in locale.

## Parte B: control plane Java

### Task 2: Regola, catalogo e coordinatore

File: `ResourceSpec`; `DeploymentMetadata`, `RegisteredFunction`, `ManagedReplicaControl`; `ManagedDeploymentProvider`, `ResourceStatus` (sostituisce `CpuStatus`); `FunctionCatalogCodec`, `ManagedDeploymentCoordinator`, `FunctionService`; `ReplicaPlanActuator`.

- [ ] `ResourceSpec.withLimits(ResourceQuantity)` sostituisce `withCpuLimit`: un valore nullo resta com'è, entrambi nulli sono un errore. Test sulla memoria: 256/256 → 512 dà 512/512; 128/256 → 512 dà 128/512; 128/256 → 128 è rifiutato; limite non dichiarato o non positivo rifiutato; la CPU non cambia.
- [ ] `DeploymentMetadata.desiredMemoryMiB` (`Integer`), omesso dal JSON se assente senza cambiare la scrittura di `desiredReplicas`. `effectiveSpec()` applica i due valori. Test: cataloghi vecchi, con sola CPU e con entrambi.
- [ ] Firme della spec in `ManagedDeploymentProvider` e `ManagedReplicaControl`; `record ResourceStatus(ResourceQuantity limits, int replicas, int appliedReplicas)`. Il coordinatore completa il valore omesso con quello in vigore, non con quello dichiarato.
- [ ] `ManagedCpuControlTest` e `DesiredCpuTest` diventano i test delle risorse, con gli stessi casi più la memoria.
- [ ] `ReplicaPlanActuator` legge la memoria da `effectiveSpec()`, con un test che oggi fallisce.
- [ ] Verifica: `./gradlew :common:test :control-plane:test :control-plane-modules:offload:test -PcontrolPlaneModules=all --no-parallel`

### Task 3: Endpoint e CLI

File: `ResourcesController` e record in `src/managed` al posto di quelli CPU; `openapi.yaml` dei provider; `FnResourcesCommand` con `get` e `set`; `ControlPlaneClient`, `ControlPlaneCapabilities`; `verify-cli-api.py`; `spotbugs/exclude.xml`.

- [ ] Corpi della spec. Test: 200 con uno o due valori; 400 per corpo vuoto, `limits` vuoto e valori non validi; 404; 409; 501 `RESOURCE_CONTROL_UNSUPPORTED`; 503; `/cpu` risponde 404.
- [ ] `fn resources set NOME [--cpu C] [--memory MIB]`, almeno un'opzione obbligatoria. Record registrati per la build nativa.
- [ ] Verifica: suite del core, `:nanofaas-cli:test`, `scripts/tests`, copertura OpenAPI.

### Task 4: Docker, Podman e containerd

File: `ContainerRuntimeAdapter`, `LocalManagedDeploymentProvider`, i due adapter `container`, `ContainerdRuntimeAdapter`, `DockerJavaRuntimeHints`.

- [ ] Adapter: `supportsResourceUpdate()`, `cpuCeiling()`, `long memoryUsageBytes(String)`, `updateResources(String, ResourceSpec)`.
- [ ] Il provider ricorda gli ultimi limiti applicati a ogni container (al posto di `cpuBehind`). Legge la memoria in uso solo se il nuovo limite è più basso o se quelli applicati non sono noti. Se la lettura fallisce, non tocca la replica.
- [ ] Docker: `memory`, `memorySwap` (uguale con `strict-memory`, altrimenti il doppio) e `memoryReservation` nello stesso aggiornamento; minimo 6 MiB in `validateLimits`. CLI: `update --memory --memory-swap --memory-reservation`; uso da `stats --no-stream`.
- [ ] containerd: `updateResources` e `memoryUsage` della libreria 0.28.0; coordinate e revisioni in `build.gradle` e `dependencies.env`.
- [ ] Test: comandi esatti; replica rifiutata che non impedisce le altre; adozione con memoria in uso superiore; zero repliche; replica nuova con il limite nuovo.

### Task 5: Kubernetes

File: `KubernetesResourceManager`, `KubernetesManagedDeploymentProvider`. `refresh` e `rollOutEnvironment` non cambiano.

- [ ] Una sola patch su `resize` con i valori che nel pod sono diversi. Ogni `request` si muove solo se nel pod coincide col suo limite.
- [ ] Applicato = CPU **e** memoria lette da `status.containerStatuses[].resources`.
- [ ] Server precedente alla 1.34: `validateLimits` rifiuta una memoria inferiore a quella del template o di un pod attivo.
- [ ] Test con mock server: gli scenari di `KubernetesCpuControlTest` con entrambi i valori, più riduzione su 1.33 e 1.34, e resize rinviato perché la memoria è in uso.

### Task 6: Documentazione, prove reali e pull request Java

- [ ] `function-lifecycle.md`, `k8s.md`, `deployment-containerd.md`, `nanofaas-cli.md`: una sezione unica per CPU e memoria, con gli avvisi su JVM, pod nuovi su Kubernetes e HPA sulla memoria.
- [ ] In VM Multipass usa e getta, una alla volta: Docker, Podman, k3s 1.34 e containerd. Aumento, riduzione possibile, riduzione rifiutata con il processo ancora vivo; stesso ID o UID, zero riavvii, nessuna invocazione persa sotto carico. Prova della riduzione anche con k3s 1.33.
- [ ] Suite completa, build nativa del control plane, `detect_changes`, revisione finale del ramo. **Conferma** per la pull request.

## Parte C: control plane Rust

Nuovo worktree da `main`. Regole di `AGENTS.md`: prove in contenitori locali, nessuna VM.

### Task 7: Core, Docker, Podman e containerd

File: `cpu_quantity.rs`, `deployment.rs`, `catalog*.rs`, `managed.rs`, `api.rs`, OpenAPI JSON; `docker_*.rs`, `cli_container.rs`; `containerd_cpu.rs` → `containerd_limits.rs`, `containerd_replica.rs`; `crates/containerd` (`oci_spec.rs`, `task.rs`); CLI.

- [ ] `with_limits(declared, &ResourceQuantity)`, `desired_memory_mib: Option<i32>`, `ResourceStatus`, `set_resources`, `validate_limits`, `resource_status`: stesse regole, codici e messaggi di Java.
- [ ] `Task::memory_usage` nel crate, con i soli campi necessari di `Metrics` (`memory` = 4, `usage` = 32). Docker: `stats?stream=false&one-shot=true`.
- [ ] Stessi test delle attività 2, 3 e 4, con i cataloghi scritti da Java letti da Rust e viceversa.

### Task 8: Kubernetes, parità e pull request Rust

- [ ] Stessa patch e stessi test dell'attività 5.
- [ ] `verify-cli-api.py` e `java-sha` della CI puntano al commit Java con `/resources`. README e documentazione aggiornati.
- [ ] Controlli equivalenti alla CI, ricette comprese; prove reali su Docker, k3s e containerd in contenitori. **Conferma** per la pull request.

## Parte D: piattaforma

### Task 9: `bom.yaml`

- [ ] Dopo l'unione dei due control plane: nuovi commit in `bom.yaml`, verifiche della piattaforma, pull request. Il chart non cambia: il permesso su `pods/resize` c'è già.
- [ ] Pulizia di worktree, contenitori, VM e file temporanei creati da me.
