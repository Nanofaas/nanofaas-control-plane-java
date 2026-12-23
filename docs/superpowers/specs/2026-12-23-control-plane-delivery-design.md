# Control plane · packaging e deployment

Revisione del 23 dicembre 2026. **Fattibile per incrementi.** Il packaging statico e lo spostamento dei file condivisi possono procedere separatamente. La parità dei percorsi di avvio è un cambiamento funzionale con test propri. Le prove qui sotto descrivono il codice di partenza.

## Responsabilità

| Proprietario | Contratto |
|---|---|
| Control plane Java e Rust | Dockerfile statici in `packaging/`, preparazione specifica del runtime e avvio. |
| Plugin Gradle | Risolve la ricetta, prepara il contesto, sceglie il Dockerfile nel checkout del componente, verifica gli artefatti e produce il report. |
| Piattaforma | Traduce la distribuzione verificata in valori Helm. Possiede chart, Compose, osservabilità e strumenti rootless condivisi. |
| NanoLab | Verifica identità e provenienza degli input, applica gli override dello scenario, orchestra VM e controlla i processi effettivamente avviati. |

- Dockerfile statici in `packaging/` nei due control plane. Nessun Dockerfile generato dal plugin per i nuovi checkout.
- Ricette v3 e `distribution.json` v2 invariati. Java 25. Python 3.12 o successivo. Nessuna nuova dipendenza runtime.
- Nessuna rimozione prima della verifica dei consumatori, inclusi i pin precedenti. Nessuna modifica alle ricette delle funzioni o ai dati degli esperimenti.
- Un solo ID pubblico `io.github.nanofaas.build`. Esistono già `ControlPlaneModulesPlugin` per Settings, `ControlPlaneModuleProjectPlugin` applicato internamente e `RecipeRole`. Separare gli ID solo in presenza di un consumatore che debba applicare o versionare la scoperta dei moduli indipendentemente dalle ricette. Tenere Helm e systemd fuori dal plugin.

## Contratti da preservare

1. Stessa selezione per JVM, GraalVM native e Rust. Distinguere il packaging di un artefatto compilato dalla compilazione in container e dalla produzione multiarch. Nessuna immagine implica nessun requisito di Dockerfile. Preservare proprietà delle directory, SHA-256, verifiche dei pin e utente dell'immagine.
2. Rust resta `FROM scratch`. Qualificare su Linux la proposta `CMD ["@/app/launch-args.json"]` prima del rilascio del plugin. L'assenza di `controlPlane.args` usa le porte 8080 e 8081 su 0.0.0.0, una lista esplicita sostituisce tutti i default, anche quando vuota. Gli argomenti forniti al container prevalgono. Il binario host senza riferimento e il percorso di archivio con `docker import` restano invariati. Cambia `Config.Cmd` visibile a Docker. Helm imposta già `args` per Rust e sostituisce il CMD, quindi serve anche una prova di avvio senza override.
3. Il chart verifica le capacità di entrambi i runtime quando conosce i moduli. Preservare Java storico senza `modules`, core con `[]`, comando Rust da manifest v1 e selezione esterna qualificata. Il tag locale, l'ID dell'immagine, il digest pubblicato e l'hash del binario sono evidenze distinte.
4. Le coordinate Maven appartengono a Java. Il launcher da distribuzione di NanoLab deve verificare il report a ogni start, indipendentemente dal runtime. Un asset proveniente da una revisione storica si usa solo con quella revisione.
5. Il passaggio dei manifest statici mantiene il precedente insieme di risorse. Senza consenso separato non applicare modifiche a cluster esistenti, prendere in carico risorse con Helm, spostare dati o eliminare PVC.

## Evidenze e decisioni

| Riscontro | Conseguenza per il piano |
|---|---|
| Piattaforma `e2d4831` con plugin 0.2.1, Java `e5e32d6`, Rust `414fcfd`. I checkout Java `8d8d505` e Rust `48547e3` includono altri cambiamenti. | Provare prima le revisioni candidate con il plugin pubblicato, poi cambiare solo il plugin. Congelare i pin di functions e sdks. |
| Il job `plugin-compatibility` copre la demo Rust. Il job ordinario seleziona i test con `-k core` o `-k local-demo`. | P4 deve eseguire esplicitamente le prove native e del CMD. |
| `RecipeTasks.modules()` emette ID Rust semplici. Il manifest Rust contiene le identità effettive. Java qualifica le origini nel report. | D2 usa l'evidenza del costruttore corretto prima di valutare capacità esterne. |
| Con i valori generati da NanoLab per un nome di immagine Rust, Helm emette `JAVA_TOOL_OPTIONS` e `-Dreactor.netty.ioWorkerCount=1`. Il percorso da ricetta cambia solo repository e tag. | D2b deve esercitare la vera installazione da ricetta, incluse le immagini pubblicate nella VM. |
| Il comando con il solo `demos.enabled=false` rende 13 oggetti invece di 6, inclusi Prometheus e un PVC. | D5 richiede un profilo compatibile con i manifest precedenti e un confronto semantico. |
| In una prova locale `require_containerd_profile` accetta JVM e rifiuta native e Rust. La VM usa un report pubblicato con immagini e il controllo metadata confronta variant e optimization anche per Rust. | D4b copre validazione, trasporto, argv e verifica del processo. È separato dal trasferimento degli asset. |
| Sui file di release Java copiati in una directory temporanea, `verify_version_consistency` restituisce 0.24.0 con i manifest e fallisce senza `deploy/k8s/control-plane-deployment.yaml`. | D5 deve integrare il lettore di entrambi i layout prima di eliminare i manifest. |

Prima dell'implementazione sono passati 21 test Python nel checkout Java, 41 test Helm e logging in piattaforma e 207 test NanoLab sulle revisioni della BOM. Quattro test `--dump-config` richiedono i binari Rust core e queues assenti in locale. Nessuna prova di rilascio, VM o cluster eseguita.

Suite eseguite con pytest, senza cache e senza creare copertura, usando NanoLab `f735db43` e la BOM `e2d4831` per i contratti. Per riprodurle usare le variabili indicate nel piano di deployment.

- Java, `scripts/tests/` — `test_java_container_images.py`, `test_containerd_launcher.py`, `test_k8s_manifests.py`.
- Piattaforma, `scripts/tests/` — `test_helm_rust.py`, `test_helm_control_plane_contract.py`, `test_logging_deployment.py`.
- NanoLab, `packages/nanolab/tests/` — `plans/test_recipe_validate.py`, `tasks/components/test_helm.py`, `tasks/test_containerd_{session,maven,rootless}.py`, `tasks/test_platform_image_tag.py`, `release/test_versioning.py`, `one_shot/test_logging.py`, `workbench/test_platform.py`, `test_product_docs.py`.

## Ordine e rollback

1. [Packaging](../plans/2026-12-23-control-plane-packaging.md) P1 e P2 indipendenti, P3 e P4 con commit e versioni verificabili. Tenere disponibile la combinazione precedente di plugin e componenti.
2. [Deployment](../plans/2026-12-23-control-plane-deployment.md) D1–D3 e preparazione D4 possono partire con le immagini attuali. Integrare prima i produttori degli asset, poi gli adattamenti dei consumatori. D2b e D4b devono superare la matrice di parità prima di dichiarare completato il lavoro.
3. D5 per ultimo. Verificare anche la combinazione candidata senza `deploy/` prima del merge. Aggiornare la BOM della piattaforma e poi il pin NanoLab. In caso di regressione ripristinare per primi i consumatori alla combinazione verificata, senza riscrivere lo storico.
