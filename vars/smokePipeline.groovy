// Smoke tests alone, for the projects ticked on the Smoke tests job (jenkins/jobs.groovy makes
// it from projects.txt). Each ticked project, side by side on the build agent:
//   1. checks out its latest release (the newest vX.Y.Z tag)
//   2. runs that version's smoke test against its live site:
//        scripts/smoke.sh "$SITE" "$VERSION"   with COMMIT set to the tag's commit
//      so the site must be up, work, and run exactly that release
//   3. keeps its JUnit report (reports/smoke*.xml) in the Tests tab
// One project failing doesn't stop the others; the run fails if any did. Nothing is built,
// deployed or rolled back.
//
// projects: [[folder:, repo: 'Owner/name', site:, title:, smoke: optional command]]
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
      stage('Smoke tests') {
        agent { label 'build' }
        options { timeout(time: 15, unit: 'MINUTES') }
        steps {
          script {
            def chosen = picked(projects, params)
            if (!chosen) {
              error 'Tick at least one project.'
            }
            currentBuild.description = titles(chosen)
            def branches = [failFast: false]
            for (int i = 0; i < chosen.size(); i++) {
              def project = chosen[i]
              branches[project.title] = { stage(project.title) { smokeOne(project) } }
            }
            parallel branches
          }
        }
      }
    }
  }
}

// One project's smoke test, in a folder of its own.
def smokeOne(Map project) {
  dir("smoke/${project.folder}") {
    git url: "https://github.com/${project.repo}.git", credentialsId: 'github', branch: 'main'
    withCredentials([gitUsernamePassword(credentialsId: 'github')]) {
      sh 'git fetch --quiet --tags --force origin'
    }
    def version = nextVersion.latest()
    if (!version) {
      error "${project.title} has no release yet, so there is nothing live to test."
    }
    def commit = sh(script: "git rev-parse 'refs/tags/${version}^{commit}'", returnStdout: true).trim()
    sh "git checkout --quiet --force ${version} && rm -rf reports/smoke*.xml"
    echo "${project.title}: https://${project.site} should run ${version} (${commit.take(7)})"
    withEnv(["SITE=${project.site}", "VERSION=${version}", "COMMIT=${commit}", 'RELEASE_BUILD=']) {
      try {
        sh(project.smoke ?: 'scripts/smoke.sh "$SITE" "$VERSION"')
      } finally {
        junit testResults: 'reports/smoke*.xml', allowEmptyResults: true
      }
    }
  }
}

// The projects whose box is ticked.
@NonCPS
List picked(List projects, Map params) {
  return projects.findAll { params[it.folder] == true || params[it.folder] == 'true' }
}

@NonCPS
String titles(List projects) {
  return projects.collect { it.title }.join(', ')
}
