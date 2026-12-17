# Releasing clj-tmux

The Git tag is `vX.Y.Z` and the Clojars coordinate is
[`io.github.joshrotenberg/clj-tmux`](https://clojars.org/io.github.joshrotenberg/clj-tmux).
The initial version is set to `0.1.0`. The starting value `0.0.0` in
`version.txt` and the release manifest is for local builds only.

## Before the first release

- Verify that the Clojars account can publish to `io.github.joshrotenberg`.
  Store a deploy token as the Actions secret `CLOJARS_TOKEN`. Set the
  repository variable `CLOJARS_USERNAME` if the account differs from
  `joshrotenberg`.
- To run CI automatically on release PRs, set `RELEASE_PLEASE_TOKEN` to a
  fine-grained token scoped to this repository with read and write access
  to Contents, Pull requests and Issues. The fallback `GITHUB_TOKEN`
  needs “Allow GitHub Actions to create and approve pull requests” in
  Settings under Actions, General. PRs opened with that token may need
  a maintainer push to trigger CI.
- Check that the release PR can get the approvals required by the
  branch rules. Review the first changelog for important changes that
  predate conventional commit titles, including the [rename](migration.md).

## Review and publish

1. Squash PRs with conventional commit subjects. A push to `main` runs
   [release-please](../.github/workflows/release-please.yml). When there are
   releasable changes it opens or updates a release PR. Before 1.0,
   `fix:` and `feat:` bump the patch version and `feat!:` bumps the minor.
   A later push to `main` can rebuild the release branch and discard edits
   made there, including the PR description. Edit the notes last.
2. Check the proposed version in `version.txt`, the release manifest and
   the README against the changelog. For the first release, remove the
   README's placeholder notice once the coordinate is updated. Confirm
   CI passed for that revision on Linux and macOS, including the JVM,
   all supported tmux versions and both transports.
3. **Merge the release PR only when ready to publish.** The workflow
   creates the tag and GitHub release, then checks out the tag and runs
   both suites on tmux 3.8. It builds the jar, runs both consumers on it
   and uploads that same jar and its POM to Clojars. Only the upload step
   receives the deploy token.
4. Confirm the published version on Clojars and try the README dependency
   in a clean project. For a Git pin, obtain the commit with
   `git ls-remote https://github.com/joshrotenberg/clj-tmux.git refs/tags/vX.Y.Z`.

## Local checks

From the repository root with Babashka, Java 21, clj-kondo and tmux on
`PATH`, run these commands without credentials.

```sh
bb lint
script/test bb test
script/test bb jvm-test
bb jar
bb smoke
```

Inspect `target/clj-tmux-<version>.jar` and the POM under
`target/classes/META-INF/maven/io.github.joshrotenberg/clj-tmux/`.
The jar includes the MIT license and both sets of public namespaces.

## If publication fails

The GitHub release and tag may already exist. Check Clojars first.
If the version is absent, correct any credential or infrastructure
problem and rerun only the failed `clojars` job for that release.
If the artifact needs a code change or the version is already published,
prepare a new patch release. Keep existing tags and artifacts intact.
