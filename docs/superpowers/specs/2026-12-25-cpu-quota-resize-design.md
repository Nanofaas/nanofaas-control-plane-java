# Quota CPU modificabile a caldo

Stato: **approvato**. Data: 25 dicembre 2026.

## Obiettivo e motivo

Cambiare il limite di CPU di una funzione già in esecuzione, senza ricreare né riavviare le repliche. Serve come base per un futuro modulo di **scaling verticale**: quel modulo dovrà decidere solo *quanto*, trovando già pronto tutto il resto.

Oggi `resources.limits.cpu` è applicato da tutti i provider soltanto quando la replica viene creata.

**Riuscita:** dopo la modifica il container o il pod è lo stesso di prima (stesso ID o UID, nessun riavvio), `cpu.max` nel suo cgroup è cambiato e le repliche create dopo nascono con la nuova quota o la ricevono subito.

## Chi fa cosa

| Interfaccia | Dove | Chi la implementa | Compito |
|---|---|---|---|
| `ManagedReplicaControl` | `control-plane-api` | `ManagedDeploymentCoordinator`, nel core | Lock, generazione, salvataggio, poi chiama il provider |
| `ManagedDeploymentProvider` | `deployment-provider-api` | I provider | Applica la quota ai container o ai pod |

```
PUT /v1/functions/{name}/cpu ─┐
                              ├─> ManagedDeploymentCoordinator ─> provider.setCpu ─> repliche
futuro modulo verticale ──────┘     (ManagedReplicaControl)      (ManagedDeploymentProvider)
```

## Approcci considerati

- **A. `resources` nella `PATCH` della funzione.** Meno codice, ma lo scaler sovrascriverebbe la CPU dichiarata dall'utente e ogni ritocco rieseguirebbe l'aggiornamento completo della funzione.
- **B. CPU trattata come le repliche. Scelto.** Il valore desiderato è separato dalla specifica, come `desiredReplicas`.
- **C. Modulo dedicato già adesso.** Sarebbe quasi vuoto: lock e catalogo stanno comunque nel core.
- **Chiamata diretta del modulo al provider.** Possibile per dipendenze, ma salterebbe lock, generazione e salvataggio.

Deciso insieme: B, con `setCpu` in `ManagedDeploymentProvider`. Tutto ciò che segue è una proposta.

## Interfacce

```java
// ManagedDeploymentProvider: i default lasciano invariati i provider che non la supportano
default boolean supportsCpuControl() { return false; }
default void setCpu(String functionName, BigDecimal cpuLimit) { throw new UnsupportedOperationException(...); }
default CpuStatus getCpuStatus(String functionName) { throw new UnsupportedOperationException(...); }

// ManagedReplicaControl: nessuna nuova interfaccia, due metodi in quella esistente
boolean setCpu(FunctionGeneration expected, ManagedDeploymentTarget target, BigDecimal cpuLimit);
CpuStatus getCpuStatus(ManagedDeploymentTarget target);
```

`CpuStatus` contiene il limite desiderato, il numero di repliche e quante hanno già il nuovo limite. Così lo scaler distingue *richiesto* da *applicato*.

```
PUT /v1/functions/{name}/cpu   {"limit": 1.5}
GET /v1/functions/{name}/cpu   {"function":"greet","limit":1.5,"replicas":3,"appliedReplicas":2}
```

Il controller sta in `src/managed`, compilato solo con almeno un provider selezionato. L'OpenAPI va in `platform/modules/deployment-provider/openapi.yaml`.

## Regole

1. **Si cambia solo il limite.** Se la `request` dichiarata è uguale al limite, si muovono insieme. Se è diversa resta ferma, e il nuovo limite deve essere maggiore.
2. **La funzione deve dichiarare `resources.limits.cpu`.** È il valore di partenza per lo scaler ed evita i cambi di classe QoS, che Kubernetes rifiuta.
3. **Validazione prima del salvataggio.** Stessi vincoli di `ResourceQuantity`: positivo, al massimo tre decimali.
4. **Prima si salva, poi si applica**, come per le repliche. Se il provider fallisce il valore resta salvato. Ripetere la stessa richiesta lo riapplica sempre, quindi non serve un nuovo stato "in sospeso".
5. **Una lease sulle repliche blocca la modifica**, come già fa la `PATCH`: i profili one-shot valgono per una certa CPU.

| Caso | Risposta |
|---|---|
| Valore non valido, limite non dichiarato, funzione non gestita | 400 |
| Funzione inesistente | 404 |
| Lease attiva (`REPLICA_CONTROL_OWNED`) o rimozione in corso | 409 |
| Provider senza supporto (`CPU_CONTROL_UNSUPPORTED`) | 501 |
| Il provider non riesce ad applicare la quota | 503 |

## Persistenza

`DeploymentMetadata` riceve `desiredCpu`, facoltativo e omesso quando assente: i cataloghi esistenti si caricano senza migrazione. Un control plane precedente potrebbe rifiutare un catalogo che contiene il campo, da verificare e documentare.

`RegisteredFunction.effectiveSpec()` restituisce la specifica con la CPU desiderata. È quella che ricevono `reconcile` e `updateSpec`, così le firme non cambiano e riavvii e repliche nuove usano il valore giusto. API e catalogo continuano a mostrare la specifica dichiarata.

## Provider

**Docker e Podman.** `ContainerRuntimeAdapter` riceve `updateCpu(containerName, resources)`, realizzato con `UpdateContainerCmd` di docker-java e con `docker|podman update` nella CLI. Si tentano tutte le repliche e poi si segnala il primo errore. Al ripristino la quota viene riapplicata ai container adottati.

**Kubernetes (server 1.33 o successivo).**
- Patch della sottorisorsa `resize` di ogni pod. Il template del Deployment non viene toccato, perché cambiarlo avvia un rollout.
- I pod nuovi nascono con il valore del template. Il provider li allinea quando cambia l'EndpointSlice, fuori dal thread dell'informer. Il resync, ogni 30 secondi, ritenta quelli rimasti indietro. **Limite accettato:** un pod nuovo può servire per breve tempo con la quota iniziale.
- Anche i pod creati da un rollout per altri motivi (immagine, ambiente) nascono con il valore del template e vengono allineati allo stesso modo. Il codice del rollout non cambia.
- `appliedReplicas` si legge dalle risorse effettive nello stato del pod: un resize rinviato dal nodo risulta non applicato.
- **Permesso:** il Role del control plane deve concedere `patch` su `pods/resize`. Va aggiunto nel chart della piattaforma, in un altro repository.

**containerd.** Risponde 501. `containerd-java` 0.26.0 non espone l'aggiornamento di un task avviato. Si aggiungerà con una nuova versione della libreria.

## Fuori ambito

- La logica di scaling verticale e le metriche di consumo CPU.
- La memoria: ridurla può causare OOM.
- Il comando CLI e il control plane Rust.
- Il conflitto con un HPA basato sulla CPU. L'HPA ragiona in percentuale della `request`, quindi se questa si muove cambiano anche le sue decisioni. Per ora si documenta.

**Da evitare:** che una modifica della quota riavvii una replica, anche solo come ripiego.

## Verifica

- **Unit:** regola request/limite, ordine salva-applica, generazione superata, lease, provider non supportato, errore parziale e nuovo tentativo, catalogo con e senza `desiredCpu`.
- **Provider:** comandi Docker/Podman esatti. Per Kubernetes, con il mock server: patch su `resize`, template intatto, pod nuovo allineato.
- **Reale, in una VM Multipass usa e getta:** `cpu.max` prima e dopo, stesso ID o UID, zero riavvii, sotto carico e senza invocazioni perse. Una prova con Docker e una con k3s. Podman va provato a parte.

## Lasciato a chi implementa

Nomi interni, struttura dei test e modo di accorpare gli allineamenti dei pod. Prima di modificare i simboli esistenti va eseguita l'analisi d'impatto con GitNexus, il cui indice va aggiornato: riporta ancora i percorsi precedenti alla riorganizzazione.
