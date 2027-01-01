// A security sweep, for the projects ticked on the Security sweep job (jenkins/jobs.groovy
// makes it from projects.txt). Each ticked project, side by side on the build agent, gets
// three checks, each its own stage:
//   Secrets        scripts/ci.sh secrets on main: the whole Git history, today's ignore list
//   Dependencies   scripts/ci.sh prepare, then vulnerabilities, on the latest release (the
//                  newest vX.Y.Z tag): the libraries that are live now
//   Images         scripts/ci.sh scan "$VERSION" on the latest release, if its ci.sh has a
//                  scan command: Trivy reads the released images from the registry
// It uses each project's own commands, so it fails where that project's CI would. One check
// failing doesn't stop the others, and one project doesn't stop another. Nothing is built,
// pushed or deployed: new problems in code that hasn't changed show up here between releases.
//
// projects: [[folder:, repo: 'Owner/name', site:, title:]]
def call(Map config) {
  def projects = config.projects ?: []

  pipeline {
    agent none

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '30'))
      timestamps()
    }

    stages {
      stage('Security sweep') {
        agent { label 'build' }
        options { timeout(time: 45, unit: 'MINUTES') }
        steps {
          script {
            def chosen = smokePipeline.picked(projects, params)
            if (!chosen) {
              error 'Tick at least one project.'
            }
            def results = [:]
            def branches = [failFast: false]
            for (int i = 0; i < chosen.size(); i++) {
              def project = chosen[i]
              results[project.title] = [:]
              branches[project.title] = { stage(project.title) { sweepOne(project, results[project.title]) } }
            }
            try {
              parallel branches
            } finally {
              def lines = summary(results)
              currentBuild.description = lines.join(' · ') // plain text, and Jenkins folds new lines into spaces
              echo "What the sweep found:\n${lines.join('\n')}"
            }
          }
        }
      }
    }
  }
}

// One project's checks, in a folder of its own. found gets each check's outcome.
def sweepOne(Map project, Map found) {
  dir("security/${project.folder}") {
    git url: "https://github.com/${project.repo}.git", credentialsId: 'github', branch: 'main'
    withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
      sh 'git fetch --quiet --tags --force origin'
    }
    def version = nextVersion.latest()
    found.version = version ?: 'no release'

    check('Secrets', found) {
      sh 'scripts/ci.sh secrets'
    }

    if (!version) {
      error "${project.title} has no release yet, so there is nothing live to check."
    }
    sh "git checkout --quiet --force ${version}"
    echo "${project.title}: checking ${version}, the latest release"

    check('Dependencies', found) {
      sh 'scripts/ci.sh prepare && scripts/ci.sh vulnerabilities'
    }

    if (sh(script: "grep -Eq '^[[:space:]]+scan\\)' scripts/ci.sh", returnStatus: true) != 0) {
      found.Images = 'none to scan'
      return
    }
    check('Images', found) {
      // Trivy finds the image missing from the build agent's Docker and reads it from the
      // registry, logged in as Production is to publish. The server runs Arm. Each project
      // keeps its own Trivy database: two scans side by side sharing one crash while one
      // replaces the file the other is reading.
      withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'REGISTRY_USER', passwordVariable: 'REGISTRY_TOKEN')]) {
        withEnv(["VERSION=${version}", 'TRIVY_PLATFORM=linux/arm64', "TRIVY_CACHE_DIR=${env.WORKSPACE}/trivy/${project.folder}"]) {
          sh '''
            export DOCKER_CONFIG="$(mktemp -d)"
            trap 'rm -rf "$DOCKER_CONFIG"' EXIT
            echo "$REGISTRY_TOKEN" | docker login ghcr.io --username "$REGISTRY_USER" --password-stdin
            scripts/ci.sh scan "$VERSION"
          '''
        }
      }
    }
  }
}

// A stage that goes red if its body fails, without stopping the checks after it. A timeout
// or an abort still stops everything.
def check(String name, Map found, Closure body) {
  stage(name) {
    found[name] = 'failed'
    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE', catchInterruptions: false) {
      body()
      found[name] = 'passed'
    }
  }
}

// One line per project: 'Tracklane v0.3.0: Secrets passed, Dependencies failed, Images passed'.
@NonCPS
List summary(Map results) {
  return results.collect { title, found ->
    def checks = ['Secrets', 'Dependencies', 'Images'].findAll { found[it] }.collect { "${it} ${found[it]}" }
    "${title} ${found.version ?: ''}".trim() + ': ' + (checks ? checks.join(', ') : 'did not start')
  }
}
