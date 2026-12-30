# Notes for AI coding agents

- `vars/` is the shared library `pipelines`; every project's pipeline loads its `main`, so a
  change reaches all of them. Keep settings backwards compatible, and document new ones in
  README.md ("What the repository provides").
- Pipeline code runs under Jenkins' CPS: use index loops (`for (int i = 0; …)`) around steps,
  and put closure-heavy Groovy (sort, collect with comparators) in `@NonCPS` methods.
- `jenkins/` is the Jenkins that runs it. Settings belong in `jenkins.yaml`, not the browser.
- Secrets never touch the disk: they come from AWS (`jenkins/ci`) through `scripts/secrets.sh`.
- Before committing, run `make check` (needs `shellcheck`, Groovy 2.4 and `python3-yaml`).
- Commits follow Conventional Commits, scopes: library, jenkins, scripts, docs, ci.
