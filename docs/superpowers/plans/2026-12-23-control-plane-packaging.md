# Control Plane Packaging Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Produrre immagini JVM, native e Rust da Dockerfile statici con lo stesso flusso Gradle.

**Architecture:** Ogni checkout fornisce `packaging/Dockerfile.<mode>`. Il plugin prepara i file specifici del runtime e riusa la stessa selezione per Docker e Buildx dove supportato. La piattaforma verifica il risultato con ricette v3 e pin espliciti.

**Tech Stack:** Gradle TestKit, JUnit, Rust/Cargo, Python, Docker, Buildx.

**Spec:** [Contratti di packaging e deployment](../specs/2026-12-23-control-plane-delivery-design.md)

## Global Constraints

- Dockerfile statici in `packaging/` nei due control plane. Nessun Dockerfile generato dal plugin per i nuovi checkout.
- Ricette v3 e `distribution.json` v2 invariati. Java 25. Python 3.12 o successivo. Nessuna nuova dipendenza runtime.
- Nessuna rimozione prima della verifica dei consumatori, inclusi i pin precedenti. Nessuna modifica alle ricette delle funzioni o ai dati degli esperimenti.
- Percorsi relativi alla radice indicata. J = `nanofaas-control-plane-java`, R = `nanofaas-control-plane-rust`, G = `nanofaas-gradle-plugin`, P = `nanofaas`, N = `nanolab`. Usare i percorsi reali dei checkout.
- In ciascun repository seguire AGENTS.md. Dove richiesto, aggiornare l'indice, eseguire GitNexus impact upstream sui simboli prima delle modifiche, verificare gli UNKNOWN con ricerche letterali e segnalare HIGH/CRITICAL. Prima di ogni commit eseguire detect_changes completo, controllare `git diff --cached --check` e includere solo i file del passo.

- Immagini Rust e native da artefatto host richiedono Linux. Per R usare il toolchain del checkout (1.100.1 alla baseline), eseguire `cargo fetch --locked` e `cargo fetch --locked --manifest-path tools/architecture/Cargo.toml` prima delle verifiche offline. In P seguire il setup SDK della README con il pin della BOM.

## Review Focus

- P1 · Argomenti Rust assenti, vuoti o sovrascritti conservano significati distinti.
- P1 · Un JSON malformato fallisce prima di aprire porte. Il binario host ignora il file in assenza del riferimento.
- P2 · Il plugin pubblicato continua a costruire JVM e native durante la transizione.
- P3 · Un checkout Rust esterno prevale sulla root e un Dockerfile mancante blocca solo la richiesta di immagine.
- P4 · Il report attesta il binario effettivo e l'immagine corretta anche con build miste.

---

## Mappa e decisione Gradle

R possiede il nuovo Dockerfile e il lettore degli argomenti. J possiede i due Dockerfile esistenti. G usa `src/{main,test}/java/it/unimib/datai/nanofaas/gradle/` per implementazione e test. P governa la compatibilità dei pin. In J e P eseguire i test Python con `uv run --no-project --with pytest --with pyyaml pytest -q` seguito dai percorsi indicati.

G pubblica già un plugin Settings, `ControlPlaneModulesPlugin`, e applica internamente `ControlPlaneModuleProjectPlugin`. `RecipeRole` distingue java, rust, functions, sdks e platform. Conservare ID e ruoli. Limitare la modifica alla preparazione dell'immagine e alla risoluzione del percorso. Se fosse necessario un ciclo di rilascio indipendente, separare prima l'applicazione dei moduli Java dall'assemblaggio, con prove TestKit di applicazione isolata e combinata. Non aggiungere un plugin che duplichi il flusso per Rust.

### P1 · Avvio Rust da file e Dockerfile statico

**Files:** R crea `packaging/Dockerfile.rust`, modifica `platform/control-plane/app/src/main.rs` con test in `#[cfg(test)]`, documenta in `README.md`. Riusa `scripts/stage-control-plane-rootfs.sh`.

**Interfaces:** `fn image_args(args: Vec<String>, path: &std::path::Path) -> Result<Vec<String>, String>`. Solo il vettore esatto `["@/app/launch-args.json"]` legge il file fisso `/app/launch-args.json`, un array JSON di stringhe. Nessuna espansione ricorsiva. Non aprire percorsi passati dall'utente. Il marcatore è riservato e visibile in docker inspect.

- [ ] Scrivere `image_args_preserve_argv`, `image_args_only_on_marker`, `image_args_reject_invalid_file` con queste asserzioni, usando una fixture locale isolata.

```rust
assert_eq!(image_args(marker.clone(), &valid).unwrap(), vec!["a b", "à", "", "a\"b"]);
assert_eq!(image_args(marker.clone(), &empty_array).unwrap(), Vec::<String>::new());
assert_eq!(image_args(vec!["--help".into()], &missing).unwrap(), vec!["--help"]);
assert!(image_args(vec![], &valid).unwrap().is_empty());
for path in [&missing, &malformed, &non_string_array] {
    assert!(image_args(marker.clone(), path).is_err());
}
```

- [ ] Eseguire `cargo test --locked -p nanofaas-control-plane --bin nanofaas-control-plane image_args`. Atteso errore per funzione assente.
- [ ] Implementare con `serde_json` già in uso, prima di help e parsing. Errori su stderr con exit 1. Conservare i parametri espliciti di `docker run` e l'avvio host senza argomenti. Verificare anche la stringa letterale `@/altro`, il marcatore accompagnato da altri argomenti e un argomento vuoto. Il file deve rispettare gli stessi divieti dello schema v3 per NUL, CR e LF.
- [ ] Creare il file seguente. Il contesto è la directory preparata contenente `rootfs/`. Il percorso diretto `scripts/package-control-plane-image.sh` usa import e resta indipendente.

```dockerfile
FROM scratch
COPY rootfs/ /
WORKDIR /data
ENTRYPOINT ["/bin/nanofaas"]
CMD ["@/app/launch-args.json"]
```

- [ ] Ripetere i test e `cargo fmt --all -- --check`. Richiedere esito verde. Verificare su Linux che l'eseguibile ottenuto da `xtask -- build --verify` includa il nuovo avvio anche nella build con moduli composti, usando la prova del CMD di P4 prima del rilascio. Salvare con `git commit -m "Read staged Rust image arguments from a static Dockerfile"`.

### P2 · Migrazione Java compatibile con il plugin pubblicato

**Files:** J sposta `deploy/recipes/Dockerfile.{jvm,native}` in `packaging/`, aggiorna `scripts/tests/test_java_container_images.py`, `tools/native-java/Dockerfile` (commento) e `docs/recipes.md`.

**Interfaces:** stesso contesto di staging. JVM legge `jvm.options` e `launch.args`, Java native esegue `/app/application`. Entrambi mantengono configurazione Spring, directory scrivibile e utente nonroot. I link temporanei servono esclusivamente per compilare il nuovo checkout con 0.2.1.

- [ ] Puntare i test esistenti ai file in packaging. Aggiungere temporaneamente `test_published_plugin_resolves_same_file` per entrambi i modi.

```python
for mode in ("jvm", "native"):
    name = f"Dockerfile.{mode}"
    assert (REPO_ROOT / "deploy/recipes" / name).samefile(REPO_ROOT / "packaging" / name)
```

- [ ] Eseguire i test Python di `scripts/tests/test_java_container_images.py`. Atteso file mancante.
- [ ] Spostare con git mv, senza modificare il contenuto. Ai vecchi percorsi creare link relativi `../../packaging/Dockerfile.<mode>` per il plugin 0.2.1, che già risolve i link. Eliminarli in [D5](2026-12-23-control-plane-deployment.md#d5--kubernetes-e-rimozione-finale).
- [ ] Ripetere la suite, verificare che il builder GraalVM resti invariato e salvare con `git commit -m "Own Java runtime Dockerfiles under packaging"`.
- [ ] Prima del merge ripetere la suite da una copia estratta con `git archive` del commit candidato. Verificare che i due percorsi risolvano lo stesso file e che il link sia interno al checkout. Eseguire la prova B di P4 con 0.2.1.

### P3 · Un solo selettore per le immagini del control plane

**Files:** G modifica `RecipeArtifacts.java`, `RecipeRust.java`, `RecipePluginTest.java`, `RecipeBuildxTest.java`, `RecipeRustTest.java`, `RecipeOutputTest.java`, `README.md`. Verificare anche `RecipeTasks.java` per le descrizioni dei comandi.

**Interfaces:** in RecipeArtifacts usare `static Path controlPlaneDockerfile(Path checkout, String mode)`. Passare il checkout corretto da register a dockerBuild e buildxSource, usando `rust.checkout()` per Rust e `rootDir` per Java. Conservare separato il contesto `output.resolve(target.stagingDir())`. Risolvere il percorso prima di costruire gli argv, con una sola funzione anche per `-PnanofaasRustDir`. Non applicare le regole del control plane ai target del catalogo.

- [ ] Aggiungere in RecipePluginTest `staticControlPlaneDockerfile` parametrizzato sui tre modi e `rustImageArguments`. Preparare file reali nei checkout fixture. Mantenere i test su funzioni, servizi, override `nanofaasRustDir`, hash alterato e builder nativo. Per le immagini verificare queste proprietà.

```java
assertThat(command).containsSubsequence("-f", checkout.resolve("packaging/Dockerfile." + mode).toString());
assertThat(staged.resolve("Dockerfile")).doesNotExist();
assertThat(staged.resolve("rootfs/app/launch-args.json")).hasContent(expectedJson); // solo Rust
```

- [ ] In Rust provare omissione → `["--listen","0.0.0.0:8080","--management-listen","0.0.0.0:8081"]`, lista vuota → `[]`, argomenti espliciti → stesso array, incluse stringhe con spazi. In `missingDockerfileOnlyFailsImage` asserire successo del solo artefatto e fallimento della build immagine prima di Docker, con percorso mancante nel messaggio.
- [ ] Eseguire `./gradlew test --tests '*RecipePluginTest' --tests '*RecipeBuildxTest' --tests '*RecipeRustTest'`. Atteso errore sui vecchi percorsi o sul CMD generato.
- [ ] Usare il selettore per `target.controlPlane()` e packaging di artefatti già compilati. Validare il percorso prima di `RecipeOutput.claim` se la build richiede davvero l'immagine. Verificare con un file sentinella che una richiesta invalida non svuoti l'output precedente. Mantenere `deploy/recipes` nei checkout functions. Nessuna nuova modalità Buildx per Rust.
- [ ] Separare in RecipeBuildxTest i casi native. Per Docker con builder container e singola architettura verificare sia lo stadio di compilazione in `tools/native-java/Dockerfile` sia il successivo packaging statico. Per Buildx con `containerBuilt()` verificare `--target recipe-native`, contesto recipe e `artifact == null`. Il percorso Buildx integrato costruisce l'immagine direttamente. Mantenere il test di parità fra il suo stadio finale e `packaging/Dockerfile.native`.
- [ ] In `RecipeRust.assemble` sostituire la scrittura del Dockerfile con il JSON sotto `rootfs/app/` usando lo stesso array serializzato per il file host esplicito. Conservare `.dockerignore`, preparazione rootfs, verifica manifest e hash della copia privata. Nessuna scrittura d'immagine in assenza di container. Conservare il file host solo per argomenti espliciti.
- [ ] Verificare che `RecipeEvidence.finish` inventari `rootfs/app/launch-args.json` e il suo SHA-256, e che il report aggregato trasferisca quel file. Provare due build consecutive nella stessa destinazione con argomenti espliciti e poi assenti per escludere residui.
- [ ] Eseguire `./gradlew check`. Richiedere suite verdi incluse `ControlPlaneModulesPluginTest`, `RecipePlatformTest` e test dei ruoli indipendenti. Aggiornare README con il requisito sui nuovi checkout. Salvare con `git commit -m "Resolve static control plane Dockerfiles from their checkout"`.

### P4 · Verifica incrociata e adozione

**Files:** P `tests/assembly.py`, `tests/test_ci.py`, `.github/workflows/plugin-compatibility.yml`, `.github/workflows/mixed-distribution.yml`, `bom.yaml`, `gradle.properties`, `README.md`. G, J, R `gradle.properties` nei rispettivi rilasci.

**Interfaces:** confrontare due build della stessa BOM candidata, variando soltanto G. La baseline storica usa la sua versione pubblicata. Nessuna promessa di compatibilità del nuovo plugin con checkout Rust privi del Dockerfile. Usare soltanto immagini locali e namespace Docker isolati per questi test.

| Prova | Input | Evidenza richiesta |
|---|---|---|
| A | BOM attuale, G 0.2.1 | Risultato iniziale riproducibile con pin originali |
| B | Commit P1 e P2 nella BOM candidata, G 0.2.1 | Stesso comportamento di A per i casi coperti. Nessun aggiornamento functions o sdks |
| C | Esatta BOM B e `-PnanofaasPluginDir=/percorso/assoluto` di P3 | Stesso comportamento di B. Nuovi percorsi e CMD attesi |
| D | Plugin pubblicato e pin J/R aggiornati | Ripetizione di C senza override locali, poi riesecuzione al taglio D5 |

- [ ] In `tests/assembly.py` aggiungere `test_rust_recipe_image_arguments` per local-demo-rust, leggendo `Config` via `docker image inspect` sull'ID verificato nel report e il file via `docker create` e `docker cp`. Eliminare solo quel container in finally.

```python
assert config["Entrypoint"] == ["/bin/nanofaas"]
assert config["Cmd"] == ["@/app/launch-args.json"]
assert json.loads(embedded) == recipe["controlPlane"]["args"]
```

- [ ] Eseguire la nuova prova su B una volta prima di attivarla nella linea candidata. Deve fallire sul vecchio CMD. Cercare consumatori diretti di `Config.Cmd` nei repository e verificare che nessuno usi l'array per ricostruire gli argv. Se un consumatore ne dipende, aggiornarlo prima della pubblicazione.
- [ ] In `plugin-compatibility.yml` mantenere published e candidate con lo stesso checkout di piattaforma. Dopo la demo Rust eseguire esplicitamente `uv run --no-project --with pytest --with pyyaml pytest -q tests/assembly.py -k test_rust_recipe_image_arguments` per C. Dopo D eseguire anche nei job demos ordinari. Il filtro attuale `-k local-demo` salta il test nuovo. Aggiornare `tests/test_ci.py` per controllare che ogni prova sia selezionata e conservare la copertura esatta dei profili.
- [ ] Eseguire in B, C e D da checkout puliti e daemon Docker isolati per prova, `./gradlew assembleRecipe -Precipe=recipes/<nome>.yaml` con core-java e core-rust senza immagine, local-demo e local-demo-rust con immagini. In C aggiungere lo stesso override a ogni comando. Confrontare moduli, componenti, file verificati, pin e identificatori locali. Verificare i test `tests/assembly.py` nello stesso job che produce gli output corrispondenti.
- [ ] Provare separatamente su Linux `one-shot-local-native` con builder container e due ricette minime del solo server con `modules: []`, `container: {image: control-plane}`, `build: {mode: native, builder: host}` per native e `build: {mode: jvm}` per JVM. Usare GraalVM 25 per host. Richiedere health e coerenza report/immagine. Non aggiungere queste ricette di prova ai profili della BOM.
- [ ] Avviare in Docker Rust **senza** parametri aggiuntivi con una ricetta contenente `args: ["--dump-config", "--metrics-profile=basic"]`. Richiedere exit 0 e configurazione attesa. Ripetere con args omessi, lista vuota e porte personalizzate. Confrontare B e C, comprese le porte di ascolto. Eseguire anche `docker run --rm "$image" --help` per provare la sostituzione del CMD. Il test esistente di `scripts/test-mixed-distribution.py` usa parametri Helm espliciti e da solo salterebbe il nuovo percorso.
- [ ] Provare entrambe le demo con `python3 scripts/smoke_compose.py build/recipes/<nome>/distribution.json --probe python:3.12-alpine` sui runner isolati. Richiedere avvio e invocazione. Verificare anche `scripts/test-mixed-distribution.py` con i parametri del job demos.
- [ ] Solo dopo B e C verdi, rilasciare G tramite il processo del repository. Aggiornare `nanofaasGradlePluginVersion` in J e `nanofaasPluginVersion` in R, quindi in P `pluginVersion` della BOM, `nanofaasPluginVersion` e revisioni dei componenti verificate. Verificare i pin functions e sdks invariati. In caso di incompatibilità fermare l'adozione e isolare il cambiamento richiesto. Evitare di cambiare il numero di versione del server per uno spostamento di file.
- [ ] Eseguire in P `./gradlew check` e test Python `tests scripts/tests` con binari Rust richiesti come in [D1](2026-12-23-control-plane-deployment.md#d1--capacità-comuni-nel-chart). Ripetere D. Usare commit separati per repository `Adopt static control plane packaging`. Conservare i pin B e A per rollback. Non rimuovere i link Java prima della verifica D5.
