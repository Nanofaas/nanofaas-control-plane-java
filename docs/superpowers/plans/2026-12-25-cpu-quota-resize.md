# Quota CPU modificabile a caldo: piano di implementazione

> **Per chi esegue:** usare superpowers:executing-plans oppure superpowers:subagent-driven-development, un'attività alla volta.

**Obiettivo:** cambiare il limite di CPU di una funzione in esecuzione senza riavviare le repliche, come base per il futuro modulo di scaling verticale.

**Architettura:** endpoint e modulo verticale passano da `ManagedReplicaControl`. Il core salva la quota e poi chiama `ManagedDeploymentProvider.setCpu`, che la applica ai container o ai pod.

**Spec:** `docs/superpowers/specs/2026-12-25-cpu-quota-resize-design.md`

## Vincoli

- Nessun riavvio di repliche, nemmeno come ripiego. Il template del Deployment non cambia per una modifica della sola CPU.
- Prima si salva, poi si applica. Ripetere la stessa richiesta riapplica sempre la quota.
- La funzione deve dichiarare `resources.limits.cpu`. Se la `request` è uguale al limite si muovono insieme, altrimenti il nuovo limite deve essere maggiore.
- Kubernetes 1.33 o successivo. containerd risponde 501. Nessuna nuova dipendenza.
- Per ogni attività: prima il test che fallisce, poi il codice, poi un commit sul branch.

## Casi facili da sbagliare, ognuno con un test

- Scaling dopo un cambio di CPU: la quota non si perde e le repliche nuove la ricevono (attività 2 e 5).
- Riavvio tra salvataggio e applicazione: i container adottati ricevono la quota salvata (attività 5).
- Funzione a zero repliche: la quota viene salvata e vale al risveglio (attività 5).
- Nuovo tentativo dopo un errore: il provider viene richiamato anche se il valore è identico (attività 3).
- Pod eliminato tra lettura e resize: il 404 viene ignorato e gli altri pod proseguono (attività 6).

### Task 0: Preparazione

- [ ] Worktree con branch `feat/cpu-quota-resize` da `main`. Spec segnata come approvata e aggiunta al branch.
- [ ] Aggiornare l'indice GitNexus ed eseguire l'analisi d'impatto sui simboli da modificare. Se il rischio è HIGH o CRITICAL mi fermo e te lo dico.

### Task 1: Regola request/limite

File: `ResourceSpec` e `FunctionSpec` in `shared/java/common`.

- [ ] `ResourceSpec.withCpuLimit(BigDecimal)` e `FunctionSpec.withResources(ResourceSpec)`.
- [ ] Test: 1/1 → 2 dà 2/2; 0.25/1 → 2 dà 0.25/2; 0.25/1 → 0.25 è rifiutato; senza `request` resta assente; limite non dichiarato, zero o quattro decimali sono rifiutati. La memoria non cambia.
- [ ] Verifica: `./gradlew :common:test`

### Task 2: Salvataggio nel catalogo

File: `DeploymentMetadata` e `RegisteredFunction` in `control-plane-api`; `FunctionService` e `FunctionCatalogRestorer` nel core.

- [ ] Campo facoltativo `BigDecimal desiredCpu`, omesso dal JSON se assente. Il costruttore attuale a sette argomenti resta.
- [ ] `withDesiredCpu(BigDecimal)` ed `effectiveSpec()`. `reconcile` e `updateSpec` ricevono `effectiveSpec()`; API e listener continuano a vedere la specifica dichiarata.
- [ ] Test: un catalogo vecchio si carica; il valore sopravvive a salvataggio e rilettura; `withDesiredReplicas` e `withProvisionResult` lo conservano.
- [ ] Controllare se una versione precedente rifiuta un catalogo con il nuovo campo, e documentarlo.

### Task 3: Interfacce e coordinatore

File: `ManagedDeploymentProvider` e nuovo `CpuStatus` in `deployment-provider-api`; `ManagedReplicaControl`; `ManagedDeploymentCoordinator`; `FunctionService`.

- [ ] Provider: `supportsCpuControl()` (default `false`), `setCpu(String, BigDecimal)`, `getCpuStatus(String)`.
- [ ] `record CpuStatus(BigDecimal limit, int replicas, int appliedReplicas)`.
- [ ] `ManagedReplicaControl.setCpu(FunctionGeneration, ManagedDeploymentTarget, BigDecimal)` e `getCpuStatus(ManagedDeploymentTarget)`.
- [ ] Ordine sotto lock: generazione, lease, disponibilità, supporto del provider, validazione, salvataggio, chiamata al provider.
- [ ] Test: ordine salva-applica; generazione superata restituisce `false`; lease attiva, provider senza supporto e valore non valido non salvano nulla; dopo un errore il valore resta e il nuovo tentativo richiama il provider.

### Task 4: Endpoint HTTP

File: nuovo `CpuController` con i suoi record in `src/managed`; `platform/modules/deployment-provider/openapi.yaml`.

- [ ] `PUT` e `GET /v1/functions/{name}/cpu` con i corpi definiti nella spec. Record registrati per la build nativa, come in `ReplicaController`.
- [ ] Test: 200, 400, 404, 409 `REPLICA_CONTROL_OWNED`, 501 `CPU_CONTROL_UNSUPPORTED`, 503. Estendere `ErasedResponseBodyHintsTest`.
- [ ] Verifica: `./gradlew :control-plane:test -PcontrolPlaneModules=all --no-parallel`

### Task 5: Docker e Podman

File: `ContainerRuntimeAdapter` e `LocalManagedDeploymentProvider`; i due adapter del modulo `container`.

- [ ] `supportsCpuUpdate()` (default `false`) e `updateCpu(String containerName, ResourceSpec)`. containerd resta così non supportato.
- [ ] Docker API con `updateContainerCmd`, CLI con `update --cpus`, più `--cpu-shares` se la `request` è dichiarata.
- [ ] Il provider aggiorna la specifica in memoria, tenta tutte le repliche e poi segnala il primo errore. Al ripristino riapplica la quota ai container adottati.
- [ ] Test: comandi esatti; nessuna chiamata a `removeContainer` o `runContainer`; errore su una replica su tre; `setCpu` e poi scale-up; zero repliche; ripristino.

### Task 6: Kubernetes

File: `KubernetesResourceManager` e `KubernetesManagedDeploymentProvider`.

- [ ] Patch di `resize` sul container `function` di ogni pod non in eliminazione. La `request` si include solo se nel pod coincide col limite.
- [ ] Pod nuovi allineati quando cambia l'EndpointSlice, su un virtual thread, al massimo un allineamento alla volta per funzione. Il resync ogni 30 secondi fa da nuovo tentativo.
- [ ] `refresh` e `rollOutEnvironment` non cambiano (rischio HIGH/CRITICAL): l'allineamento parte dopo `refresh`, e copre anche i pod nati da un rollout.
- [ ] Applicato = limite letto da `status.containerStatuses[].resources`. Errori 403 e resize non disponibile con messaggio chiaro (permesso o versione).
- [ ] Test con mock server: patch corretta, Deployment intatto, pod nuovo allineato, pod già corretto non toccato, 404 ignorato, resize rinviato contato come non applicato.

### Task 7: Documentazione e prova reale

- [ ] Aggiornare `docs/k8s.md`, `docs/function-lifecycle.md` e `docs/deployment-containerd.md`, incluso l'avviso sull'HPA basato sulla CPU.
- [ ] Preparare la modifica del Role nel chart della piattaforma (`patch` su `pods/resize`). È un altro repository: la apro solo se me lo confermi.
- [ ] In una VM Multipass usa e getta, prima Docker e poi k3s, sotto carico: `cpu.max` cambia, ID o UID e numero di riavvii restano uguali, nessuna invocazione persa. Podman a parte.
- [ ] Suite completa, `detect_changes` di GitNexus e revisione finale del branch. Push e PR solo su tua richiesta.
