# containerd-deployment-provider

This server feature registers no CLI commands (`cli=false`). Add the
following selection to the recipe, keeping any other required modules.

```yaml
controlPlane:
  modules: [containerd-deployment-provider]
```

Select only one deployment provider. For functions in `DEPLOYMENT` mode,
start the rootless containerd runtime on Linux. Check the socket path and
permissions from the account running the control plane.

This selection activates the shared [managed deployment commands](../../managed-deployment/cli/README.md).

From the repository root, verify CLI ownership and run the API and server tests.

```sh
python3 scripts/check_components.py
./gradlew -PcontrolPlaneModules=containerd-deployment-provider :containerd-deployment-provider-api:test :control-plane-modules:containerd-deployment-provider:test
```
