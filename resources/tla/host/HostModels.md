# Host models with the Babashka identity

The Vis repository keeps the models of the host: worker lifecycle, grant epochs,
snapshot persistence, block execution, runtime activation and runtime selection.
Those models name two abstract runtime slots, A and B, and no concrete runtime.
This directory binds slot B to this runtime and checks the same models here.

- `GuestRuntimeIdentity.tla` is the binding. It is the only module of that name
  on the module path, because the lock does not list the neutral one of Vis.
- `host-models.lock` pins the Vis commit and the SHA-256 of each model file.
  `bin/check-tla` downloads the files to `~/.cache/vis-tla/host-models/<commit>/`
  and refuses a file with a different digest.
- Each `Host<Model>.tla` extends one pinned model. Each config is the Vis config
  for this slot. A config changes only together with the lock.

Facts that the binding states about this runtime:

- The runtime ID is `babashka` and the state format is `vis-babashka-json`
  (`vis-runtime-session-preview.json`, `session.state.format_id`).
- The host does not audit the sandbox policy over RPC before a block of this
  runtime. `HostSandboxGrantEpoch` starts from that slot.
- The host does not save the state after a guest error of this runtime.
- A session without a runtime ID does not get this runtime.

| Config | Vis config | Result | Distinct states |
| --- | --- | --- | --- |
| `HostWorkerLifecycle.cfg` | `WorkerLifecycle.guest-b.cfg` | PASS, exhaustive | 10,180,843 |
| `HostSandboxGrantEpoch.cfg` | `SandboxGrantEpoch.no-audit-rpc.cfg` | PASS, exhaustive | 65,403 |
| `mutants/HostSandboxGrantEpoch_StaleAdmission.cfg` | `mutants/SandboxGrantEpoch_StaleNoAuditRpcAdmission.cfg` | FAIL `CurrentGrantAtEntry` | 1,348 |
| `HostSandboxPersistence.cfg` | `SandboxPersistence.manifest.cfg` | PASS, exhaustive | 684 |
| `HostBlockExecution.evidence.cfg` | `BlockExecution.evidence.cfg` | PASS, exhaustive | 20 |
| `HostBlockExecution.rollback.cfg` | `BlockExecution.rollback.cfg` | PASS, exhaustive | 24 |
| `HostRuntimeActivation.cfg` | `RuntimeActivation.adversarial.cfg` | PASS, exhaustive | 129,020 |
| `HostRuntimeSelectionPrompt.cfg` | `RuntimeSelectionPrompt.adversarial.cfg` | PASS, exhaustive | 29,602 |

The state counts are equal to the counts of the neutral models in Vis. A
different count after a new lock means that the config and the model differ.

## Take a newer Vis commit

    VIS_TLA_HOST_MODELS=<vis>/resources/tla/runtime bin/check-tla --relock <commit> --only host/

Copy each changed Vis config to its file here, then run the command. Use a commit
that is on the Vis `main` branch: the check without `VIS_TLA_HOST_MODELS` downloads it.
