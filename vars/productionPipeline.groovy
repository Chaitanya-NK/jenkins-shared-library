// Production: checks main, builds a version, waits for a person, and puts it on the server.
// If the new version doesn't work, the version before comes back. Every stage uses the same
// commit, even if somebody merges in the meantime.
//
// The job has two parameters (jenkins/jobs.groovy): BUMP (patch, minor, major) for a new
// version, or EXISTING (such as v0.3.0) to put an older one back.
//
// Settings, with their defaults. Commands run with VERSION, SITE, SERVER (user@site) and,
// while deploying, SERVER_KEY (a file with the SSH key) in their environment.
//   site         required, e.g. 'tracklane.chaitanya-nk.com'
//   checks       the same list as CI; image steps always run here
//   publish      'scripts/ci.sh push "$VERSION"'          push the images (logged in to ghcr.io)
//   deploy       'scripts/server.sh deploy "$VERSION"'
//   smoke        'scripts/smoke.sh "$SITE" "$VERSION"'      test the live site
//   rollback     'scripts/server.sh back "$VERSION"'        put the version before back
//   serverReady  'deploy/server/known_hosts'               must exist and not be empty
//   sbom         'reports/*.sbom.json'                     kept with the build
//   serverUser   'ubuntu'
//   registry     'ghcr.io'
//   buildTimeoutMinutes  120   the checks and the image build, which is slow when emulated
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
  ] + config
  // Filled in by the first stage, read by the others.
  def state = [version: '', commit: '', release: true]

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
            if (state.release) {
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
            // Better now than after half an hour of checks.
            if (sh(script: "test -s '${settings.serverReady}'", returnStatus: true) != 0) {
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
              runChecks(settings, state.version, true)
            }
          }
          archiveArtifacts artifacts: settings.sbom, fingerprint: true, allowEmptyArchive: true
        }
      }

      // No agent waits here, so CI goes on meanwhile.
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
          withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_TOKEN')]) {
            withEnv(["VERSION=${state.version}", "REGISTRY=${settings.registry}"]) {
              sh """
                export DOCKER_CONFIG="\$(mktemp -d)"
                trap 'rm -rf "\$DOCKER_CONFIG"' EXIT
                echo "\$REGISTRY_TOKEN" | docker login "\$REGISTRY" --username "\$REGISTRY_USER" --password-stdin
                ${settings.publish}
              """
            }
          }
          withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
            sh "git tag --force ${state.version} ${state.commit} && git push origin ${state.version}"
          }
        }
      }

      stage('Deploy') {
        agent { label 'build' }
        options { timeout(time: 20, unit: 'MINUTES') }
        steps {
          sh "git checkout --quiet --force ${state.commit}"
          withCredentials([sshUserPrivateKey(credentialsId: 'server', keyFileVariable: 'SERVER_KEY')]) {
            withEnv([
              "VERSION=${state.version}",
              "SITE=${settings.site}",
              "SERVER=${settings.serverUser}@${settings.site}",
            ]) {
              sh """
                if ${settings.deploy} && ${settings.smoke}; then
                  exit 0
                fi
                echo "\$VERSION does not work, so the version before comes back."
                ${settings.rollback}
                exit 1
              """
            }
          }
        }
      }
    }
  }
}
