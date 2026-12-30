// CI: every check, for every commit on every branch. GitHub shows the result next to the
// commit. Steps marked images: true run only on the branches in imagesOn (all by default).
// The checks may take ciTimeoutMinutes (default 60).
def call(Map config) {
  pipeline {
    agent { label 'build' }

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '20'))
      timestamps()
    }

    stages {
      stage('Checks') {
        steps {
          sh 'git clean -fdx --exclude=node_modules'
          script {
            def images = config.imagesOn == null || (config.imagesOn as List).contains(env.BRANCH_NAME)
            timeout(time: (config.ciTimeoutMinutes ?: 60) as int, unit: 'MINUTES') {
              runChecks(config, 'v0.0.0-ci', images, ["COMMIT=${env.GIT_COMMIT ?: ''}", 'RELEASE_BUILD='])
            }
          }
        }
      }
    }
  }
}
