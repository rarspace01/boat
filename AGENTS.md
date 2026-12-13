# Agent Guidelines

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
