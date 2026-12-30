// The version after the newest vX.Y.Z tag of the repository in the workspace:
// nextVersion('patch'), nextVersion('minor') or nextVersion('major'). v0.1.0 if there is none.
// nextVersion.latest() is that newest tag ('' if there is none). Fetch the tags first.
def call(String bump) {
  if (!(bump in ['patch', 'minor', 'major'])) {
    error "BUMP is patch, minor or major, not '${bump}'."
  }
  return next(tags(), bump)
}

def latest() {
  return newest(tags())
}

def tags() {
  return sh(script: "git tag --list 'v*'", returnStdout: true)
}

@NonCPS
List parse(String tags) {
  return tags.readLines()*.trim()
    .findAll { it ==~ /v\d+\.\d+\.\d+/ }
    .collect { it.substring(1).tokenize('.')*.toInteger() }
}

@NonCPS
String newest(String tags) {
  def versions = parse(tags)
  if (!versions) {
    return ''
  }
  def last = versions.max { a, b -> a[0] <=> b[0] ?: a[1] <=> b[1] ?: a[2] <=> b[2] }
  return "v${last.join('.')}"
}

@NonCPS
String next(String tags, String bump) {
  def last = newest(tags)
  if (!last) {
    return 'v0.1.0'
  }
  def v = last.substring(1).tokenize('.')*.toInteger()
  switch (bump) {
    case 'major': return "v${v[0] + 1}.0.0"
    case 'minor': return "v${v[0]}.${v[1] + 1}.0"
    default: return "v${v[0]}.${v[1]}.${v[2] + 1}"
  }
}
