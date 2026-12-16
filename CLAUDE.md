# TinyBase: a relational database from scratch in Java

You are implementing this project from scratch in this repository.

## Sources of truth
- `PLAN.md`: goal, scope, architecture, milestones and acceptance criteria.
- `CONVENTIONS.md`: toolchains, testing, CI, README and commit-message rules.
If they conflict, `PLAN.md` wins for this project. The Git rules below override everything else.

## Git rules (mandatory)
The user pushes and merges all branches herself. You work only in the local repository.
- **Never** run `git push` (any form), `git merge`, `git rebase`, `git pull`, `git reset --hard`, `git branch -D` or any force operation.
- **Never** create, merge or comment on pull requests, and never use `gh` or any other tool that changes the remote.
- **Never** commit to `main`. Before starting a milestone, check that the working tree is clean and that you are on an up-to-date `main` (the user updates it). Then create a local branch `milestone/m<N>-<short-name>`, e.g. `milestone/m1-resp-protocol`.
- Commit locally on that branch only. Use small Conventional Commits.
- Commit messages contain only the message itself. **Never** add a `Co-Authored-By: Claude …` trailer, a "Generated with Claude Code" line or any other AI attribution, in commits, code comments or docs.
- When the milestone is done, **stop**. Report the branch name, a summary of the changes, the test and lint results, and anything the user should check. Then wait for the user.
- Start the next milestone only when the user says so. They will have merged the previous branch and updated `main`. If `main` does not contain the previous milestone yet, say so and wait.
- If a task seems to need a remote operation (publishing a package, deploying, pushing a tag), prepare everything locally and give the user the exact commands to run.

## How to work
1. Read `PLAN.md` and `CONVENTIONS.md` completely before writing any code.
2. Start with Milestone 0 (scaffolding) and continue in order. One milestone per branch.
3. Within a milestone: write tests alongside code, run them often, keep the build green.
4. Before reporting a milestone done: run all checks, update README and docs, and tick its checkboxes in `PLAN.md`.
5. If a requirement is unclear, choose the simplest option that fits the plan and log it in `docs/DECISIONS.md`. Ask the user only when a choice is expensive to reverse (data model, public API, licence).
6. Stretch goals come only after every MVP milestone is done.

## Commands
Keep the "Commands" section of `README.md` current (install, dev, test, lint, build, run). Use those commands yourself before every commit.
