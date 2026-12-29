# Container runtime

Shared deployment contracts and implementation primitives. The application selects a provider.

| Directory | Gradle project | Kind |
| --- | --- | --- |
| `../../modules/k8s-deployment-provider/` | `:control-plane-modules:k8s-deployment-provider` | selectable module, default backend |
| `../../modules/container-deployment-provider/` | `:control-plane-modules:container-deployment-provider` | selectable module (`container-local`, Docker-compatible) |
| `../../modules/containerd-deployment-provider/` | `:control-plane-modules:containerd-deployment-provider` | selectable module (rootless containerd) |
| `./` | `:container-runtime` | library shared by the three backends |
| `./api/` | `:deployment-provider-api` | contracts shared by all three backends |

The backends conflict with one another: select at most one, by its module ID (`-PcontrolPlaneModules=...`),
never by directory name. Each backend's `README.md` documents its configuration.
