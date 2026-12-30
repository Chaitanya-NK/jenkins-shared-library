// Release notes for a version, from the Conventional Commits since the version before:
// releaseNotes(version: 'v0.2.0', previous: 'v0.1.0', commit: 'abc…', build: '7', builtAt: '…',
// site: 'example.com'). Commits group by type; anything else lands in "Other changes".
def call(Map release) {
  def range = release.previous ? "${release.previous}..${release.commit}" : release.commit
  def log = sh(script: "git log --no-merges --format='%s%x1f%h' ${range}", returnStdout: true)
  return format(log, release)
}

@NonCPS
String format(String log, Map release) {
  def sections = [
    breaking: 'Breaking changes', feat: 'Features', fix: 'Fixes', perf: 'Performance',
    security: 'Security', other: 'Other changes',
  ]
  def grouped = sections.collectEntries { k, v -> [k, []] }
  log.readLines().findAll { it.contains('\u001f') }.each { line ->
    def (subject, hash) = line.split('\u001f', 2) as List
    def m = subject =~ /^(\w+)(\(([^)]*)\))?(!)?:\s*(.+)$/
    def type = 'other'
    def text = subject
    if (m.matches()) {
      text = m.group(3) ? "**${m.group(3)}:** ${m.group(5)}" : m.group(5)
      type = m.group(4) ? 'breaking' : (m.group(1) in ['feat', 'fix', 'perf', 'security'] ? m.group(1) : 'other')
    }
    grouped[type] << "- ${text} (${hash})"
  }
  def out = []
  sections.each { key, title ->
    if (grouped[key]) {
      out << "### ${title}" << '' << grouped[key].join('\n') << ''
    }
  }
  if (!out) {
    out << 'No changes since the version before.' << ''
  }
  def since = release.previous ? "since ${release.previous}" : 'first release'
  out << '---' << ''
  out << "Live at https://${release.site} · build #${release.build} · commit `${release.commit.take(12)}` · built ${release.builtAt} · ${since}"
  return out.join('\n').trim() + '\n'
}
