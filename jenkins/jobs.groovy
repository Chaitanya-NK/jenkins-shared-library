// Two jobs for each project in projects.txt, in a folder of its own. Both run the
// Jenkinsfile at the root of the project's repository, which loads this library. And one
// top-level Smoke tests job, with a box for each project.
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

// Smoke tests alone: tick projects, and their live sites are tested side by side against
// their latest releases. Nothing is built or deployed.
def smokeList = projects.collect { p ->
  "  [folder: ${p.folder.inspect()}, repo: ${(p.owner + '/' + p.repo).inspect()}, site: ${p.site.inspect()}, title: ${p.title.inspect()}],"
}.join('\n')
pipelineJob('smoke-tests') {
  displayName('Smoke tests')
  description('Tests the live sites you tick, at the same time, against their latest releases. Builds and deploys nothing.')
  parameters {
    projects.each { p ->
      booleanParam(p.folder, true, "${p.title}: https://${p.site}")
    }
  }
  definition {
    cps {
      script("""@Library('pipelines') _
smokePipeline(projects: [
${smokeList}
])
""")
      sandbox(true)
    }
  }
}
