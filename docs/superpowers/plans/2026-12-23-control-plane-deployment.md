# Shared Control Plane Deployment Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Portare il deployment in piattaforma e rimuovere `deploy/` dal repository Java dopo la verifica di tutti i consumatori.

**Architecture:** P traduce la distribuzione verificata in valori Helm e applica regole comuni. Le configurazioni operative restano indipendenti dalla compilazione. N usa i file della piattaforma e conserva l'accesso alle revisioni storiche.

**Tech Stack:** Helm, Python, pytest, Docker Compose, Fluent Bit, Loki, systemd, containerd rootless, NanoLab, JUnit.

**Spec:** [Contratti di packaging e deployment](../specs/2026-12-23-control-plane-delivery-design.md)

## Global Constraints

- Dockerfile statici in `packaging/` nei due control plane. Nessun Dockerfile generato dal plugin per i nuovi checkout.
- Ricette v3 e `distribution.json` v2 invariati. Java 25. Python 3.12 o successivo. Nessuna nuova dipendenza runtime.
- Nessuna rimozione prima della verifica dei consumatori, inclusi i pin precedenti. Nessuna modifica alle ricette delle funzioni o ai dati degli esperimenti.
- Percorsi relativi alla radice indicata. J = `nanofaas-control-plane-java`, R = `nanofaas-control-plane-rust`, G = `nanofaas-gradle-plugin`, P = `nanofaas`, N = `nanolab`. Usare i percorsi reali dei checkout.
- In ciascun repository seguire AGENTS.md. Dove richiesto, aggiornare l'indice, eseguire GitNexus impact upstream sui simboli prima delle modifiche, verificare gli UNKNOWN con ricerche letterali e segnalare HIGH/CRITICAL. Prima di ogni commit eseguire detect_changes completo, controllare `git diff --cached --check` e includere solo i file del passo.
- D1, D2 e il trasferimento degli asset si possono verificare prima del rilascio del plugin. Per provare D2b e D4b occorrono le revisioni candidate della piattaforma. D5 richiede [P4](2026-12-23-control-plane-packaging.md#p4--verifica-incrociata-e-adozione) completato.

## Review Focus

- D1 · `modules` assente su Java conserva il comportamento storico. Con `[]` non ci sono capacità implicite.
- D2 · Porta nel registro, immagini mancanti, identità esterne e report contraddittori non devono produrre un'immagine sbagliata.
- D3 · Un checkout Java accanto a una piattaforma distinta non deve far scegliere i file di logging sbagliati.
- D4 · Una BOM storica usa le coordinate Maven del proprio commit anche se il working tree è diverso.
- D5 · La migrazione conserva permessi EndpointSlice, inventario nodi facoltativo e dimensionamento dei worker Java.

---

## Mappa e verifiche

P usa `deploy/helm/nanofaas/` (H), `deploy/observability/` e `deploy/containerd-rootless/`. N usa `packages/nanolab/src/nanolab/` (S) e `packages/nanolab/tests/` (T). In J e P eseguire le suite indicate con `uv run --no-project --with pytest --with pyyaml pytest -q`. In N usare `uv run --locked --all-packages --all-groups pytest --no-cov -q` dalla radice per le prove mirate con i percorsi T espansi. Conservare la copertura obbligatoria nella CI. Eseguire ogni commit nella root proprietaria. Conservare i precedenti pin fino al completamento del collaudo.

Per N riprodurre `.github/actions/setup-workspace/action.yml`. `NANOFAAS_ROOT` e `NANOFAAS_JAVA_ROOT` indicano J al pin scelto da P, `NANOFAAS_PLATFORM_ROOT` indica P, `NANOFAAS_FUNCTIONS_ROOT` il catalogo al pin e `NANOFAAS_SDKS_ROOT` il suo submodule `.nanofaas/sdk`. T `conftest.py` estrae HEAD di J in una directory temporanea. Le modifiche locali non committate non partecipano alla prova dei contratti. Eseguire anche la modalità senza root per i test puri. Non accettare skip dei contratti richiesti.

### D1 · Capacità comuni nel chart

**Files:** P modifica H `templates/_control-plane-runtime.tpl`, `values.yaml`, `README.md` del chart, `scripts/tests/test_helm_rust.py` e `scripts/tests/test_helm_control_plane_contract.py`.

**Interfaces:** `controlPlane.runtime` = java o rust, `modules` = lista di identità e `moduleCapabilities` = mappa per identità esterna completa. Usare un helper Helm comune per gli env delle capacità e i relativi errori.

- [ ] In test_helm_rust.py usare gli helper esistenti per `test_scheduler_by_modules`. Eseguire per entrambi i runtime.

```python
@pytest.mark.parametrize("runtime", ["java", "rust"])
def test_scheduler_by_modules(tmp_path, runtime):
    cp = {**rust_values(["async-queue", "k8s-deployment-provider"]), "runtime": runtime}
    assert helm(tmp_path, {**cp, "scheduler": {"strategy": "per-function"}}).returncode == 0
    bad = helm(tmp_path, {**cp, "scheduler": {"strategy": "shared-queue"}})
    assert bad.returncode != 0 and "shared-queue" in bad.stderr
```

- [ ] Estendere i test P2P ed esterni. `assert "NANOFAAS_P2P_SHAREFUNCTIONS" not in env` con lista vuota, presenza con p2p-discovery. Con sync-queue accettare shared-queue. Respingere capability di identità esterna non selezionata e override incompatibili via extraEnv. Verificare anche Java senza modules e Rust senza modules, rispettivamente successo ed errore.
- [ ] Eseguire le due suite. Atteso fallimento Java sullo scheduler incompatibile, già riprodotto con `helm template`.
- [ ] Estrarre i controlli Rust esistenti in `nanofaas.controlPlane.capabilityEnv`, in H, invocato una volta per ciascun runtime. Preservare il ramo storico senza modules su Java. Tenere flag JVM, porte e parametri CLI nei rispettivi rami. Nessuna seconda tabella Python delle strategie.
- [ ] Verificare il contratto con `values.schema.json`, già predisposto per entrambi i runtime. Ripetere i test e `helm lint deploy/helm/nanofaas`. In Linux eseguire il job deployment di `.github/workflows/mixed-distribution.yml` con `NANOFAAS_REQUIRE_RUST_HELM_ARTIFACTS=1`, `RUST_CORE_DIR` e `RUST_QUEUES_DIR` prodotti da xtask. Richiedere i quattro `test_rust_rendered_config` verdi e verificare sia le opzioni JVM sia gli argomenti native sul deployment Java. Commit `Validate selected module capabilities for both control planes`.

### D2 · Un ingresso Helm per distribution.json

**Files:** P crea `scripts/helm_values.py` (CLI e funzioni condivise), `scripts/tests/test_helm_values.py`. Riduce `scripts/rust-helm-values.py` all'adattatore del manifest v1. Aggiorna `README.md`.

**Interfaces:** `python3 scripts/helm_values.py distribution.json [--module-capabilities FILE]` emette JSON per `helm template -f` su stdout. In helm_values.py esporre `distribution_values(report_path: Path, capabilities_path: Path | None) -> dict`. Riutilizzare i controlli di identità, repository, tag e capability dell'adattatore esistente, mantenendo la verifica del binario Rust per il percorso v1.

- [ ] Aggiungere `test_distribution_values` per (java,jvm), (java,native), (rust,rust) con componente unico `kind=name=control-plane`, immagine built e moduli in testa al report. Usare fixture derivate da report reali di P4 o dalle build di riferimento, senza percorsi host.

```python
cp = distribution_values(report_path, None)["controlPlane"]
assert cp["runtime"] == sdk
assert cp["image"] == {"repository": "registry:5000/nf/cp", "tag": "v1"}
assert cp["modules"] == ["async-queue", "k8s-deployment-provider"]
```

- [ ] Aggiungere `test_reject_ambiguous_distribution` con `pytest.raises(ValueError)` per schema diverso da 2, server duplicato o assente, coppia sdk/mode errata, immagine nulla, riferimento senza tag o con digest non supportato dal chart, moduli duplicati o discordanti. Verificare stdout vuoto ed exit nonzero da CLI.
- [ ] Eseguire la suite nuova. Atteso errore per modulo mancante.
- [ ] Per Java verificare `modules` con requestedModules, effectiveModules e moduleSources quando presenti. Le identità esterne sono già qualificate. Per Rust `RecipeTasks.modules()` emette ID semplici. Leggere il manifest dal percorso fisso `control-plane/artifact-manifest.json` a fianco del report e verificare il record files, il manifest, la revisione e lo SHA-256 del binario con il validatore v1. Confrontare gli ID semplici con quelli dichiarati, mantenendo le molteplicità. Per Helm usare le identità effettive qualificate del manifest. Respingere percorsi alterati, symlink, origini esterne prive di evidenza e capability mancanti. Non modificare la semantica di report v2.
- [ ] In `test_identity_evidence` verificare un modulo ufficiale ed esterno con lo stesso ID, due origini distinte, manifest o hash modificati. Richiedere una sola capability per identità esterna e nessuna promozione di un modulo esterno ad ufficiale. Una provenienza non dimostrabile deve produrre errore.
- [ ] Separare repository e tag con `rpartition(":")` e riusare i controlli dell'adattatore. Accettare `built` con ID locale e `published` con ID e digest verificabili nella distribuzione single-platform. Respingere `published-unverified`, failed e indici multiarch senza identità locale. Conservare il tag del report. D2b verifica l'identità sul nodo. Per una fixture distinta con tag 001 testare `assert cp["image"]["tag"] == "001"` e il rifiuto di ogni stato non supportato. Lasciare namespace, risorse e segreti al deploy.
- [ ] Eseguire `scripts/tests/test_helm_values.py scripts/tests/test_helm_rust.py` e passare i valori di test a Helm. Controllare che il Deployment riporti immagine e runtime attesi. Le ricette local-demo usano il provider container e servono solo alla prova di conversione. Commit `Derive Helm values from Java and Rust distributions`.

### D2b · Usare i valori della piattaforma in NanoLab

**Files:** N S `tasks/platform.py` (`_helm_release_with_endpoint`), `tasks/components/helm.py`, `plans/validate.py`, `tasks/recipes/{workflow,remote,validation}.py`. Test T `tasks/components/test_helm.py`, `tasks/recipes/{test_validation,test_remote,test_workflow}.py`, `plans/{test_recipe_validate,test_validate,test_loadtest,test_cli}.py`. Creare S `assets/presets/recipes/validate-k8s-rust.yaml` a partire dal preset JVM, cambiando solo nome, tag e controlPlane con campi consentiti per Rust.

**Interfaces:** `RecipeDistribution.control_plane()` seleziona l'unico server. Il valore di `sdk` determina runtime, `mode` distingue native. Il comando D2 si esegue accanto alla distribuzione completa sul nodo che la conserva. La VM restituisce all'operatore solo il report, senza manifest né binario. Non eseguire direttamente lo script di un artefatto arbitrario.

- [ ] In `test_recipe_helm_inputs` simulare la vera acquisizione della release nei percorsi locale built e remoto published. Verificare su YAML renderizzato `assert container["image"] == component.image.reference`, `assert "JAVA_TOOL_OPTIONS" not in env` per Rust e `assert "--listen" in container["args"]`. Per Java conservare worker, limiti native e porte. I record senza ricetta conservano il percorso attuale.
- [ ] Eseguire le suite di N indicate. Atteso fallimento su Rust perché il codice attuale sostituisce solo repository e tag. Verificare anche la mancata selezione di un modulo richiesto e il rifiuto prima di invocare Helm.
- [ ] Richiamare la CLI di P dal checkout verificato della stessa esecuzione. Usare il percorso di output della build in locale e `remote.output` per la VM, con verifica del digest del report già acquisito. Scrivere il solo JSON di D2 in un file di valori dedicato alla run sul nodo Helm, fuori dalla distribuzione.
- [ ] Aggiungere `-f` a HelmReleaseSpec e rimuovere dalla lista degli override i due `--set` di immagine preesistenti. Rifiutare override di runtime, modules, moduleCapabilities o immagine in conflitto con il report. Conservare policy di pull, namespace, risorse e cleanup. Se il checkout storico manca della CLI supportare il percorso precedente solo per la modalità Java storica.
- [ ] In `test_server_metadata_by_runtime` provare revision, dirty, moduli e build.type incoerenti per ciascun runtime. Preservare i controlli Java su variant e optimization. Rust restituisce PROFILE e OPT_LEVEL reali in `platform/modules/build-metadata/src/server.rs`, mentre il report Gradle espone `component.rust.profile` e normalmente omette variant/optimization.
- [ ] Leggere i metadati Rust anche nelle distribuzioni con immagini, conservando i controlli del formato. Per le due ricette di verifica Rust congelare il profilo release standard, con test `assert (build["variant"], build["optimization"]) == ("release", "3")` dopo riscontro sul canale controllato. Non generalizzare questi valori ad altri profili. Limitare la nuova verifica ai profili effettivamente qualificati. Mantenere il comportamento dei profili già supportati. Riutilizzare la verifica in D4b.
- [ ] Mantenere il contratto Kubernetes di validate con k8s-deployment-provider, build-metadata, sync-queue e servizio warm-echo Java. Limitare gli env specifici del runtime ai parametri supportati. Verificare identità su nodo con `tasks/recipes/kubernetes.py::verify_runtime_image`. Confrontare anche i metadata restituiti dal processo prima dello smoke finale.
- [ ] Eseguire le suite locali. Provare gli stessi tre profili con Minikube e il percorso remoto su VM isolata. Verificare health, digest, chiamata e rimozione delle sole risorse create. Commit N `Deploy the runtime and modules selected by the platform`. Per D2b, D3 e D4 aggiornare il pin di test N a una revisione P contenente le rispettive funzionalità prima di integrare i consumatori. Mantenere sempre allineata la sezione CI gate della README.

### D3 · Logging in piattaforma

**Files:** J → P trasferire i sette file di `deploy/observability/` e `scripts/logging/validate-collection.py`. P aggiorna `scripts/tests/test_logging_deployment.py`. N modifica S `tasks/one_shot/logging.py`, `workbench/platform.py`, `workspace/paths.py`, `plans/validate.py`, `plans/loadtest.py` e `plans/cli.py`. Test T `one_shot/test_logging.py`, `one_shot/test_resources.py`, `plans/test_one_shot_calibration.py`, `soak/test_recipe_observation.py`, `workbench/test_platform.py`, `test_standalone_catalog.py`.

**Interfaces:** spostare il resolver esistente `platform_root(root: Path | None) -> Path | None` da S `plans/validate.py` a `workspace/paths.py` e riusarlo nei chiamanti. Evitare import dai task verso plans. Se la root possiede bom.yaml usare quella, altrimenti `NANOFAAS_PLATFORM_ROOT` se definita, infine la root storica. Una root esplicita incompleta deve fallire quando il logging è richiesto. Passare la root risolta ai consumatori e i file al nodo remoto. Con logging disabilitato la directory è facoltativa.

- [ ] Aggiungere `test_observability_from_platform`. Con due root distinte e `NANOFAAS_PLATFORM_ROOT` impostata verificare `assert platform / "deploy/observability/compose.yaml" in paths` e che la configurazione Loki provenga dalla stessa root. A logging attivo e file assenti attendere errore prima del provisioning. Per entrambi i runtime abilitati verificare `assert env["NANOFAAS_LOG_FORMAT"] == "json"`.
- [ ] Eseguire le suite elencate. Atteso fallimento N sulla root Java. Salvare la prova iniziale.
- [ ] Copiare in P i file versionati, conservando i percorsi relativi dei bind mount. Eseguire `docker compose -f deploy/observability/compose.yaml --profile agent --profile backend config --quiet` con le variabili richieste dal validatore. In ambiente isolato eseguire `python3 scripts/logging/validate-collection.py --output "$(mktemp -d)"`. Richiedere exit 0 e ricevuta di raccolta. Commit P `Own the shared observability stack`.
- [ ] Adattare N con il resolver esistente. Rispettare la root remota dei file trasferiti e i checkout storici autonomi. Trasferire ai nodi solo gli asset della piattaforma selezionata. Testare separatamente il mapping `fluent-bit-journal.conf` → `fluent-bit.conf` usato dal workbench. Verificare i sei preset one-shot {heterogeneous,multifunction} × {calibration,pilot,qualification} parametrizzando i test dei piani, senza avviare sei carichi sperimentali.
- [ ] Ripetere le suite. Con due smoke test isolati, uno per runtime, inviare un evento identificabile, verificarne il recupero da Loki e registrare la prova. Commit N `Read logging assets from the platform checkout`. Conservare gli originali J fino a D5.

### D4 · Avvio rootless e dipendenze Java

**Files:** P riceve da J `deploy/containerd-rootless/{10-nanofaas.conflist,nanofaas.service,start-control-plane.sh}`, `scripts/tests/test_containerd_launcher.py`. N modifica S `tasks/components/bootstrap.py`, `tasks/containerd_maven.py`, `tasks/containerd_rootless.py`, `assets/containerd-rootless/session.sh` e T `tasks/test_containerd_{maven,rootless,session}.py`, `tasks/components/test_bootstrap.py`, `plans/test_containerd_matrix.py`. J modifica `scripts/bootstrap-containerd-dependencies.sh`, `.github/workflows/gitops.yml`, `docs/deployment-containerd.md`.

**Interfaces:** separare la root della piattaforma che contiene launcher e unit dalla root che contiene l'artefatto. Per nuovi avvii usare il percorso assoluto `NANOFAAS_CONTROL_PLANE_ARTIFACT` e mode jvm, native o rust. Native e Rust eseguono il binario direttamente. Il percorso `control-start-distribution` di NanoLab oggi verifica solo JVM. Estenderlo separatamente in D4b.

- [ ] In P testare `test_rootless_command` con nsenter simulato per tutti e tre i mode. Per native e rust verificare `assert argv[-1] == str(artifact)` senza argomenti aggiuntivi. Respingere file non eseguibile, PID non numerico, percorsi relativi e mode sconosciuto. In N verificare `assert f"NANOFAAS_PLATFORM_ROOT={platform}" in command.argv` sul percorso locale e verificare la destinazione remota.
- [ ] In N aggiungere `test_coordinates_at_bom_revision` con commit distinti e working tree modificato. Richiedere `assert actual == pinned_coordinates` per ciascun percorso. File presente ma malformato o SHA inesistente deve fallire.
- [ ] Eseguire i test di P e N elencati. Attesi errori sul mode rust, sulla nuova root e sul nuovo percorso Maven.
- [ ] Copiare e adattare in P unit, launcher, CNI e test. Usare `@NANOFAAS_PLATFORM_ROOT@` in ExecStart e conservare `@NANOFAAS_ROOT@` per WorkingDirectory. Riutilizzare le validazioni e il ramo nativo per Rust. Mantenere il vecchio default JAR soltanto per la modalità jvm storica. Verificare la suite e salvare `Share the rootless launcher across control planes`.
- [ ] In N selezionare la root sul nodo di esecuzione per control-start. Per il percorso senza distribuzione, se `remote_project_dir` è il checkout Java, usare il meccanismo rsync di S `tasks/components/bootstrap.py` per trasferire la sola directory `deploy/containerd-rootless` di P in una radice separata della run, prima di control-start. Non sovrascrivere la directory di asset di N. Trasmettere la radice remota con `NANOFAAS_PLATFORM_ROOT`. In `test_bootstrap.py` verificare ordine del trasferimento e isolamento dal checkout Java. Controllare che ExecStart punti al launcher trasferito, con permesso di esecuzione, e WorkingDirectory al checkout dell'artefatto. Risolvere i marker e preservare il template storico per checkout vecchi. Non aggirare le verifiche di `distribution_launcher.py`.
- [ ] Risolvere `scripts/containerd/dependencies.env` via git show al pin Java, ripiegando su `deploy/containerd-rootless/dependencies.env` solo se il file nuovo è assente a quello SHA.
- [ ] Usare la stessa verifica di percorsi assoluti e permessi sui tre mode. Per Rust conservare gli argv come vettore, senza ripassare dal parsing con `read -a` di `NANOFAAS_CONTROL_PLANE_NATIVE_ARGS`. Verificare gli argomenti con spazi e stringhe vuote. Il comando diretto richiede porte esplicite per un servizio esposto sulla rete della VM.
- [ ] Ripetere i test N inclusi T `tasks/recipes/test_containerd.py`. Verificare su Linux rootless avvio, health e arresto con artefatti JVM, native e Rust dotati del provider containerd. Registrare separatamente il risultato del launcher diretto e del percorso NanoLab JVM. Commit N `Resolve platform launch assets and pinned Java dependencies`.
- [ ] Dopo il passaggio N e la prova sul pin Java precedente, spostare in J il file Maven in `scripts/containerd/dependencies.env`. Aggiornare bootstrap, CI e documentazione. Eseguire `bash -n scripts/bootstrap-containerd-dependencies.sh`, test Python `scripts/tests/test_containerd_repository_selection.py` e job Java con Maven locale. Commit J `Keep containerd Maven coordinates beside the Java bootstrap`.

### D4b · Verifica delle distribuzioni NanoLab sui tre runtime

**Files:** N S `plans/validate.py`, `tasks/recipes/{workflow,remote,validation}.py`, `tasks/containerd_rootless.py`, `assets/containerd-rootless/{distribution_launcher.py,session.sh}`. In S `assets/presets/recipes/` aggiungere `validate-containerd-{native,rust}.yaml`. Test T `plans/{test_recipe_validate,test_containerd_matrix}.py`, `tasks/recipes/{test_validation,test_remote,test_workflow}.py`, `tasks/test_containerd_{session,rootless}.py`.

**Interfaces:** `require_containerd_profile(path: Path) -> None` rifiuta input incompatibili prima della VM. `RecipeDistribution.control_plane()` già riconosce le tre coppie. Il comando `control-start-distribution` riceve la directory `remote.output` e l'hash del report letto dall'operatore. Estrarre `verified_command(output: Path, expected: str) -> tuple[Path, list[str]]` per check e run. Conservare il precedente verify se ha chiamanti. Nessun fallback dal percorso verificato a quello diretto.

- [ ] Riprodurre il flusso reale su VM isolata con registro locale. Usare il profilo validate-containerd-jvm e i due profili candidati con lo stesso catalogo e provider. Mantenere `controlPlane.container`, `build-metadata`, `containerd-deployment-provider` e il prefisso `127.0.0.1:5000/`. Per native usare builder container single-platform, per Rust profile release e args espliciti per entrambi i listener su 0.0.0.0. Eliminare i campi specifici di Java dal profilo Rust. Verificare separatamente il supporto di pubblicazione verso il solo registro effimero.
- [ ] Acquisire fixture da `publishRecipe` con `image.status == "published"` e `files` completi. Usare il task di ricetta sulla VM prima di abilitare lo scenario. `read_distribution(published=True)` esclude `allow_files=True`. Mantenere questa separazione. Il processo sul nodo controlla i file locali del report originale. Il chiamante usa `report_sha256` corrispondente ai byte ricevuti. Non usare fixture di sola compilazione per qualificare questo percorso.
- [ ] Aggiungere `test_rootless_distribution_by_runtime` e `test_profile_before_vm`. Asserire `assert result.returncode == 0` per i tre layout verificati, `assert result.returncode != 0` per report diverso, file manomesso fra check e run, percorso esterno, link, file extra, server duplicato, artefatto nullo o non eseguibile. Provare anche registro errato, modulo mancante e mode ignoto con zero chiamate al provider.
- [ ] Eseguire i test indicati. Fallimenti iniziali attesi in `require_containerd_profile` e nel controllo JVM del launcher. Isolare i vincoli del provider e del profilo dalle limitazioni attuali sul runtime.
- [ ] Condividere il controllo del digest del report e dell'inventario dichiarato. Consentire solo i layout confermati dalle fixture. JVM mantiene il comando attuale. Native esegue `control-plane/application` con le librerie dichiarate e configurazione Spring verificata. Rust esegue `control-plane/nanofaas-control-plane` dopo verifica del manifest e del digest, aggiungendo `control-plane/launch-args.json` come vettore quando presente.
- [ ] Per immagini Rust verificare anche la copia nel rootfs, il file degli argomenti e le librerie elencate. Non eseguire il contenuto del rootfs o del Dockerfile come script. Rigettare file inattesi e percorsi non canonici prima di aprirli. Eseguire sempre una nuova verifica in run.
- [ ] Abilitare in `plans/validate.py` i tre mode qualificati solo dopo le prove degli argv. Conservare i controlli del registro e dei moduli. Rendere selettivi `platform_coordinates` e `repository_for_build` per evitare di richiedere dipendenze Maven del provider Java a una build solo Rust. In S `tasks/containerd_rootless.py` mantenere i limiti del percorso soak diretto separati da quelli del percorso da ricetta.
- [ ] Ripetere test, avvio in VM, verifica metadata e health, invocazione, riavvio e cleanup per ciascun profilo. Se il formato reale o il toolchain della VM è insufficiente, tenere chiuso il percorso interessato e registrare il blocco prima dell'adozione. Commit N separati `Verify rootless distribution commands` e `Enable validated native and Rust scenarios` con relativi test.

### D5 · Kubernetes e rimozione finale

**Files:** P crea `deploy/helm/values-raw.yaml`, modifica H `templates/{rbac,p2p-image-inventory-rbac,control-plane-deployment}.yaml` solo per lacune dimostrate, `scripts/tests/test_helm_control_plane_contract.py`, `README.md`. N S `release/versioning.py`, T `release/test_versioning.py`, `test_product_docs.py`, `.github/workflows/ci.yml`, `README.md`. J `platform/control-plane/app/src/test/java/it/unimib/datai/nanofaas/controlplane/IssueCoverageTest.java`, `scripts/tests/test_{k8s_manifests,containerd_launcher,java_container_images}.py`, `scripts/logging/validate-collection.py`, `deploy/`, `AGENTS.md`, `README.md`, guide operative.

**Interfaces:** H produce i manifest tramite `helm template nanofaas deploy/helm/nanofaas -f deploy/helm/values-raw.yaml -f "$CONTROL_PLANE_VALUES"` con i valori D2 per un'immagine Kubernetes. Per il confronto col manifest statico usare la stessa immagine Java, senza file D2. Aggiungere `--set rbac.nodeImageInventory=true` solo per inventario richiesto.

```yaml
demos: {enabled: false}
prometheus: {create: false}
controlPlane:
  persistence: {enabled: false}
  resources:
    limits: {cpu: 500m, memory: 1Gi}
```

- [ ] Portare i test statici J su output Helm in P. Per entrambi verificare `assert len(objects) == 6` e `assert {"Namespace", "ServiceAccount", "Role", "RoleBinding", "Deployment", "Service"} == kinds`, get/list/watch su endpointslices, inventario nodi list solo su opt-in, un pod e porte 8080/8081. Verificare i worker Java con CPU frazionaria e assenza di flag JVM in Rust.
- [ ] Creare `test_raw_manifest_contract` confrontando nomi, namespace, selector, ServiceAccount, porte, probe, risorse, permessi effettivi e assenza di PVC e Prometheus. Verificare l'inventario opzionale come due soli oggetti in più. Il comando iniziale con solo demos disabilitato produce 13 oggetti. Aggiungere il file di valori sopra dopo il test rosso. Documentare le differenze residue, incluse strategia Recreate, UID/GID 65532, volume emptyDir e nomi dei binding di inventario. Non applicare come upgrade automatico su risorse esistenti. Non cambiare i default del chart per gli altri utenti.
- [ ] In N testare il bump di versione per layout senza deploy, legacy con manifest e legacy con chart incompleto. Usare la presenza di `packaging/Dockerfile.jvm` e l’assenza di `deploy/k8s/` per riconoscere il nuovo layout. Un checkout storico che ha perso un singolo file deve restare un errore. Attesi successo con il nuovo layout, aggiornamento del tag nei vecchi manifest integri, errore nei layout incompleti. In J sostituire le asserzioni di presenza in IssueCoverageTest con `assertFalse(Files.exists(root.resolve("deploy")))` e verifica dei due Dockerfile.
- [ ] Eseguire suite Helm, T `release/test_versioning.py` e `./gradlew :control-plane:test --tests '*IssueCoverageTest'`. Atteso fallimento iniziale N e J. Chiudere in P le sole lacune riprodotte e pubblicare il comando di rendering in README. In N rendere il vecchio manifest condizionale al layout e mantenere i controlli delle versioni storiche.
- [ ] Ripetere test P e N. Prima del taglio collaudare un deployment Kubernetes per runtime con provider k8s, invocazione e teardown in ambiente isolato. Integrare prima P e N con commit `Verify rendered Kubernetes manifests` e `Support Java releases without deployment manifests`.
- [ ] Solo dopo P4 e D1–D4b verdi rimuovere nel branch candidato J i file tracciati trasferiti, i sei YAML statici, i due link temporanei e i test trasferiti. Rimuovere il test temporaneo P2. Aggiornare `docs/{architecture/module-boundaries-and-layout,deployment-containerd,gradle-plugin,observability,recipes}.md`, README dei moduli containerd e p2p e riferimenti operativi correnti. Conservare prove e piani storici.
- [ ] Eseguire in J `python3 scripts/check_guides.py`, test IssueCoverageTest e test immagini Java. Eseguire in P e N le suite modificate. Verificare `git ls-files deploy` vuoto in J e R e cercare riferimenti obsoleti con `git grep -nE 'deploy/(k8s|observability|recipes|containerd-rootless)'` nei cinque checkout. Classificare eccezioni storiche e fixture. Creare il commit candidato J `Retire Java-owned deployment assets`. Prima del merge usare il suo SHA in una BOM di prova e rieseguire la matrice con N puntato al checkout candidato. Nessuna cancellazione in main finché la combinazione senza deploy non funziona.
- [ ] Aggiornare il pin Java in P alla revisione ripulita. Ripetere la matrice P4 e smoke test D3–D5 sul nuovo pin. Commit P `Pin the deployment-independent Java control plane`. Aggiornare quindi N `NANOFAAS_PLATFORM_REV` al commit effettivo di P e il medesimo SHA nella sezione CI gate della README. Il setup di N legge i pin da quella BOM. Eseguire T `test_product_docs.py`, `test_ci_gate.py` e contratti con entrambe le configurazioni, precedente e nuova. Commit N `Adopt the verified platform revision`. In caso di regressione ripristinare prima il pin N, poi BOM e plugin precedenti insieme. Conservare il supporto di lettura storico e lasciare intatti dati e volumi.
