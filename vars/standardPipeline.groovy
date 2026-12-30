// The whole pipeline of a project, from one Jenkinsfile at the root of its repository:
//
//   @Library('pipelines') _
//   standardPipeline(
//     site: 'example.chaitanya-nk.com',
//     checks: [
//       [name: 'Get dependencies', run: 'scripts/ci.sh prepare'],
//       [parallel: ['Lint and tests': 'scripts/ci.sh test', 'Secrets': 'scripts/ci.sh secrets']],
//       [name: 'Build image', run: 'scripts/ci.sh image "$VERSION"', images: true],
//     ],
//   )
//
// Jenkins makes two jobs per project (jenkins/projects.txt), and both run this file:
// <project>/ci for every branch, and <project>/production to deploy. See README.md for
// every setting.
def call(Map config) {
  def parts = env.JOB_NAME.tokenize('/')
  if (parts.size() == 2 && parts[1] == 'production') {
    productionPipeline(config)
  } else {
    ciPipeline(config)
  }
}
