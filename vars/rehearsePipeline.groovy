// Rehearse migrations: a version's database migrations on a throwaway copy of the production
// database, before they run for real. jenkins/jobs.groovy makes the job for the projects that
// rehearse; you can run it by hand (it takes main), and Production runs it before Approve with
// the commit it is about to release (COMMIT). It checks out that commit and runs the project's
// scripts/rehearse.sh, which makes the copy (a Neon branch), migrates it and deletes it, with:
//   NEON_API_KEY     the credential neon
//   NEON_PROJECT_ID  the project's Neon project
//   DATABASE_URL     the credential given as database: the production owner's connection string.
//                    The copy has the same roles, so the script takes the role and the
//                    database's name from it, and never connects to production itself.
//   REHEARSAL_NAME   a name for the copy, such as rehearsal-12
//   SUMMARY          a file for one line about the result, for the run's description
//
// repo: 'Owner/name', neonProject: 'misty-surf-01599179', database: 'atrium-database'
def call(Map config) {
  pipeline {
    agent none

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '30'))
      timestamps()
    }

    stages {
      stage('Rehearse') {
        agent { label 'build' }
        options { timeout(time: 30, unit: 'MINUTES') }
        steps {
          git url: "https://github.com/${config.repo}.git", credentialsId: 'github', branch: 'main'
          script {
            def asked = (params.COMMIT ?: '').trim()
            if (asked) {
              if (!validCommit(asked)) {
                error "COMMIT is a Git commit, such as 3f2a1c4, not '${asked}'."
              }
              sh "git checkout --quiet --force ${asked}"
            }
            def commit = sh(script: 'git rev-parse HEAD', returnStdout: true).trim()
            currentBuild.displayName = "${commit.take(7)} (#${env.BUILD_NUMBER})"
            sh 'git clean -fdx --quiet --exclude=node_modules'
            withCredentials([string(credentialsId: 'neon', variable: 'NEON_API_KEY'),
                             string(credentialsId: config.database, variable: 'DATABASE_URL')]) {
              withEnv(["NEON_PROJECT_ID=${config.neonProject}", "COMMIT=${commit}",
                       "REHEARSAL_NAME=rehearsal-${env.BUILD_NUMBER}", 'SUMMARY=rehearsal-summary.txt']) {
                try {
                  sh 'scripts/rehearse.sh'
                } finally {
                  if (fileExists('rehearsal-summary.txt')) {
                    currentBuild.description = readFile('rehearsal-summary.txt').trim()
                  }
                }
              }
            }
          }
        }
      }
    }
  }
}

@NonCPS
boolean validCommit(String commit) {
  return commit ==~ /[0-9a-f]{7,40}/
}
