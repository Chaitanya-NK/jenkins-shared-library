// CI: every check, for every commit on every branch. GitHub shows the result next to the
// commit. Steps marked images: true run only on the branches in imagesOn (all by default).
def call(Map config) {
  pipeline {
    agent { label 'build' }

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '20'))
      timeout(time: 60, unit: 'MINUTES')
      timestamps()
    }

    stages {
      stage('Checks') {
        steps {
          sh 'git clean -fdx --exclude=node_modules'
          script {
            def images = config.imagesOn == null || (config.imagesOn as List).contains(env.BRANCH_NAME)
            runChecks(config, 'v0.0.0-ci', images)
          }
        }
      }
    }
  }
}
