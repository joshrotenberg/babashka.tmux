# Development

Run both transports against the tmux on your `PATH`. CI uses Babashka
1.13.231, Java 21 for the JVM run and clj-kondo 2026.12.07. The
`bb clojure` command launches JVM Clojure using the project's `deps.edn`.

```sh
script/test bb test
script/test bb jvm-test
bb lint
bb jar
bb smoke
```

`bb jar` builds the library and its Maven POM. `bb smoke` runs the
[downstream example](../test/consumer/smoke.clj) from a temporary directory
on both runtimes with the jar as the only source of clj-tmux. See the
[release guide](releasing.md) and [changelog](../CHANGELOG.md).

## Tests and CI

Tests use random private sockets and an empty tmux config by default.
`script/test` also isolates the socket directory, unsets `EDITOR` and
`VISUAL` so tmux keeps its default key mode, stops any remaining test
servers and fails on leaks or uncaught thread exceptions in the output.
The 100 individual queries and the batch of 50 commands check the returned
pane IDs on both transports. Timings are diagnostic and can vary with
machine load.

Linux CI builds tmux 3.5a, 3.7c and 3.8 from release archives verified by
SHA-256. It runs Babashka on all three, repeats the timeout and shutdown
tests on 3.8 and runs the JVM suite on 3.8. macOS uses Homebrew's current
tmux. The jobs log the versions they run.

CI caches Maven and Git dependencies by OS, architecture, runtime,
Babashka version and the contents of `bb.edn` and `deps.edn`. When either
file changes, CI can reuse earlier downloads for the same platform and
runtime. Release builds only restore an exact JVM cache match from
`main`. Preparation fetches any missing dependencies. If preparation
fails, CI waits 5 seconds and tries Google's Maven Central mirror. A
second retry uses `repo.maven.apache.org` after 15 seconds. Each successful
prefetch populates the local Maven cache and is checked with the original
command. Tests run once after preparation succeeds.

To run preparation separately or check the retry logic offline, use

```sh
script/prepare-test-deps babashka
script/prepare-test-deps jvm
script/prepare-test-deps build
script/test-prepare-deps  # simulates success, retries and failure offline
```

To reproduce one Linux job on Ubuntu, choose a version and build it into
a temporary directory. The build leaves the system tmux in place.

```sh
sudo apt-get install build-essential bison libevent-dev libncurses-dev pkg-config
bin=$(mktemp -d)
script/build-tmux 3.5a "$bin"
PATH="$bin:$PATH" script/test bb test
```

Before release, record the local tmux versions and transports tested.
Check Linux and macOS CI separately on the exact revision proposed for
release. A green run on an earlier commit covers only that commit.

## Downstream consumer

Run these commands from the checkout root with tmux on `PATH` and Java
installed. The consumer uses `:local/root` and its own dependency file.

```sh
cd test/consumer
bb --config deps.edn smoke.clj
bb clojure -M smoke.clj
```

The consumer mixes all four namespace pairs on one private server,
sends input over control mode, checks a lifecycle snapshot and verifies
the closed-connection error. CI runs it on both runtimes with tmux 3.8.
To check a Git revision from outside the checkout, copy `smoke.clj` to
an empty directory, use the [Git dependency](../README.md#install) in
`deps.edn` there and run the same two commands.
