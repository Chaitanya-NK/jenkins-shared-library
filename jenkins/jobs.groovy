// Two jobs for each project in projects.txt, in a folder of its own. Both run the
// Jenkinsfile at the root of the project's repository, which loads this library. And at the
// top: Smoke tests and Security sweep, with a box for each project, Housekeeping, and
// Credential check, with a box for each credential.
def projects = new File(System.getenv('PROJECTS_FILE') ?: '/usr/share/jenkins/config/projects.txt').readLines()
  .collect { it.trim() }
  .findAll { it && !it.startsWith('#') }
  .collect { line ->
    def (folderName, repository, site, title) = line.split(/\s+/, 4) as List
    [folder: folderName, owner: repository.tokenize('/')[0], repo: repository.tokenize('/')[1],
     site: site, title: title ?: folderName]
  }

// Projects whose Production rehearses its migrations on a copy of the production database
// first, with their Neon project. Their Jenkinsfile sets rehearse: 'rehearse'.
def rehearsals = [atrium: 'misty-surf-01599179']

projects.each { p ->
  folder(p.folder) {
    displayName(p.title)
    description("Checks every commit of ${p.owner}/${p.repo}, and deploys it when you say so.")
  }

  multibranchPipelineJob("${p.folder}/ci") {
    displayName('CI')
    description('Every check, for every commit on every branch.')
    branchSources {
      branchSource {
        source {
          github {
            id(p.folder)
            credentialsId('github')
            configuredByUrl(true)
            repositoryUrl("https://github.com/${p.owner}/${p.repo}")
            repoOwner(p.owner)
            repository(p.repo)
            traits {
              gitHubBranchDiscovery {
                strategyId(3) // all branches, also those with a pull request
              }
            }
          }
        }
      }
    }
    factory {
      workflowBranchProjectFactory {
        scriptPath('Jenkinsfile')
      }
    }
    triggers {
      periodicFolderTrigger {
        interval('1m') // GitHub cannot call a laptop, so Jenkins asks GitHub
      }
    }
    orphanedItemStrategy {
      discardOldItems {
        numToKeep(10)
      }
    }
  }

  pipelineJob("${p.folder}/production") {
    displayName('Production')
    description('Checks main, builds a version, waits for your approval, and puts it on the server.')
    parameters {
      choiceParam('BUMP', ['patch', 'minor', 'major'], 'What kind of version is this? v1.2.3 is major 1, minor 2, patch 3.')
      stringParam('EXISTING', '', 'To put an existing version on the server again, such as v0.1.0. Leave it empty for a new one.')
    }
    definition {
      cpsScm {
        scm {
          git {
            remote {
              url("https://github.com/${p.owner}/${p.repo}.git")
              credentials('github')
            }
            branch('main')
          }
        }
        scriptPath('Jenkinsfile')
        lightweight(true)
      }
    }
  }

  if (rehearsals[p.folder]) {
    pipelineJob("${p.folder}/rehearse") {
      displayName('Rehearse migrations')
      description("Runs a commit's migrations on a throwaway copy of the production database, then deletes the copy. Production runs it before Approve; run it by hand for main.")
      parameters {
        stringParam('COMMIT', '', 'The commit to rehearse. Empty: the newest on main. Production fills it in.')
      }
      definition {
        cps {
          script("""@Library('pipelines') _
rehearsePipeline(repo: ${(p.owner + '/' + p.repo).inspect()}, neonProject: ${rehearsals[p.folder].inspect()}, database: ${(p.folder + '-database').inspect()})
""")
          sandbox(true)
        }
      }
    }
  }
}

// Two jobs at the top with a box for each project, run side by side for the ticked ones:
// Smoke tests tests the live sites against their latest releases; Security sweep checks the
// secrets in the history, the live dependencies and the released images. Neither builds or
// deploys anything. Both get the list of projects in their script.
def projectList = projects.collect { p ->
  "  [folder: ${p.folder.inspect()}, repo: ${(p.owner + '/' + p.repo).inspect()}, site: ${p.site.inspect()}, title: ${p.title.inspect()}],"
}.join('\n')
def projectsJob = { String jobName, String shownAs, String about, String step ->
  pipelineJob(jobName) {
    displayName(shownAs)
    description(about)
    parameters {
      projects.each { p ->
        booleanParam(p.folder, true, "${p.title}: https://${p.site}")
      }
    }
    definition {
      cps {
        script("""@Library('pipelines') _
${step}(projects: [
${projectList}
])
""")
        sandbox(true)
      }
    }
  }
}

projectsJob('smoke-tests', 'Smoke tests', 'Tests the live sites you tick, at the same time, against their latest releases. Builds and deploys nothing.', 'smokePipeline')
projectsJob('security-sweep', 'Security sweep', 'Checks the projects you tick, at the same time: secrets in the whole history, known problems in the live dependencies and the released images. Builds and deploys nothing.', 'securityPipeline')

// Frees disk on the build agent: old workspaces, temporary files, Docker and pnpm leftovers.
pipelineJob('housekeeping') {
  displayName('Housekeeping')
  description('Frees disk on the build agent: workspaces unused for 14 days, leftover temporary files, old Docker images and build cache, unused pnpm packages. Everything comes back by itself when a build needs it.')
  parameters {
    booleanParam('DRY_RUN', false, 'Only show what it would remove')
  }
  definition {
    cps {
      script("""@Library('pipelines') _
housekeepingPipeline()
""")
      sandbox(true)
    }
  }
}

// Checks that the credentials still work, and warns about those that expire soon. The boxes
// match vars/credentialPipeline.groovy; the server box needs the projects, for their servers.
pipelineJob('credential-check') {
  displayName('Credential check')
  description('Checks that the credentials you tick still work, and when they expire, without showing them. One that expires within 14 days makes the run yellow. Changes nothing.')
  parameters {
    booleanParam('github', true, 'GitHub token: accepted, repo and write:packages scopes, expiry')
    booleanParam('vercel', true, 'Vercel token (Atrium): accepted, expiry')
    booleanParam('atrium-database', true, "Atrium's production database: connects")
    booleanParam('server', true, "Server SSH key: logs in to each project's server")
    booleanParam('neon', true, "Neon API key: reaches each rehearsed project's Neon project")
  }
  definition {
    cps {
      script("""@Library('pipelines') _
credentialPipeline(neon: ${rehearsals.inspect()}, projects: [
${projectList}
])
""")
      sandbox(true)
    }
  }
}
