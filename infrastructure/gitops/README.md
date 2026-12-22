# DevFlow GitOps repository

Argo CD syncs the cluster from this repository. Nobody edits it by hand: the DevFlow deployment worker commits every release and every rollback.

| Path | What it holds |
|---|---|
| `charts/workload` | The Helm chart every workload uses (an Argo Rollout and its Services) |
| `apps/<team>/<project>/<environment>/values.yaml` | The release: image, strategy and settings rendered from `score.yaml` |
| `apps/<team>/<project>/<environment>/config.json` | Read by the Argo CD ApplicationSet to create one Application per environment |
