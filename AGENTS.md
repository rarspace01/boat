# Agent Guidelines

boat searches torrents, downloads them through multifilehosters and files them into a movie and series library. It is a
Spring Boot application in Kotlin (Java 25, Gradle) with MongoDB and rclone.

## Documentation
Read the one that fits the task, and update it in the same change when the behaviour it describes changes:

| Document | Read it |
|---|---|
| [docs/architecture.md](docs/architecture.md) | before adding a class, a package or a dependency: the packages, their layers and the rules of the code |
| [docs/decisions.md](docs/decisions.md) | before changing behaviour or "fixing" something that looks odd: deliberate decisions and accepted limits |
| [docs/adr/0001-concurrency.md](docs/adr/0001-concurrency.md) | before touching jobs, threads or executors |
| [docs/backlog.md](docs/backlog.md) | for open work and its undecided questions |
| [README.md](README.md) | for the settings, the setup and what every feature does for the user |
| [clients/transcriber/README.md](clients/transcriber/README.md) | for the transcription clients (Python) |

New documentation goes into `docs/` and into this table. Don't add review reports or finished to-do lists, the git
history has them.

## Build & Test
- `./gradlew test`: the offline unit tests. A single class: `./gradlew test --tests 'boat.PackageDependencyTest'`.
- `./gradlew integrationTest`: starts the whole application offline (`boat.app`, `boat.repositories`; the tests against a
  real MongoDB need Docker and are skipped without it).
- `./gradlew check`: both. `./gradlew liveTest` needs the internet and isn't part of it.
- The sources are in `src/main/java/boat` and `src/test/java/boat`, also the Kotlin ones.
- `PackageDependencyTest` fails on a new dependency between packages, see the architecture.
- A new setting goes into `BoatSettings` and the table in the README.
- Every push to `main` which changes more than documentation or the transcription client is released and restarts the
  server.

## Path Restrictions & Sensitive Data
- **Forbidden paths & strings**:
  - Never use absolute local user paths (anything under `/home/<user>/`) anywhere in the codebase, tests, comments, or documentation.
  - Never use the name of the author's private media database directory (the all-caps directory name under the author's media root) in test paths, filenames, or examples. Use generic paths instead (e.g. `~/Series-Shows/...`, `~/Movies/...`, or mock directories).
  - Avoid copyrighted movie or TV show names in strings, comments, tests, etc.
- **Path conventions**:
  - Always use sanitized relative or mock paths such as `~/Series-Shows/` instead of real absolute media paths.

## Commits & Pull Requests
- Use [Conventional Commits](https://www.conventionalcommits.org/) for commit messages and pull request titles:
  `<type>: <Description>`, e.g. `fix: Keep a torrent in error until its transfer shows the error`.
  - Types: `feat` (new behaviour), `fix` (bug fix), `refactor`, `test`, `docs`, `chore`, `ci`, `build`, `perf`.
  - The description starts with a capital letter, is in the imperative and has no period at the end.
  - The body says what was wrong and why the change fixes it, not only what changed.
