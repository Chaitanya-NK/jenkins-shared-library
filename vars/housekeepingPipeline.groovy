// Housekeeping: frees disk on the build agent, when you start it from the Housekeeping job
// (jenkins/jobs.groovy makes it). The work is resources/housekeeping.sh: old workspaces,
// leftover temporary files, the builds' Docker engine and the pnpm store. Everything it removes
// comes back by itself when a build needs it. The DRY_RUN box only shows what it would remove.
def call(Map config = [:]) {
  pipeline {
    agent none

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '30'))
      timestamps()
    }

    stages {
      stage('Housekeeping') {
        agent { label 'build' }
        options { timeout(time: 30, unit: 'MINUTES') }
        steps {
          script {
            writeFile file: 'housekeeping.sh', text: libraryResource('housekeeping.sh')
            def dry = dryRun(params)
            withEnv(["DRY_RUN=${dry}", "KEEP_DAYS=${config.keepDays ?: 14}", "CURRENT_WORKSPACE=${env.WORKSPACE}",
                     'SUMMARY=housekeeping-summary.txt']) {
              sh 'WORKSPACES="$(dirname "$WORKSPACE")" bash housekeeping.sh'
            }
            currentBuild.description = readFile('housekeeping-summary.txt').trim()
          }
        }
      }
    }
  }
}

// Whether the DRY_RUN box is ticked. A run without the box (the first, before Jenkins knows
// the job's settings) only looks.
@NonCPS
boolean dryRun(Map params) {
  return !params.containsKey('DRY_RUN') || params.DRY_RUN == true || params.DRY_RUN == 'true'
}
