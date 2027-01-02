# Jenkins shared library

One Jenkins on your own machine for all projects, and the pipeline code they share.

- **`vars/`**: the [shared library](https://www.jenkins.io/doc/book/pipeline/shared-libraries/)
  `pipelines`. A project's whole pipeline is one call in its `Jenkinsfile`.
- **`jenkins/`**: the Jenkins that runs it, in Docker. That is a controller, a build agent with
  every tool, and a Docker engine only for the builds. Settings live in code
  ([Configuration as Code](https://www.jenkins.io/projects/jcasc/)), and jobs are made from
  `projects.txt`.

| Project                                                               | Folder in Jenkins   |
| --------------------------------------------------------------------- | ------------------- |
| [Tracklane](https://github.com/Chaitanya-NK/tracklane)                | Tracklane           |
| [Migration Rehearsal](https://github.com/Chaitanya-NK/migration-rehearsal) | Migration Rehearsal |
| [Atrium](https://github.com/Chaitanya-NK/atrium)                      | Atrium              |

Each project gets two jobs:

| Job            | When                         | What                                                                              |
| -------------- | ---------------------------- | --------------------------------------------------------------------------------- |
| **CI**         | Every commit on every branch | All checks; GitHub shows the result next to the commit                            |
| **Production** | When you start it            | All checks on `main`, the images, **your approval**, the deployment, a smoke test, a GitHub Release |

And two jobs at the top, where you tick projects and they run side by side, without building or
deploying anything: **Smoke tests** tests their live sites (see [Smoke tests](#smoke-tests)), and
**Security sweep** looks for secrets and known vulnerabilities (see [Security sweep](#security-sweep)).
**Housekeeping** frees disk on the build agent (see [Housekeeping](#housekeeping)), and
**Credential check** checks that Jenkins' credentials still work (see [Credential check](#credential-check)).

Production's stages: **Choose the version → Check and build → Approve → Publish → Deploy →
Smoke test → Release**. If the new version doesn't start, or fails its smoke test, the version
before comes back and the run fails; there is no GitHub Release for it.

## Smoke tests

**Smoke tests** (at the top of Jenkins) → **Build with Parameters**: a box for each project,
all ticked. For each ticked one, side by side, it checks out the latest release (the newest
`vX.Y.Z` tag) and runs that version's `scripts/smoke.sh "$SITE" "$VERSION"` against the live
site, with `COMMIT` set to the tag's commit. So it passes only if the site is up, works, and runs
exactly the latest release: a site still on an older version after a rollback fails on purpose.
Results are in the Tests tab, one suite per site. One project failing doesn't stop the others.
It never builds, deploys or rolls back anything, so it's safe to run any time.

## Security sweep

**Security sweep** (at the top of Jenkins) → **Build with Parameters**: a box for each project,
all ticked. Each ticked project, side by side, gets three checks, each its own stage:

| Check            | On                                     | Runs                                                        |
| ---------------- | -------------------------------------- | ----------------------------------------------------------- |
| **Secrets**      | `main`: the whole history              | `scripts/ci.sh secrets`                                      |
| **Dependencies** | the latest release: what's live        | `scripts/ci.sh prepare`, then `scripts/ci.sh vulnerabilities` |
| **Images**       | the latest release's images            | `scripts/ci.sh scan "$VERSION"`, if `ci.sh` has a `scan` command |

They are each project's own commands, so a check fails where that project's CI would. Trivy reads
the released images from `ghcr.io`, logged in as Production is to publish, with a database of its own
for each project (two scans sharing one at the same time crash). The run's description
sums up, one line per project, such as *Tracklane v0.3.0: Secrets passed, Dependencies failed,
Images passed*. A failing check doesn't stop the checks after it or the other projects. New
vulnerabilities are found in code that hasn't changed, so run it now and then between releases.
A failure means a release with the fix, the usual way.

## Housekeeping

**Housekeeping** (at the top of Jenkins) → **Build with Parameters** → **Build**. It frees disk
on the build agent ([`resources/housekeeping.sh`](resources/housekeeping.sh)):

| What                | Removed when                                                          |
| ------------------- | --------------------------------------------------------------------- |
| Job workspaces      | unused for 14 days: deleted branches, old jobs (never its own)        |
| `/ci/tmp`           | older than a day: left by builds that were stopped                   |
| The builds' Docker  | stopped containers, images no container uses older than 7 days, build cache unused for 7 days, unused networks and anonymous volumes |
| The pnpm store      | packages no project uses any more                                     |

Everything comes back by itself when a build needs it, only slower once. Tick **DRY_RUN** to see
what it would remove without removing anything. The run's description says how much it freed.
It runs only when you start it. Build history needs no cleaning: every job keeps only its last
20 to 50 runs.

On WSL, disk freed inside Linux stays taken on Windows until the virtual disk is compacted:
`wsl --manage <distro> --set-sparse true` once, or `wsl --shutdown` and compact the `.vhdx`.

## Credential check

**Credential check** (at the top of Jenkins) → **Build with Parameters**: a box for each
credential, all ticked. Side by side, [`resources/credentials.sh`](resources/credentials.sh)
checks each ticked one, without printing it:

| Box               | Checks                                                                         |
| ----------------- | ------------------------------------------------------------------------------ |
| `github`          | GitHub accepts it, it belongs to the credential's username, it has `repo` and `write:packages`, and when it expires |
| `vercel`          | Vercel accepts it, and when it expires                                         |
| `atrium-database` | It connects to Atrium's database (`select current_user`; it reads no data)     |
| `server`          | It logs in to each project's server that has `deploy/server/known_hosts`, checking the server against that file |
| `neon`            | It may read the Neon project of each project that rehearses its migrations     |

A credential that doesn't work fails its stage; one that expires within 14 days makes the run
yellow, so you hear about it before a deploy fails halfway. The run's description has a line for
each. It changes nothing. To replace a credential: `make secrets`, then `make up`.

## Rehearse migrations

A project whose database is on Neon can rehearse a version's migrations on a copy of the
production database before they run for real. Atrium does. `jenkins/jobs.groovy` lists such
projects with their Neon project, and gives each a **Rehearse migrations** job in its folder:

1. Production runs it after **Check and build**, before **Approve**, with the commit it is about
   to release (`COMMIT`). If it fails, nobody is asked to approve and nothing changes. Putting an
   older version back (`EXISTING`) skips it, as it skips **Migrate**.
2. The job checks out that commit and runs its `scripts/rehearse.sh`, with `NEON_API_KEY` (the
   credential `neon`), `NEON_PROJECT_ID`, `DATABASE_URL` (the project's `<folder>-database`
   credential; the copy has the same roles), `REHEARSAL_NAME` and `SUMMARY` (a file for one line
   about the result, which becomes the run's description).
3. The script makes the copy (a Neon branch that expires by itself), migrates it, and deletes it.

Run it by hand any time: it rehearses the newest commit on `main`. The Production stage holds no
build agent while it waits, so with one executor the two don't wait for each other.

## Releases

Every release is a version (`vX.Y.Z`, a Git tag), made from exactly one commit by one
Production run:

| What                       | Where it shows                                                              |
| -------------------------- | --------------------------------------------------------------------------- |
| The version                | the tag, the image tag, the app (health endpoint, and its own UI)           |
| The commit, build and time | `COMMIT`, `RELEASE_BUILD`, `BUILT_AT`: baked into the image, checked live by the smoke test |
| Release notes              | the GitHub Release, grouped from the commit subjects (Conventional Commits) |
| Smoke test results         | the Tests tab of the run (`reports/smoke.xml`), one test per check          |
| Bill of materials          | the run's artifacts (`reports/*.sbom.json`)                                 |

Release notes come from the commit subjects since the version before: `feat:` under Features,
`fix:` under Fixes, `perf:`, `security:`, anything with `!` (such as `feat(api)!:`) under
Breaking changes, and the rest under Other changes. Good subjects make good notes.

**Which version?** `patch` for fixes only, `minor` for anything new, `major` for a change that
breaks what users or API clients rely on. Below 1.0.0, `minor` may break things.

**Putting an older version back:** `EXISTING = v0.3.0` skips the checks, deploys that image again and
runs the smoke test. It makes no release.

## Every day

```bash
make up      # start it, or apply new settings (also after changing projects.txt)
make stop    # stop it, and keep its data
```

It's at <http://jenkins.localhost:18081> (or `JENKINS_PORT` from `.env`), user `admin`. Jenkins asks GitHub for new commits
every minute, because GitHub can't call your machine. **While your machine is off, nothing is
checked or deployed.** The sites keep running.

**To deploy:** open the project's **Production** job → **Build with Parameters** → patch, minor
or major. When the checks pass, it waits up to a day for you to press **Deploy**. To put an
older version back, start it with that version in `EXISTING`.

## Set it up

You need Docker, the AWS CLI, `jq` and `make`. Copy `.env.example` to `.env` and point it at
your AWS profile: `JENKINS_AWS_PROFILE`, default `atrium-infra`, plus `JENKINS_AWS_CONFIG_FILE`
if that profile lives in another config file. Migration Rehearsal's `.env` has the same values
as `REHEARSAL_AWS_PROFILE` and `REHEARSAL_AWS_CONFIG_FILE`. Then sign in: `make aws-login`. The secrets live in AWS Secrets Manager as
`jenkins/ci` (account and region in `settings.env`). Nothing secret is stored on disk.

**Coming from Migration Rehearsal's own Jenkins?** Copy its secrets. Its SSH key for the
server comes along, so its server needs no change:

```bash
make import FROM=rehearsal/ci
```

Stop the old Jenkins in that repository (`docker compose -p rehearsal-jenkins down`). Once
this one works, delete its data with `docker volume rm $(docker volume ls -q --filter label=com.docker.compose.project=rehearsal-jenkins)`.

**Starting fresh?**

```bash
make secrets
```

It asks for:

- your GitHub login;
- a [classic token](https://github.com/settings/tokens/new?scopes=repo,write:packages&description=jenkins)
  with `repo` and `write:packages` (the registry doesn't take fine-grained tokens);
- a password for `admin`.

It makes the SSH keys itself. For Atrium it also asks for a Vercel token, and copies its
database's owner connection string from `atrium/prod` (with the same AWS sign-in). If that
password ever changes, run `make secrets` again and answer `y` to copy it again.

Then `make up`. The first start downloads several GB (Go, Node, Chromium, Trivy…) and takes a
while.

**Every server must know Jenkins' key.** `make key` prints the public key. It goes in each
project's Terraform `ssh_keys`.

## Add a project

1. Add a line to `jenkins/projects.txt`: folder, repository, live site, and the name to show.
   The site gives the project its box in **Smoke tests** and **Security sweep**:

   ```text
   my-app    Chaitanya-NK/my-app    my-app.chaitanya-nk.com    My App
   ```

2. Put a `Jenkinsfile` at the root of that repository:

   ```groovy
   @Library('pipelines') _
   standardPipeline(
     site: 'my-app.chaitanya-nk.com',
     checks: [
       [name: 'Get dependencies', run: 'scripts/ci.sh prepare'],
       [parallel: [
         'Lint and tests': 'scripts/ci.sh test',
         'Secrets in the history': 'scripts/ci.sh secrets',
       ]],
       [name: 'Build image', run: 'scripts/ci.sh image "$VERSION"', images: true],
       [name: 'Scan image', run: 'scripts/ci.sh scan "$VERSION"', images: true],
     ],
   )
   ```

3. If it needs a tool the agent lacks, add it to `jenkins/agent.Dockerfile`.
4. Run `make up`. Jenkins makes a new project's jobs while it starts, a moment before it loads
   the jobs it has, so a new project would only show after the next start: `make up` notices
   and restarts Jenkins once.

### What the repository provides

Production calls these by default; each can be changed in the `Jenkinsfile`:

| Setting       | Default                               | What it must do                                                         |
| ------------- | ------------------------------------- | ----------------------------------------------------------------------- |
| `publish`     | `scripts/ci.sh push "$VERSION"`       | Push the images built by the checks (it runs logged in to `ghcr.io`); `null` when there are none |
| `deploy`      | `scripts/server.sh deploy "$VERSION"` | Start the version on the server, over SSH as `$SERVER` with `$SERVER_KEY` |
| `smoke`       | `scripts/smoke.sh "$SITE" "$VERSION"` | Exit non-zero if the live site doesn't work                             |
| `rollback`    | `scripts/server.sh back "$VERSION"`   | Put the version before back                                             |
| `serverReady` | `deploy/server/known_hosts`           | A file that exists once the server does (checked first)                 |
| `sbom`        | `reports/*.sbom.json`                 | Kept with the build                                                     |
| `junit`       | `reports/*.xml`                       | Test reports, shown in Jenkins                                          |
| `archive`     | none                                  | More files to keep, such as `['apps/web/playwright-report/**']`         |
| `imagesOn`    | every branch                          | Branches where CI also runs the `images: true` checks, such as `['main']` |
| `serverUser`  | `ubuntu`                              |                                                                         |
| `githubRelease` | `true`                              | Publish a GitHub Release with notes after the smoke test passes         |
| `ciTimeoutMinutes`    | `60`                          | How long CI's checks may take                                            |
| `server`      | `true`                                | `false` for a site without a server of its own, such as Vercel: no `serverReady` check, no SSH key, no `SERVER` |
| `secrets`     | `[:]`                                 | `NAME: 'credential-id'` for each secret-text credential that `migrate`, `deploy`, `smoke` and `rollback` get as `$NAME` |
| `migrate`     | none                                  | Runs before Deploy, for new versions only (not with `EXISTING`), such as database migrations |
| `rehearse`    | none                                  | A job in the project's folder that rehearses the migrations first, such as `'rehearse'` (see [Rehearse migrations](#rehearse-migrations)) |
| `buildTimeoutMinutes` | `120`                         | How long Production's checks and image build may take                    |

**Security sweep** runs `scripts/ci.sh` with `prepare`, `secrets`, `vulnerabilities` and, if the
script has it, `scan VERSION`, which must find the released image in the registry when it isn't
on the build agent (Trivy does that by itself).

Commands run with `VERSION` in their environment (`v0.0.0-ci` in CI), and with the build's
identity: `COMMIT`, `BUILT_AT` and `RELEASE_BUILD` (the Production run's number; empty in CI and
when putting an older version back). The image build should bake them in. The smoke test should
check them on the live site. Deploying also sets `SITE`, `SERVER` and `SERVER_KEY`. Versions are Git tags `vX.Y.Z`; Production makes the next one and
pushes the tag.

### Credentials the pipelines can use

| ID       | What                                                                     |
| -------- | ------------------------------------------------------------------------ |
| `github` | Your login and token: clones, commit statuses, tags, `ghcr.io`           |
| `server` | Jenkins' SSH key for the production servers (public half: `make key`)    |
| `vercel` | Atrium: a Vercel token, to deploy and roll back                          |
| `atrium-database` | Atrium: its production database's owner connection string, for migrations |
| `neon`   | Atrium: a Neon API key for its project only, to make and delete the copies migrations are rehearsed on |

All projects share one deploy key. Jenkins holds every project's key anyway, so separate keys
wouldn't make the machine safer. One key keeps setup to one line per server.

## Changing the library

`main` is what every pipeline loads, so a change reaches all projects at their next build.
Run `make check` first; it runs the library's tests in `test/run.groovy` against stubs of
Jenkins' steps. To try a change on one project first, push it to a branch and point that
project's Jenkinsfile at it: `@Library('pipelines@my-branch') _`.

## Good to know

- **Memory:** one build at a time by default, because a build needs about 4 GB. With more to
  spare, set `JENKINS_EXECUTORS=2` before `make up`.
- **Arm images:** servers are Arm (Graviton). The `binfmt` service lets an Intel/AMD machine
  build for Arm, at the cost of a slower dependency install.
- **Builds can't touch your containers:** they have a Docker engine of their own.
- **Who can push can deploy:** whoever can push a branch to a project can run code with these
  credentials, because a branch brings its own Jenkinsfile. Forks are ignored. Give write
  access only to people you'd let deploy.
- **Settings live here:** changes made in Jenkins' browser UI are lost at the next start.
- **Plugin updates:** plugins take their newest versions when the image builds. To update:
  `docker compose -f jenkins/compose.yaml build --pull --no-cache controller`, then `make up`.
