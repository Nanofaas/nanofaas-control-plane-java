# containerd-deployment-provider API

The module re-exports `:deployment-provider-api` from `platform/libs/container-runtime/api`.
Its tests exercise the shared provider contract without loading a backend.

Run `./gradlew -PcontrolPlaneModules=all :containerd-deployment-provider-api:test` from the repository root.
