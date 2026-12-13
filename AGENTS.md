# Formatting

Try to use REPL if available.

Run `bb cljfmt fix` after editing Clojure or EDN files, then use
`bb cljfmt check` to verify formatting before finishing.

The task formats staged, unstaged, and untracked `.clj`, `.cljs`, `.cljc`, and
`.edn` files. It requires Babashka and the `cljfmt` CLI on PATH.

See `CLAUDE.md` for project architecture and development commands.
