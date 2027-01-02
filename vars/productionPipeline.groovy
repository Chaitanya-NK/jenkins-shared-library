// Production: checks main, builds a version, waits for a person, puts it on the server, tests
// the live site, and publishes a GitHub Release. If the new version doesn't work, the version
// before comes back. Every stage uses the same commit, even if somebody merges meanwhile.
//
// The job has two parameters (jenkins/jobs.groovy): BUMP (patch, minor, major) for a new
// version, or EXISTING (such as v0.3.0) to put an older one back.
//
// Every command runs with the build's identity in its environment:
//   VERSION      v1.2.3
//   COMMIT       the full Git commit
//   BUILT_AT     when this run started, UTC (ISO 8601)
//   RELEASE_BUILD  the number of the Production run that built it (empty when EXISTING)
// Deploying adds SITE, SERVER (user@site) and SERVER_KEY (a file with the SSH key), and each
// variable named in secrets.
//
// Settings, with their defaults:
//   site         required, e.g. 'tracklane.chaitanya-nk.com'
//   checks       the same list as CI; image steps always run here
//   publish      'scripts/ci.sh push "$VERSION"'          push the images (logged in to ghcr.io)
//   deploy       'scripts/server.sh deploy "$VERSION"'
//   smoke        'scripts/smoke.sh "$SITE" "$VERSION"'      test the live site; it may write
//                                                         JUnit to reports/smoke*.xml
//   rollback     'scripts/server.sh back "$VERSION"'        put the version before back
//   serverReady  'deploy/server/known_hosts'               must exist and not be empty
//   sbom         'reports/*.sbom.json'                     kept with the build
//   serverUser   'ubuntu'
//   registry     'ghcr.io'
//   buildTimeoutMinutes  120   the checks and the image build, which is slow when emulated
//   githubRelease        true  publish a GitHub Release with notes from the commits
//   server       true                                       false: no server of its own (such as
//                                                         Vercel): no serverReady check, no SSH key
//   publish      may be null: no images to push (the version's tag is still pushed)
//   secrets      [:]   NAME: 'credential-id' for each secret-text credential that migrate,
//                      deploy, smoke and rollback get as the variable NAME
//   migrate      null  a command run before Deploy, for new versions only (such as database
//                      migrations); it should be safe to run again
//   rehearse     null  a job in the project's folder that rehearses the migrations of the commit
//                      (COMMIT) on a copy of the database, such as 'rehearse': it runs before
//                      Approve, for new versions only, and if it fails nobody is asked
def call(Map config) {
  if (!config.site) {
    error 'standardPipeline needs site, such as site: "example.chaitanya-nk.com".'
  }
  def settings = [
    publish: 'scripts/ci.sh push "$VERSION"',
    deploy: 'scripts/server.sh deploy "$VERSION"',
    smoke: 'scripts/smoke.sh "$SITE" "$VERSION"',
    rollback: 'scripts/server.sh back "$VERSION"',
    serverReady: 'deploy/server/known_hosts',
    sbom: 'reports/*.sbom.json',
    serverUser: 'ubuntu',
    registry: 'ghcr.io',
    buildTimeoutMinutes: 120,
    githubRelease: true,
    server: true,
    secrets: [:],
    migrate: null,
    rehearse: null,
  ] + config
  // Filled in by the first stage, read by the others.
  def state = [version: '', commit: '', previous: '', builtAt: '', release: true]

  pipeline {
    agent none

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '50', artifactNumToKeepStr: '20'))
      timestamps()
    }

    stages {
      stage('Choose the version') {
        agent { label 'build' }
        steps {
          sh 'git clean -fdx --exclude=node_modules'
          withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
            sh 'git fetch --quiet --tags --force origin'
          }
          script {
            def existing = (params.EXISTING ?: '').trim()
            state.release = existing == ''
            state.builtAt = sh(script: 'date -u +%Y-%m-%dT%H:%M:%SZ', returnStdout: true).trim()
            if (state.release) {
              state.previous = nextVersion.latest()
              state.version = nextVersion(params.BUMP ?: 'patch')
              state.commit = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
            } else {
              if (!(existing ==~ /v\d+\.\d+\.\d+/)) {
                error 'A version looks like v0.1.0.'
              }
              sh "git rev-parse --verify --quiet 'refs/tags/${existing}'"
              state.version = existing
              state.commit = sh(script: "git rev-parse 'refs/tags/${existing}^{commit}'", returnStdout: true).trim()
            }
            currentBuild.displayName = "${state.version} (#${env.BUILD_NUMBER})"
            currentBuild.description = state.release ?
              "New: ${state.version} from ${state.commit.take(7)}" + (state.previous ? " (after ${state.previous})" : '') :
              "Again: ${state.version} (${state.commit.take(7)})"
            // Better now than after an hour of checks.
            if (settings.server && sh(script: "test -s '${settings.serverReady}'", returnStatus: true) != 0) {
              error "There is no server yet: ${settings.serverReady} is missing or empty."
            }
          }
        }
      }

      stage('Check and build') {
        when {
          beforeAgent true
          expression { state.release }
        }
        agent { label 'build' }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          script {
            timeout(time: settings.buildTimeoutMinutes as int, unit: 'MINUTES') {
              runChecks(settings, state.version, true, identity(state))
            }
          }
          archiveArtifacts artifacts: settings.sbom, fingerprint: true, allowEmptyArchive: true
        }
      }

      // No agent waits here, so CI goes on meanwhile.
      // The job takes the build agent itself, so this stage holds none: with one executor, it
      // would wait for itself. A failed rehearsal stops the run here.
      stage('Rehearse migrations') {
        when {
          beforeAgent true
          expression { state.release && settings.rehearse }
        }
        steps {
          script {
            def rehearsal = build job: settings.rehearse, wait: true, propagate: true,
              parameters: [string(name: 'COMMIT', value: state.commit)]
            echo "Rehearsed: ${rehearsal.description ?: ''} (${rehearsal.absoluteUrl})"
          }
        }
      }

      stage('Approve') {
        options { timeout(time: 1, unit: 'DAYS') }
        steps {
          script {
            input message: "Put ${state.version} on ${settings.site}?", ok: 'Deploy'
          }
        }
      }

      stage('Publish') {
        when {
          beforeAgent true
          expression { state.release }
        }
        agent { label 'build' }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          script {
            if (settings.publish) {
              withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_TOKEN')]) {
                withEnv(identity(state) + ["REGISTRY=${settings.registry}"]) {
                  sh """
                    export DOCKER_CONFIG="\$(mktemp -d)"
                    trap 'rm -rf "\$DOCKER_CONFIG"' EXIT
                    echo "\$REGISTRY_TOKEN" | docker login "\$REGISTRY" --username "\$REGISTRY_USER" --password-stdin
                    ${settings.publish}
                  """
                }
              }
            }
          }
          withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
            sh "git tag --force ${state.version} ${state.commit} && git push origin ${state.version}"
          }
        }
      }

      // Before the new code goes live, so it finds the database it expects. A version put back
      // with EXISTING skips it: migrations only add, so older code still runs.
      stage('Migrate') {
        when {
          beforeAgent true
          expression { state.release && settings.migrate }
        }
        agent { label 'build' }
        options { timeout(time: 15, unit: 'MINUTES') }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          script {
            onServer(settings, state) {
              sh settings.migrate
            }
          }
        }
      }

      stage('Deploy') {
        agent { label 'build' }
        options { timeout(time: 20, unit: 'MINUTES') }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          script {
            onServer(settings, state) {
              sh """
                if ${settings.deploy}; then
                  exit 0
                fi
                echo "\$VERSION did not start, so the version before comes back."
                ${settings.rollback}
                exit 1
              """
            }
          }
        }
      }

      stage('Smoke test') {
        agent { label 'build' }
        options { timeout(time: 10, unit: 'MINUTES') }
        steps {
          sh "git checkout --quiet --force ${state.commit} && rm -rf reports/smoke*.xml"
          script {
            def passed = false
            try {
              onServer(settings, state) {
                sh settings.smoke
              }
              passed = true
            } finally {
              junit testResults: 'reports/smoke*.xml', allowEmptyResults: true
              if (!passed) {
                echo "The live site fails its smoke test, so the version before comes back."
                onServer(settings, state) {
                  sh settings.rollback
                }
              }
            }
          }
        }
      }

      stage('Release') {
        when {
          beforeAgent true
          expression { state.release && settings.githubRelease }
        }
        agent { label 'build' }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
            sh 'git fetch --quiet --tags --force origin'
          }
          script {
            def notes = releaseNotes(
              version: state.version, previous: state.previous, commit: state.commit,
              build: env.BUILD_NUMBER, builtAt: state.builtAt, site: settings.site,
            )
            writeFile file: "reports/${state.version}.md", text: notes, encoding: 'UTF-8'
            archiveArtifacts artifacts: "reports/${state.version}.md"
            githubRelease(tag: state.version, notes: notes)
          }
        }
      }
    }
  }
}

// What the commands know about the build they belong to.
List identity(Map state) {
  return [
    "VERSION=${state.version}",
    "COMMIT=${state.commit}",
    "BUILT_AT=${state.builtAt}",
    "RELEASE_BUILD=${state.release ? env.BUILD_NUMBER : ''}",
  ]
}

// Runs body with the build's identity, the site, the server's address and SSH key (unless
// server is false), and the secrets the project asked for.
def onServer(Map settings, Map state, Closure body) {
  def bindings = []
  def vars = identity(state) + ["SITE=${settings.site}"]
  if (settings.server) {
    bindings << sshUserPrivateKey(credentialsId: 'server', keyFileVariable: 'SERVER_KEY')
    vars << "SERVER=${settings.serverUser}@${settings.site}"
  }
  def names = (settings.secrets ?: [:]).keySet() as List
  for (int i = 0; i < names.size(); i++) {
    bindings << string(credentialsId: settings.secrets[names[i]], variable: names[i])
  }
  withCredentials(bindings) {
    withEnv(vars) {
      body()
    }
  }
}
