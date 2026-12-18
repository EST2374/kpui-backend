Closes #

## What and why

<!-- What does this change do, and what problem does it solve? Which roadmap item? -->

## Contract

- [ ] No change to `api/openapi.yaml`
- [ ] Changed, additive within `/api/v1`, `info.version` raised, `npx --yes @redocly/cli@2 lint api/openapi.yaml` passes
- [ ] kpui follows: `scripts/sync-openapi.sh --check` in the workspace, and the kpui issue or PR: EST2374/kpui#

## How it was verified

- [ ] `./gradlew verify` on SQLite
- [ ] `./gradlew verify -Pdb=postgres`
- [ ] Tried from a kpui app against `docker compose -f deploy/compose.yaml up` (needed when an app sees the change)

## Privacy

- [ ] No new personal data
- [ ] New personal data: listed in `docs/PRIVACY.md`, covered by export, erasure and retention

<!-- Say plainly what was not checked. New dependencies: name each and why. -->

## Notes for the reviewer

<!-- Trade-offs, follow-ups, anything surprising. -->
