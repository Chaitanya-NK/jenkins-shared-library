// Runs the checks of a project. config.checks is a list; each entry is one stage or a group
// of stages that run at the same time:
//   [name: 'Lint', run: 'scripts/ci.sh lint']
//   [parallel: ['Go': 'scripts/ci.sh go', 'Web': 'scripts/ci.sh web']]
//   [name: 'Build image', run: 'scripts/ci.sh image "$VERSION"', images: true]
// Commands run with VERSION in their environment, plus any extra NAME=value given in env.
// Entries with images: true run only when images is true. Test reports (config.junit) and other files (config.archive) are kept even
// when a check fails.
def call(Map config, String version, boolean images, List env = []) {
  def checks = config.checks ?: []
  withEnv(["VERSION=${version}"] + env) {
    try {
      for (int i = 0; i < checks.size(); i++) {
        def check = checks[i]
        if (check.images && !images) {
          continue
        }
        if (check.parallel) {
          def names = (check.parallel as Map).keySet() as List
          def branches = [:]
          for (int j = 0; j < names.size(); j++) {
            def name = names[j]
            def command = check.parallel[name]
            branches[name] = { stage(name) { sh command } }
          }
          parallel branches
        } else {
          stage(check.name) {
            sh check.run
          }
        }
      }
    } finally {
      junit testResults: config.junit ?: 'reports/*.xml', allowEmptyResults: true
      def archive = config.archive ?: []
      for (int i = 0; i < archive.size(); i++) {
        archiveArtifacts artifacts: archive[i], allowEmptyArchive: true
      }
    }
  }
}
