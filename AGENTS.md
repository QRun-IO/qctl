# qctl

Level: Installed by others

## Before editing

Read [README.md](README.md) for setup and conventions on this branch.

## Where to work

Key files and directories include `qctl-cli/`, `qctl-core/`, `qctl-integration-tests/`.
Exercise command parsing and integration behavior separately. Keep real service credentials out of fixtures.

## Checks

Check active profiles in `pom.xml` and use the test procedure for the affected module.
Run `git diff --check` and report failed or skipped checks, including any missing prerequisites.

## Differences

This branch has no root Maven wrapper. Check its Maven and JDK requirements before building.
