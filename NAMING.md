# Naming and compatibility

Proposal for [#18](https://github.com/joshrotenberg/babashka.tmux/issues/18).
No rename has been approved. Keep using the [current Git dependency](README.md#install)
and the `babashka.tmux` namespaces.

## Recommendation

If the project wants a name that signals support for both runtimes, prefer
`clj-tmux` over `tmux`. Keep the repository, dependency key and Clojure
namespaces separate decisions. A repository rename alone requires no source
changes to `require` forms.

| Public surface | Today | Project-prefixed option | Short option | Suggested alias |
| --- | --- | --- | --- | --- |
| Driver and server maps | `babashka.tmux` | `clj-tmux.core` | `tmux.core` | `tmux` |
| Control connections | `babashka.tmux.control` | `clj-tmux.control` | `tmux.control` | `control` |
| Pane input, output and watchers | `babashka.tmux.io` | `clj-tmux.io` | `tmux.io` | `io` |

The short option is easy to type but claims a generic top-level namespace.
Two dependencies with a `tmux/core.clj` resource can shadow each other on
the classpath. Aliases keep call sites equally short under either option.
The prefixed files would live under `src/clj_tmux/` with names `core.clj`,
`control.clj` and `io.clj`. Clojure converts the hyphen to an underscore.

Treat documented functions, macros, options, result and event maps, and
error keywords in the public namespaces as the compatibility surface.
Include `babashka.tmux.lifecycle` if [#20](https://github.com/joshrotenberg/babashka.tmux/pull/20)
lands, using the same prefix and the alias `lifecycle`. Keep
`babashka.tmux.impl`, its subnamespaces, test helpers and the internals of
connections and watchers private to the library.

## Name checks on 2026-12-14

- [GitHub repository search](https://github.com/search?q=clj-tmux+in%3Aname&type=repositories)
  returned `shadow-cljs-tmux` projects and no exact `clj-tmux` match.
  Searches for Clojure namespace declarations for the six candidate names
  above found no exact match. Related code includes
  [`libtmux.core`](https://github.com/libtmux/libtmux-java/blob/ac70752fbb8728c8b5c3ddcb2f4660279e4c59db/libtmux-clojure/src/main/clojure/libtmux/core.clj)
  and [`libtmux.control`](https://github.com/libtmux/libtmux-java/blob/ac70752fbb8728c8b5c3ddcb2f4660279e4c59db/libtmux-clojure/src/main/clojure/libtmux/control.clj).
- [Clojars](https://clojars.org/search?q=tmux) lists `io.github.hive-agi/hive-tmux`
  and `speclj-tmux`. Searches for `clj-tmux` on [Clojars](https://clojars.org/search?q=clj-tmux)
  and [Maven Central](https://search.maven.org/solrsearch/select?q=a%3A%22clj-tmux%22&wt=json)
  returned no matches. Neither registry returned metadata for the proposed
  `io.github.joshrotenberg/clj-tmux` coordinate.

These searches cover indexed public results only. Repeat them and verify
group ownership and publishing permissions before choosing a coordinate.

## If a rename is approved

1. Tag the last compatible revision and document its full SHA. Rename the
   repository, keep the old path free for GitHub redirects and test both
   URLs from fresh dependency caches. Update remotes, badges, docs, links
   and CI references together.
2. Update the Git example in both `bb.edn` and `deps.edn` instructions.
   The hypothetical dependency below assumes the repository has moved.
   Replace the old entry to avoid loading two copies of the library.

   ```clojure
   {:deps {io.github.joshrotenberg/clj-tmux
           {:git/url "https://github.com/joshrotenberg/clj-tmux"
            :git/sha "<full-tested-commit-sha>"}}}
   ```

3. If the namespaces also change, add the new entry points in the same
   dependency. Keep the existing namespaces callable through a documented
   transition period. Use explicit forwarding definitions for qualified
   calls and preserve arities, macro expansion and metadata. Keep one
   implementation and preserve literal error keywords such as
   `:babashka.tmux.control/closed`. Moving a definition that uses
   `::closed` can silently change its value.
4. Run both old and new consumer examples on Babashka and the JVM in CI.
   Check mixed calls on the same server and connection, update lint hooks
   and examples, and run the full Linux and macOS suites. Publish the
   alias mapping, tested SHAs, deprecation window and rollback instructions
   in the release notes. Remove old entry points only in an announced
   breaking release.

## Check a downstream consumer

From the checkout root, run the same standalone consumer on both runtimes
with tmux on `PATH` and Java installed.

```sh
cd test/consumer
bb --config deps.edn smoke.clj
bb clojure -M smoke.clj
```

The consumer resolves the checkout via `:local/root`. It starts a private
server by subprocess, queries the pane and sends input through control mode,
checks the closed-connection keyword and cleans up. To test a Git revision,
copy `smoke.clj` to an empty directory, put the [installation map](README.md#install)
in `deps.edn` there with the exact SHA, and run the two commands from that
directory. This also checks dependency resolution outside the checkout.
