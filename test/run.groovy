// Tests of the library and of jobs.groovy, with Jenkins' steps replaced by stubs that only
// record what they were asked to do. Run: groovy test/run.groovy (make check runs it).
def root = new File(getClass().protectionDomain.codeSource.location.path).parentFile.parentFile
def failures = 0
def check = { String what, boolean ok ->
  println((ok ? 'ok    ' : 'FAIL  ') + what)
  if (!ok) failures++
}

// Jenkins provides @NonCPS; a stand-in lets the files compile here.
def loader = new GroovyClassLoader(getClass().classLoader)
loader.parseClass('@interface NonCPS {}')

// A vars/ file as Jenkins loads it, with the given steps and variables.
def load = { String name, Map binding ->
  def shell = new GroovyShell(loader, new Binding(binding))
  shell.parse(new File(root, "vars/${name}.groovy"))
}

// nextVersion
def version = load('nextVersion', [:])
check 'no tags gives v0.1.0', version.next('', 'patch') == 'v0.1.0'
check 'patch', version.next('v0.1.0\nv0.2.3\nv0.10.1\n', 'patch') == 'v0.10.2'
check 'minor', version.next('v1.2.3', 'minor') == 'v1.3.0'
check 'major', version.next('v1.2.3\nv1.9.9', 'major') == 'v2.0.0'
check 'other tags are ignored', version.next('v1.2.3\nv9.0.0-rc1\nlatest', 'patch') == 'v1.2.4'
check 'sorts numbers, not text', version.next('v0.9.0\nv0.10.0', 'patch') == 'v0.10.1'

check 'newest tag', version.newest('v0.9.0\nv0.10.0\nv1.0.0-rc1') == 'v0.10.0'
check 'newest of none is empty', version.newest('') == ''

// releaseNotes
def notes = load('releaseNotes', [:]).format([
  "feat(web): show the version in the user menu\u001fa1b2c3d",
  "fix: keep the session after a deploy\u001fb2c3d4e",
  "feat(api)!: drop the v0 endpoints\u001fc3d4e5f",
  "docs(docs): explain releases\u001fd4e5f6a",
  "Merge something odd\u001fe5f6a7b",
].join('\n'), [version: 'v0.2.0', previous: 'v0.1.0', commit: '0123456789abcdef', build: '7', builtAt: '2026-12-30T12:00:00Z', site: 'example.com'])
check 'notes: breaking first', notes.indexOf('### Breaking changes') < notes.indexOf('### Features')
check 'notes: scoped features', notes.contains('- **web:** show the version in the user menu (a1b2c3d)')
check 'notes: unscoped fixes', notes.contains('### Fixes\n\n- keep the session after a deploy (b2c3d4e)')
check 'notes: the rest under other changes', notes.contains('- **docs:** explain releases (d4e5f6a)') && notes.contains('- Merge something odd (e5f6a7b)')
check 'notes: the build is named', notes.contains('build #7') && notes.contains('`0123456789ab`') && notes.contains('since v0.1.0')
def first = load('releaseNotes', [:]).format('', [version: 'v0.1.0', previous: '', commit: 'abc', build: '1', builtAt: 'x', site: 's'])
check 'notes: an empty range says so', first.contains('No changes') && first.contains('first release')

// githubRelease finds the repository
def release = load('githubRelease', [:])
check 'slug from https', release.slug('https://github.com/Chaitanya-NK/tracklane.git') == 'Chaitanya-NK/tracklane'
check 'slug from ssh', release.slug('git@github.com:Chaitanya-NK/migration-rehearsal') == 'Chaitanya-NK/migration-rehearsal'

// runChecks
def log = []
def steps = [
  env: [:],
  withEnv: { List vars, Closure body -> log << "env ${vars.join(' ')}"; body() },
  stage: { String name, Closure body -> log << "stage ${name}"; body() },
  sh: { String command -> log << "sh ${command}" },
  parallel: { Map branches -> log << "parallel ${branches.keySet().join(',')}"; branches.values()*.call() },
  junit: { Map args -> log << "junit ${args.testResults}" },
  archiveArtifacts: { Map args -> log << "archive ${args.artifacts}" },
]
def config = [
  checks: [
    [name: 'Prepare', run: 'prepare'],
    [parallel: ['A': 'run a', 'B': 'run b']],
    [name: 'Image', run: 'image "$VERSION"', images: true],
  ],
  archive: ['report/**'],
]
load('runChecks', steps).call(config, 'v1.0.0', false)
check 'checks run in order, parallel groups together, images skipped', log == [
  'env VERSION=v1.0.0', 'stage Prepare', 'sh prepare',
  'parallel A,B', 'stage A', 'sh run a', 'stage B', 'sh run b',
  'junit reports/*.xml', 'archive report/**',
]
log.clear()
load('runChecks', steps).call(config, 'v1.0.0', true)
check 'image steps run when images are built', log*.toString().contains('sh image "$VERSION"')

log.clear()
def failing = steps + [sh: { String command -> if (command == 'run b') throw new RuntimeException('b failed'); log << "sh ${command}" }]
try {
  load('runChecks', failing).call(config, 'v1.0.0', false)
  check 'a failing check fails the build', false
} catch (RuntimeException e) {
  check 'a failing check fails the build', e.message == 'b failed'
  check 'reports are kept when a check fails', log*.toString().contains('junit reports/*.xml') && log*.toString().contains('archive report/**')
}

// standardPipeline picks the pipeline by job
def picked = []
def pick = { String job ->
  load('standardPipeline', [
    env: [JOB_NAME: job],
    productionPipeline: { Map c -> picked << 'production' },
    ciPipeline: { Map c -> picked << 'ci' },
  ]).call([site: 'x'])
}
pick('tracklane/production')
pick('tracklane/ci/main')
pick('tracklane/ci/production') // a branch named production is still CI
check 'production job runs production, branches run CI', picked == ['production', 'ci', 'ci']

// productionPipeline: what deploy, smoke and rollback commands get
def bound = []
def prodSteps = [
  env: [BUILD_NUMBER: '12'],
  sshUserPrivateKey: { Map a -> "ssh:${a.credentialsId}" },
  string: { Map a -> "secret:${a.variable}=${a.credentialsId}" },
  withCredentials: { List b, Closure body -> bound << "creds ${b.join(',')}"; body() },
  withEnv: { List vars, Closure body -> bound << "env ${vars.join(' ')}"; body() },
]
def prod = load('productionPipeline', prodSteps)
def state = [version: 'v1.2.0', commit: 'abc', builtAt: 't', release: true]
prod.onServer([site: 'app.example.com', server: true, serverUser: 'ubuntu', secrets: [:]], state) { bound << 'body' }
check 'a server gets its SSH key and address', bound[0] == 'creds ssh:server' &&
  bound[1].contains('SERVER=ubuntu@app.example.com') && bound[1].contains('SITE=app.example.com') && bound[2] == 'body'
bound.clear()
prod.onServer([site: 'app.example.com', server: false, serverUser: 'ubuntu', secrets: [VERCEL_TOKEN: 'vercel', DB: 'atrium-database']], state) { bound << 'body' }
check 'no server: no SSH key, only the secrets asked for', bound[0] == 'creds secret:VERCEL_TOKEN=vercel,secret:DB=atrium-database' &&
  !bound[1].contains('SERVER=') && bound[1].contains('VERSION=v1.2.0') && bound[1].contains('RELEASE_BUILD=12')
bound.clear()
prod.onServer([site: 's', server: true, serverUser: 'u', secrets: null], [version: 'v1.0.0', commit: 'c', builtAt: 't', release: false]) { bound << 'body' }
check 'putting a version back has no release build', bound[1].contains('RELEASE_BUILD=') && !bound[1].contains('RELEASE_BUILD=12')

// jobs.groovy makes two jobs per project, from projects.txt
def made = []
def dsl = new GroovyShell(loader, new Binding([
  folder: { String name, Closure c -> made << "folder ${name}" },
  multibranchPipelineJob: { String name, Closure c -> made << "ci ${name}" },
  pipelineJob: { String name, Closure c -> made << "production ${name}" },
]))
def projectsFile = File.createTempFile('projects', '.txt')
projectsFile.text = '''# comment
tracklane   Chaitanya-NK/tracklane   tracklane.example.com   Tracklane

other   Someone/other-repo   other.example.com   Other Thing With Spaces
'''
def jobs = dsl.parse(new File(root, 'jenkins/jobs.groovy').text.replace(
  "System.getenv('PROJECTS_FILE')", "'${projectsFile.path}'"))
jobs.run()
check 'jobs for every project, and the jobs at the top', made == [
  'folder tracklane', 'ci tracklane/ci', 'production tracklane/production',
  'folder other', 'ci other/ci', 'production other/production',
  'production smoke-tests', 'production security-sweep', 'production housekeeping', 'production credential-check',
]
made.clear()
projectsFile.text = 'atrium   Chaitanya-NK/atrium   atrium.example.com   Atrium\n'
jobs.run()
check 'a project that rehearses its migrations gets a rehearse job', made == [
  'folder atrium', 'ci atrium/ci', 'production atrium/production', 'production atrium/rehearse',
  'production smoke-tests', 'production security-sweep', 'production housekeeping', 'production credential-check',
]
made.clear()
projectsFile.text = new File(root, 'jenkins/projects.txt').text
jobs.run()
check 'projects.txt parses', made.count { it.startsWith('folder ') } >= 1

// smokePipeline runs only the ticked projects
def smoke = load('smokePipeline', [:])
def all = [[folder: 'atrium', title: 'Atrium'], [folder: 'tracklane', title: 'Tracklane'], [folder: 'other', title: 'Other']]
check 'smoke tests: only ticked projects', smoke.picked(all, [atrium: true, tracklane: false, other: true])*.folder == ['atrium', 'other']
check 'smoke tests: none ticked is none', smoke.picked(all, [atrium: false]).isEmpty()
check 'smoke tests: says what ran', smoke.titles(smoke.picked(all, [tracklane: true, other: true])) == 'Tracklane, Other'

// The smoke tests and security sweep jobs: a box per project, and a script that names them
def smokeJob = []
def smokeDsl = new GroovyShell(loader, new Binding([
  folder: { String name, Closure c -> },
  multibranchPipelineJob: { String name, Closure c -> },
  pipelineJob: { String name, Closure c ->
    if (!(name in ['smoke-tests', 'security-sweep', 'housekeeping', 'credential-check', 'atrium/rehearse'])) return
    def spec = [name: name, params: [], defaults: [], script: null]
    def withDsl = { Map methods, Closure body ->
      body.delegate = new Expando(methods)
      body.resolveStrategy = Closure.DELEGATE_FIRST
      body()
    }
    withDsl([
      displayName: { String n -> }, description: { String d -> },
      parameters: { Closure pc -> withDsl([booleanParam: { String n, boolean v, String d -> spec.params << n; spec.defaults << v },
        stringParam: { String n, String v, String d -> spec.params << n; spec.defaults << v }], pc) },
      definition: { Closure dc ->
        withDsl([cps: { Closure cc -> withDsl([script: { String t -> spec.script = t }, sandbox: { boolean b -> }], cc) }], dc)
      },
    ], c)
    smokeJob << spec
  },
]))
projectsFile.text = '''tracklane   Chaitanya-NK/tracklane   tracklane.example.com   Tracklane
other   Someone/other-repo   other.example.com   Other Thing With Spaces
atrium   Chaitanya-NK/atrium   atrium.example.com   Atrium
'''
smokeDsl.parse(new File(root, 'jenkins/jobs.groovy').text.replace(
  "System.getenv('PROJECTS_FILE')", "'${projectsFile.path}'")).run()
def smokeSpec = smokeJob.find { it.name == 'smoke-tests' }
check 'smoke tests job: a box per project', smokeSpec?.params == ['tracklane', 'other', 'atrium']
check 'smoke tests job: its script names the sites', smokeSpec?.script?.contains("site: 'other.example.com'") &&
  smokeSpec?.script?.contains("title: 'Other Thing With Spaces'") && smokeSpec?.script?.startsWith("@Library('pipelines') _") &&
  smokeSpec?.script?.contains('smokePipeline(projects: [')
def sweepJob = smokeJob.find { it.name == 'security-sweep' }
check 'security sweep job: a box per project', sweepJob?.params == ['tracklane', 'other', 'atrium']
check 'security sweep job: runs securityPipeline with the projects', sweepJob?.script?.contains('securityPipeline(projects: [') &&
  sweepJob?.script?.contains("repo: 'Someone/other-repo'")

def houseJob = smokeJob.find { it.name == 'housekeeping' }
check 'housekeeping job: one dry run box, not ticked', houseJob?.params == ['DRY_RUN'] && houseJob?.defaults == [false]
check 'housekeeping job: runs housekeepingPipeline', houseJob?.script?.contains('housekeepingPipeline()')

def credJob = smokeJob.find { it.name == 'credential-check' }
def cred = load('credentialPipeline', [:])
check 'credential check job: a box per credential, all ticked, as the pipeline knows them',
  credJob?.params == cred.boxes().keySet() as List && credJob?.defaults?.every { it }
check 'credential check job: runs credentialPipeline with the projects', credJob?.script?.contains('projects: [') &&
  credJob?.script?.contains("site: 'other.example.com'")

check 'credential check job: knows the Neon project of each project that rehearses', credJob?.script?.contains("credentialPipeline(neon: ['atrium':'misty-surf-01599179']")
def rehearseJob = smokeJob.find { it.name == 'atrium/rehearse' }
check 'rehearse job: a COMMIT box, empty for main', rehearseJob?.params == ['COMMIT'] && rehearseJob?.defaults == ['']
check 'rehearse job: its Neon project and database credential', rehearseJob?.script?.contains(
  "rehearsePipeline(repo: 'Chaitanya-NK/atrium', neonProject: 'misty-surf-01599179', database: 'atrium-database')")
def rehearse = load('rehearsePipeline', [:])
check 'rehearse: takes a commit, nothing else', rehearse.validCommit('3f2a1c4') && rehearse.validCommit('a' * 40) &&
  !rehearse.validCommit('main') && !rehearse.validCommit("3f2a1c4; rm -rf /") && !rehearse.validCommit('3F2A1C4')

// credentialPipeline: the ticked boxes, and one line for the description
check 'credential check: only ticked ones, in box order', cred.ticked([server: true, github: 'true', vercel: false]) == ['github', 'server']
check 'credential check: a line per check, in box order', cred.summary([server: ['Server key on a: logs in', 'Server key on b: logs in'],
  github: ['GitHub token (me): works, never expires'], vercel: []]) ==
  'GitHub token (me): works, never expires · vercel: did not finish · Server key on a: logs in · Server key on b: logs in'

// housekeepingPipeline: only a ticked box, or no box yet, means a dry run
def house = load('housekeepingPipeline', [:])
check 'housekeeping: box not ticked cleans', !house.dryRun([DRY_RUN: false])
check 'housekeeping: box ticked only looks', house.dryRun([DRY_RUN: true]) && house.dryRun([DRY_RUN: 'true'])
check 'housekeeping: no box yet only looks', house.dryRun([:])

// securityPipeline sums up what it found, one line per project
def sweep = load('securityPipeline', [:])
def found = [
  Tracklane: [version: 'v0.3.0', Secrets: 'passed', Dependencies: 'failed', Images: 'passed'],
  Atrium: [version: 'v0.2.0', Secrets: 'passed', Dependencies: 'passed', Images: 'none to scan'],
  New: [version: 'no release', Secrets: 'passed'],
  Stuck: [:],
]
check 'security sweep: a line per project', sweep.summary(found) == [
  'Tracklane v0.3.0: Secrets passed, Dependencies failed, Images passed',
  'Atrium v0.2.0: Secrets passed, Dependencies passed, Images none to scan',
  'New no release: Secrets passed',
  'Stuck: did not start',
]

// Every vars/ file and jobs.groovy compile
new File(root, 'vars').listFiles().findAll { it.name.endsWith('.groovy') }.sort().each { f ->
  try {
    new GroovyShell(loader).parse(f)
    check "compiles: vars/${f.name}", true
  } catch (e) {
    check "compiles: vars/${f.name} (${e.message})", false
  }
}

if (failures) {
  println "${failures} failed"
  System.exit(1)
}
println 'all passed'

