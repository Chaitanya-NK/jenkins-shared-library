// The version after the newest vX.Y.Z tag of the repository in the workspace:
// nextVersion('patch'), nextVersion('minor') or nextVersion('major'). v0.1.0 if there is none.
// Fetch the tags first.
def call(String bump) {
  if (!(bump in ['patch', 'minor', 'major'])) {
    error "BUMP is patch, minor or major, not '${bump}'."
  }
  return next(sh(script: "git tag --list 'v*'", returnStdout: true), bump)
}

@NonCPS
String next(String tags, String bump) {
  def versions = tags.readLines()*.trim()
    .findAll { it ==~ /v\d+\.\d+\.\d+/ }
    .collect { it.substring(1).tokenize('.')*.toInteger() }
  if (!versions) {
    return 'v0.1.0'
  }
  def last = versions.max { a, b -> a[0] <=> b[0] ?: a[1] <=> b[1] ?: a[2] <=> b[2] }
  switch (bump) {
    case 'major': return "v${last[0] + 1}.0.0"
    case 'minor': return "v${last[0]}.${last[1] + 1}.0"
    default: return "v${last[0]}.${last[1]}.${last[2] + 1}"
  }
}
