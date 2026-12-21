# End-to-end validation

NanoFaaS uses the same scenario workflow locally and on remote VMs.

## Container validation

Start Docker, then inspect and run the bundled container scenario:

```bash
export NANOFAAS_FUNCTIONS_ROOT="$(cd ../nanofaas-functions && pwd)"
export NANOFAAS_ROOT="$(cd ../nanofaas && pwd)"
cd ../nanolab
./nanolab.sh plan deployment-lifecycle-container.yaml
./nanolab.sh run deployment-lifecycle-container.yaml
```

## Kubernetes in Multipass

On the first run, explicitly create or reuse the named VM and apply the separately maintained Ansible tasks:

```bash
export NANOFAAS_FUNCTIONS_ROOT="$(cd ../nanofaas-functions && pwd)"
export NANOFAAS_ROOT="$(cd ../nanofaas && pwd)"
cd ../nanolab
./nanolab.sh plan deployment-lifecycle-k8s.yaml \
  --environment multipass.yaml
./nanolab.sh run deployment-lifecycle-k8s.yaml \
  --environment multipass.yaml \
  --provision
```

The result contains k3s, Helm, a local registry, JDK 25 and the repository at `/home/ubuntu/nanofaas`. Subsequent runs omit `--provision`. Failures leave the VM running for diagnosis.

## Remote VM through SSH and Ansible

Copy `packages/nanolab/src/nanolab/assets/presets/environments/external.yaml.example` (in your `nanolab` checkout) to `external.yaml` and set host/user/home. The first run connects over SSH, applies the same idempotent Ansible tasks, and synchronizes the repository; it never creates or destroys the remote VM:

```bash
export NANOFAAS_FUNCTIONS_ROOT="$(cd ../nanofaas-functions && pwd)"
export NANOFAAS_ROOT="$(cd ../nanofaas && pwd)"
(cd ../nanolab && ./nanolab.sh run deployment-lifecycle-k8s.yaml \
  --environment ./external.yaml \
  --provision)
```

Omit `--provision` on subsequent runs.

## Load test

Follow the [NanoLab campaign guide](https://github.com/Nanofaas/nanolab/blob/main/docs/benchmark-campaigns.md)
to choose a profile, inspect the plan and interpret a comparison.
