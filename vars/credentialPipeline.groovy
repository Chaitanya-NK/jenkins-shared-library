// A credential check, for the credentials ticked on the Credential check job (jenkins/jobs.groovy
// makes it). Side by side, resources/credentials.sh checks each ticked one without printing it:
//   github            accepted by GitHub, has repo and write:packages, and when it expires
//   vercel            accepted by Vercel, and when it expires
//   atrium-database   connects to Atrium's database (select current_user; reads no data)
//   server            logs in to every project's server that has deploy/server/known_hosts
//   neon              reaches the Neon project of each project that rehearses its migrations
// A credential that doesn't work fails its stage. One that expires within 14 days makes the
// run unstable (yellow), so it shows before a deploy fails. Nothing is changed anywhere.
//
// projects: [[folder:, repo: 'Owner/name', site:, title:]], for the servers.
// neon: [folder: 'Neon project id'], for the Neon key.
def call(Map config) {
  def projects = config.projects ?: []
  def neon = config.neon ?: [:]

  pipeline {
    agent none

    options {
      disableConcurrentBuilds()
      buildDiscarder(logRotator(numToKeepStr: '30'))
      timestamps()
    }

    stages {
      stage('Credential check') {
        agent { label 'build' }
        options { timeout(time: 10, unit: 'MINUTES') }
        steps {
          script {
            def chosen = ticked(params)
            if (!chosen) {
              error 'Tick at least one credential.'
            }
            writeFile file: 'credentials.sh', text: libraryResource('credentials.sh')
            sh 'rm -rf results && mkdir results'
            def lines = [:]
            def branches = [failFast: false]
            for (int i = 0; i < chosen.size(); i++) {
              def name = chosen[i]
              lines[name] = []
              branches[name] = { stage(name) { checkOne(name, projects, neon, lines[name]) } }
            }
            try {
              parallel branches
            } finally {
              currentBuild.description = summary(lines)
            }
          }
        }
      }
    }
  }
}

// The credentials the job has a box for, in order, with what each box says.
@NonCPS
Map boxes() {
  return [
    'github': 'GitHub token: accepted, repo and write:packages scopes, expiry',
    'vercel': 'Vercel token (Atrium): accepted, expiry',
    'atrium-database': "Atrium's production database: connects",
    'server': "Server SSH key: logs in to each project's server",
    'neon': "Neon API key: reaches each rehearsed project's Neon project",
  ]
}

@NonCPS
List ticked(Map params) {
  return boxes().keySet().findAll { params[it] == true || params[it] == 'true' } as List
}

def checkOne(String name, List projects, Map neon, List found) {
  if (name == 'github') {
    withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'GITHUB_USER', passwordVariable: 'GITHUB_TOKEN')]) {
      run('github', 'bash credentials.sh github', found)
    }
  } else if (name == 'vercel') {
    withCredentials([string(credentialsId: 'vercel', variable: 'VERCEL_TOKEN')]) {
      run('vercel', 'bash credentials.sh vercel', found)
    }
  } else if (name == 'atrium-database') {
    withCredentials([string(credentialsId: 'atrium-database', variable: 'DATABASE_URL')]) {
      run('atrium-database', "bash credentials.sh database 'Atrium database'", found)
    }
  } else if (name == 'server') {
    withCredentials([sshUserPrivateKey(credentialsId: 'server', keyFileVariable: 'SERVER_KEY', usernameVariable: 'SERVER_USER'),
                     usernamePassword(credentialsId: 'github', usernameVariable: 'GITHUB_USER', passwordVariable: 'GITHUB_TOKEN')]) {
      for (int i = 0; i < projects.size(); i++) {
        def p = projects[i]
        run("server-${p.folder}", "bash credentials.sh server '${p.repo}' '${p.site}'", found)
      }
      if (!found) {
        found << 'Server key: no project has a server'
      }
    }
  } else if (name == 'neon') {
    withCredentials([string(credentialsId: 'neon', variable: 'NEON_API_KEY')]) {
      def folders = neon.keySet() as List
      for (int i = 0; i < folders.size(); i++) {
        run("neon-${folders[i]}", "bash credentials.sh neon '${neon[folders[i]]}'", found)
      }
      if (!found) {
        found << 'Neon key: no project rehearses its migrations'
      }
    }
  }
}

// Runs one check. 0 fine, 3 expires soon (unstable), 4 nothing to check, else it failed.
def run(String id, String command, List found) {
  def result = "results/${id}.txt"
  def status = withEnv(["RESULT=${result}"]) { sh(script: command, returnStatus: true) }
  if (status == 4) {
    return
  }
  def line = fileExists(result) ? readFile(result).trim() : "${id}: the check did not finish (exit ${status})"
  found << line
  if (status == 3) {
    unstable line
  } else if (status != 0) {
    catchError(buildResult: 'FAILURE', stageResult: 'FAILURE', catchInterruptions: false) {
      error line
    }
  }
}

// Every check's line, in box order, one after another.
@NonCPS
String summary(Map lines) {
  return boxes().keySet().findAll { lines.containsKey(it) }.collectMany { lines[it] ?: ["${it}: did not finish"] }.join(' · ')
}
