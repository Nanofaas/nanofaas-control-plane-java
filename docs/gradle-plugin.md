# NanoFaaS Gradle build plugin

Build composition is maintained in
[`Nanofaas/nanofaas-gradle-plugin`](https://github.com/Nanofaas/nanofaas-gradle-plugin).
Its README provides the installation tutorial, development instructions and Plugin
Portal release procedure.

## Build against the separate protocol libraries

The Java host uses the [SDK catalog](https://github.com/Nanofaas/nanofaas-sdks)
as a Gradle included build. The first online invocation requires Git and
checks out the tag from `nanofaasSdkVersion` in
`$GRADLE_USER_HOME/nanofaas/protocol/<commit>/sdk`. The settings
script checks the catalog version, `nanofaasSdkCommit` and working tree
before loading the build. An offline run requires a prepared checkout.
Changing pins creates a separate checkout. Gradle never resets a modified checkout.

The server consumes `invocation-api` through common and `logging-runtime`
directly. The CLI inherits the invocation types. The dispatcher tests use
`sdk-java` from that same checkout to avoid duplicate protocol classes.

For a platform build or a different SDK release, pass both a trusted, clean
checkout and its independently verified full Git revision. In this mode the
catalog at the supplied commit determines the version.

```sh
./gradlew -PnanofaasProtocolSdkDir="$SDK_REPO" \
  -PnanofaasProtocolSdkRevision="$SDK_SHA" \
  :common:test :control-plane:bootJar :nanofaas-cli:installDist
```

Java uses `nanofaasGradlePluginVersion` for the published marker and
`-PnanofaasGradlePluginDir` for an explicit plugin checkout.

## Ownership

| Location | Responsibility |
| --- | --- |
| External plugin repository | Module discovery and constraints, OpenAPI composition, recipe build logic, recipe v3 JSON Schema and plugin tests |
| `packaging/Dockerfile.jvm` and `packaging/Dockerfile.native` | NanoFaaS packaging and runtime-image policy |
| `tools/native-java/` and `scripts/install-graalvm.sh` | NanoFaaS native container builder and GraalVM installation |
| `tools/build-tests/` | Tests of NanoFaaS's actual module descriptors and PMD dead-code rules |

The schemas are included in the plugin JAR; recipe validation reads them locally.
Each control plane owns the static Dockerfiles for its runtime. The Java
checkout retains compatibility links under `deploy/recipes/` for plugin
0.2.1 while the platform qualifies the new paths.

## Versioned dependency

`settings.gradle` applies the **settings plugin**
`io.github.nanofaas.build`. Its version is pinned by
`nanofaasGradlePluginVersion` in the root `gradle.properties`. This checkout uses `0.2.1`.
Gradle resolves it from the Gradle Plugin Portal, with Maven Central available for
transitive dependencies. Java package names remain `it.unimib.datai.nanofaas.gradle`.

Build mixed v3 distributions in the [platform checkout](https://github.com/Nanofaas/nanofaas).
The settings plugin validates local recipes against schema v3. Use
`assembleRecipeCli` for a standalone [Java CLI ZIP](recipes.md#recipe-selected-java-cli)
or add the optional `cli` field to include it in full assembly.

The plugin resolves [only the Java modules listed in a recipe](recipes.md#verify-a-java-selection),
checks their tests during assembly and records resolved identities and versions
in the distribution report. NanoFaaS sets `nanofaasExplicitModuleDependencies=true`
so descriptors validate module selection and Gradle build files declare dependencies on APIs.

## Work on both repositories

Clone the plugin beside NanoFaaS, then select the checkout explicitly:

```bash
git clone https://github.com/Nanofaas/nanofaas-gradle-plugin.git ../nanofaas-gradle-plugin
./gradlew validateRecipe -Precipe=recipes/cli-core.yaml -PnanofaasRole=java \
  -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
./gradlew -p tools/build-tests test \
  -PnanofaasGradlePluginDir=../nanofaas-gradle-plugin
```

`nanofaasGradlePluginDir` accepts a relative path from the NanoFaaS root or an
absolute path. It replaces Portal resolution with a composite build of that
checkout, including the implementation dependency used by the build integration
tests. Ordinary builds do not depend on the presence of a sibling checkout.
For repeated development you can set the absolute path in your **user-level**
`~/.gradle/gradle.properties`; keep machine-specific paths out of repository files.

The plugin has its own wrapper and tests. Run them from the plugin checkout:

```bash
./gradlew build validatePlugins
./gradlew pmdMain
```

`./gradlew test` in NanoFaaS continues to run NanoFaaS's build integration tests;
the plugin's independent suite runs in its own CI. Do not run builds concurrently
when they compile into the same plugin checkout's `build/` directory.

## Plugin releases

The plugin repository publishes its own releases: a `v<version>` tag runs its CI,
which verifies the standalone build and published Maven marker, then publishes to
the Gradle Plugin Portal. No Portal credentials belong in NanoFaaS CI.

Pin a new release by updating `nanofaasGradlePluginVersion` and checking the real
recipes and `tools/build-tests` before merging. Until the release is available on
the Portal, use the checkout override above.
