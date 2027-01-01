// Two jobs for each project in projects.txt, in a folder of its own. Both run the
// Jenkinsfile at the root of the project's repository, which loads this library. And at the
// top: Smoke tests and Security sweep, with a box for each project, and Housekeeping.
def projects = new File(System.getenv('PROJECTS_FILE') ?: '/usr/share/jenkins/config/projects.txt').readLines()
  .collect { it.trim() }
  .findAll { it && !it.startsWith('#') }
  .collect { line ->
    def (folderName, repository, site, title) = line.split(/\s+/, 4) as List
    [folder: folderName, owner: repository.tokenize('/')[0], repo: repository.tokenize('/')[1],
     site: site, title: title ?: folderName]
  }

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
