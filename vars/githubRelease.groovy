// Publishes a GitHub Release for a tag that is already pushed, with the given notes:
// githubRelease(tag: 'v0.2.0', notes: '…'). The repository comes from the remote "origin".
// Uses the credential "github"; a release that already exists is left as it is.
def call(Map release) {
  def remote = sh(script: 'git config --get remote.origin.url', returnStdout: true).trim()
  def repository = slug(remote)
  writeFile file: '.release.json', encoding: 'UTF-8', text: groovy.json.JsonOutput.toJson([
    tag_name: release.tag, name: release.tag, body: release.notes, draft: false, prerelease: false,
  ])
  withCredentials([usernamePassword(credentialsId: 'github', usernameVariable: 'GH_USER', passwordVariable: 'GH_TOKEN')]) {
    withEnv(["REPOSITORY=${repository}", "TAG=${release.tag}"]) {
      sh '''
        set +x
        api="https://api.github.com/repos/$REPOSITORY/releases"
        auth="Authorization: Bearer $GH_TOKEN"
        if curl -sSf -o /dev/null -H "$auth" "$api/tags/$TAG"; then
          echo "The release $TAG exists already."
        else
          curl -sSf -o /dev/null -H "$auth" -H "Accept: application/vnd.github+json" --data @.release.json "$api"
          echo "Published https://github.com/$REPOSITORY/releases/tag/$TAG"
        fi
        rm -f .release.json
      '''
    }
  }
}

@NonCPS
String slug(String remote) {
  def m = remote =~ /github\.com[:\/]([^\/]+)\/(.+?)(\.git)?$/
  if (!m.find()) {
    throw new IllegalArgumentException("Not a GitHub repository: ${remote}")
  }
  return "${m.group(1)}/${m.group(2)}"
}
