# Release tagging: end-to-end scenarios

Reference for `setversion.sh`, `release-rc.sh`, `release-tag.sh`, and `release-version.sh` (all under `scripts/release/`), and for the "Release Core/Pro (Tag-based, Auto-Backport)" Rundeck jobs that wrap them. Covers every scenario the tooling is designed to handle, what happens, and why.

**Shared between rundeck and rundeckpro.** `release-rc.sh`, `release-tag.sh`, and `release-version.sh` live here (rundeck) and are the single copy for both repos - the Release Pro job invokes `rundeck/scripts/release/release-rc.sh` directly against rundeckpro's own git/GitHub context (via its working directory) instead of keeping a duplicate. Only `setversion.sh` differs per repo (this repo writes `version.properties`; rundeckpro writes `gradle.properties` and handles its own additional release types) - each repo keeps its own `scripts/release/setversion.sh`.

Invoked by a single Rundeck job, run by one operator at a time - not designed for concurrent/parallel invocation. On a conflict the script hands off to a human via a rescue branch and manual instructions rather than trying to guard against a second run or third-party activity touching the same branch.

## Routing: which script runs

| `releaseType` | Script | Commit input |
|---|---|---|
| `alpha1`, `alpha2`, `rc1` (minor `X.Y.0`) | `setversion.sh --tag <version> <type> <commit>` | **Required** - no prior RC tag for that version yet |
| `rc1` (patch `X.Y.P`, `P > 0`) | `release-rc.sh <version> rc1` | **Forbidden** - base is the previous patch GA `vX.Y.(P-1)` (e.g. `v6.4.0` for 6.4.1, `v6.4.1` for 6.4.2), then labeled PRs are cherry-picked |
| `GA` | `setversion.sh --tag <version> GA` | **Forbidden** - re-tags the highest existing RC for the version |
| `rc2`, `rc3`, ... | `release-rc.sh <version> <rc#>` | **Forbidden** - resolved automatically (previous RC tag, or an existing `rescue/<tag>` branch) |

The Rundeck job fails fast on a mismatched `releaseType`/commit combination, before any git operation runs.

## The label system

- **`rc-backport-<version>`** (e.g. `rc-backport-6.2.0`, `rc-backport-6.4.1`) - applied by a human to a merged PR to mark it for backport into that version's RC line. Scoped to the full version (not just major.minor, and not tied to a specific rc number). For **minor** releases, automated cherry-pick runs from **rc2** onward (rc1 is an explicit commit via `setversion.sh`). For **patch** releases (`PATCH > 0`), automation includes **rc1**, which cherry-picks onto the **previous patch GA `vMAJOR.MINOR.(PATCH-1)`** - so fixes from earlier patches carry forward without relabeling, and that GA must exist first (exit 4 otherwise) - then rc2+ continues from the prior patch RC tag as usual.
- **`rc-backport-<version>-applied`** - applied by the script once a PR is confirmed part of a tagged (or about-to-be-tagged) RC. Authoritative "already applied" signal, checked before the cherry-pick trailer. **If you ever manually cherry-pick a labeled PR into the RC lineage yourself, push the branch or tag it lives on FIRST, then add this label** (never before pushing - see Scenario 4 for why) - the next run doesn't know a PR is in unless the label or trailer says so, and will otherwise try to re-apply it. The script itself only ever adds this label **after `--push` and after the tag genuinely exists** - never speculatively - since a local-only tag can vanish with the checkout while the label would remain, durable and visible to everyone, on GitHub.
- Not to be confused with the pre-existing, unrelated **`backport-completed`** label (paired with `auto-backport`/`backport-to-release/X.Y.x`), which belongs to a different system entirely: backporting merged PRs to maintenance branches post-GA.

## Scenario 1: Normal rc2+ cut, everything applies cleanly

```
release-rc.sh 6.2.0 rc2 --push
```

1. Resolves `v6.2.0-rc1` (the previous RC tag) and checks it out detached.
2. Looks up every merged PR labeled `rc-backport-6.2.0`.
3. Cherry-picks each one not already applied, in merge order, onto that base.
4. Tags the result `v6.2.0-rc2` and pushes it.
5. Labels every freshly-applied PR `rc-backport-6.2.0-applied` - **only now**, after the tag exists (see Scenario 3 for why not sooner).

## Scenario 2: Nothing labeled for this version

```
release-rc.sh 6.2.0 rc2 --push
# Error: No merged PRs found with label 'rc-backport-6.2.0'. Refusing to cut v6.2.0-rc2 ...
```

Refuses outright (exit 8) rather than silently re-tagging the previous RC's commit as-is. An rc2+ run with nothing labeled almost always means the wrong version was labeled, or nothing was labeled yet - not a genuine no-op release. A deliberate no-op re-tag has to go through `release-tag.sh` directly (the script prints the exact command).

## Scenario 3: A PR conflicts - CONFLICT and the rescue branch

```
release-rc.sh 6.2.0 rc3 --push
# ... PR #1234 conflict on: some/file.groovy - left out, continuing with the rest
# Error: 1 PR(s) marked CONFLICT above could not be cherry-picked cleanly.
```

- Every *other* labeled PR still gets attempted - one conflict doesn't hide the status of the rest.
- Everything that **did** apply cleanly is saved to a local `rescue/v6.2.0-rc3` branch (pushed too, with `--push`) - none of that work is lost.
- **Nothing is labeled yet**, even for the PRs that successfully cherry-picked in this run. Labeling happens only after the tag actually exists - labeling early and then aborting without tagging would mean a later, fresh run sees the label, skips that PR, and produces an RC silently missing it while still reporting success.
- The script refuses to tag (exit 7) and prints a resolve command **for each CONFLICT PR**. When the PR was actually classified (an ordinary cherry-pick conflict, or a confirmed rebase-merge range), that's an exact `git cherry-pick` command (a plain SHA, or a `<range-base>..<tip>` range for a multi-commit rebase-merge - see Scenario 5, using the wrong form silently drops commits). When the script itself couldn't classify the PR (commit not resolvable, or a GitHub API/patch-id lookup failed) it doesn't guess - it says to investigate and cherry-pick manually on the rescue branch instead, since a guessed command could be the wrong form.
- A PR whose commit isn't even resolvable in this checkout (shallow/partial clone, pruned object) is marked CONFLICT immediately, without ever attempting a cherry-pick - and a real conflict's cleanup (`git cherry-pick --abort`) itself failing (rare, but possible if the pick failed before starting a resumable sequencer state at all) is caught too. Neither can crash the whole run and lose the report/rescue branch for every PR that already succeeded.

## Scenario 4: Finishing a conflict - the rescue branch resume

After manually resolving on `rescue/v6.2.0-rc3` (cherry-picking the remaining PR(s), pushing the branch), **re-run the exact same command**:

```
release-rc.sh 6.2.0 rc3 --push
# Found existing rescue/v6.2.0-rc3 (abc1234) - resuming from it instead of starting the backport over.
```

- The script detects `rescue/v6.2.0-rc3` already exists (checked on origin first, then locally) and treats that alone as proof this run should finish it, not start the backport over. Its tip must be a verified descendant of `v6.2.0-rc2` (the previous RC tag), via `git merge-base --is-ancestor` - a same-named branch that isn't actually built on the right base (stale, unrelated, a name collision) is refused (exit 10), never silently tagged. Beyond that, it's trusted at face value - the real safety net for its actual content is the next step.
- It does **not** cherry-pick anything in this mode. Instead it verifies every currently-labeled PR is present at the branch's tip, via the `-applied` label or the cherry-pick trailer.
- If every PR checks out, it tags the branch's tip directly and backfills the `-applied` label on any PR that only had the trailer.
- If anything is still missing, it refuses again (exit 7) and points back at the same branch.

This keeps the whole flow - and its Slack/audit trail - inside the Rundeck job, instead of requiring a bare `release-tag.sh` call that bypasses the completeness check entirely.

**Push before you label.** After resolving on the rescue branch, `git push origin rescue/v6.2.0-rc3` *first*, then label the PR(s) you just resolved - never the other way around. The label is trusted on its own, so labeling a commit that only exists in your local checkout would let a run started elsewhere skip that PR while its commits don't durably exist anywhere yet.

**The rescue branch is never force-created or force-pushed.** If one already exists locally or on origin with different content than what this run just produced - most likely separate manual activity the auto-detection above didn't pick up as the resume candidate - creating/pushing refuses (exit 11) rather than overwriting it. Investigate what's there before proceeding.

**Once `v6.2.0-rc3` is genuinely created and pushed, `rescue/v6.2.0-rc3` is deleted** (best-effort) - both locally and, with `--push`, on origin - since the tag is now the durable record and the branch would just be confusing leftover state otherwise. This only happens when this run actually resumed from the branch: a fresh, conflict-free run never touches `rescue/<tag>` itself (a conflict would have exited earlier, before reaching cleanup), so a same-named branch found at this point in a fresh run was never inspected or used - most likely something else's, created during this run's own execution window - and is left alone rather than guessed at. Without `--push`, only the local branch is deleted - a remote copy (from an earlier `--push` run) is left alone, since this run never touched origin.

## Cleanup after a failed tag push

If `git push` for the new tag itself reports failure (network blip, permissions, etc.) after the tag was already created locally, `create_and_push_tag` doesn't just delete the local tag outright - a dropped connection can report failure client-side even though the server already applied the push. It checks `origin` directly first:

- Origin already has this exact tag -> treated as success (the push actually landed); the local tag is kept.
- Origin has a *different* tag by this name -> refuses and leaves the local tag for manual investigation, rather than guessing which is right.
- Origin genuinely has no such tag -> confirmed real failure; the local-only tag is deleted so a retry doesn't fail at tag creation ("already exists") before ever reaching the push again.
- Origin itself can't be reached to check -> leaves the local tag in place rather than deleting it without knowing the real remote state.

This applies to both `release-rc.sh` and `setversion.sh` (they share the same `create_and_push_tag` in `release-tag.sh`).

## Dry-run is a real rehearsal, not just a preview

`--dry-run` actually checks out the base commit and attempts every cherry-pick for real (aborting cleanly on conflict) - both are fully local and reversible, so a dry run genuinely tells you whether the backport would succeed, including real `CONFLICT`s, instead of unconditionally reporting every PR as "applied." Only the release-affecting writes stay simulated: creating/pushing the tag, creating/pushing the rescue branch, and applying GitHub labels are all printed as `[DRY-RUN] ...` rather than executed.

## Scenario 5: A rebase-merged, multi-commit PR

GitHub's "Rebase and merge" replays each of a PR's original commits individually onto the base - `mergeCommit` is only the **last** of that chain, not a single commit representing the whole PR (unlike a squash merge, which really is one commit for the whole diff). Cherry-picking just `mergeCommit` for such a PR would silently drop every earlier commit.

The script detects this in two stages, since a tip mismatch alone isn't proof - GitHub's rendered PR diff and a local `git diff` of the same content can differ for reasons unrelated to merge strategy (rename detection, diff config), which could otherwise misclassify a squash PR and let the computed range sweep in unrelated commits from mainline history:
1. Compare `mergeCommit`'s patch-id against the full PR diff's patch-id. **Match** -> squash-merge (or a naturally single-commit PR) - single cherry-pick, as normal, nothing further to check. **Mismatch** -> possibly rebase-merge, continue to step 2.
2. Compute the range `mergeCommit~N..mergeCommit` (N = the PR's original commit count) and verify *its own* aggregate patch-id also matches the full PR diff. **Match** -> confirmed rebase-merge, cherry-pick the whole range instead of just the tip. **No match** (or the range's base commit isn't reachable, e.g. shallow history) -> marked **CONFLICT** for manual classification - this is an expected, documented outcome when the PR's history doesn't cleanly fit either model, not an undocumented failure - rather than guessing and risking an incomplete or incorrect backport.

## Scenario 6: Multiple RC generations, some PRs old, some new

Say 3 PRs were backported into `rc2`, and 2 more get labeled and merged before `rc3` is cut:

```
release-rc.sh 6.2.0 rc3 --push
```

- Looks up **every** PR ever labeled `rc-backport-6.2.0` - all 5, regardless of which rc they were originally meant for (the label doesn't encode an rc number).
- The 3 from `rc2` are found already-applied (via label or trailer, since `rc2`'s tag is now `rc3`'s base) and skipped.
- The 2 new ones get cherry-picked fresh.
- Result: `rc3` = `rc2` + the 2 new PRs, correctly, with no re-application and no omissions.

## Scenario 7: `alpha#` / minor `rc1` (needs a commit), patch `rc1`, and `GA`

```
setversion.sh --tag 6.2.0 rc1 <commit> --push   # minor rc1 - commit required
release-rc.sh 6.4.1 rc1 --push                  # patch rc1 - base v6.4.0 GA (6.4.2 rc1 would use v6.4.1)
setversion.sh --tag 6.2.0 GA --push             # GA - no commit, re-tags the highest existing RC
```

The Rundeck job's `Commit SHA` option enforces this before running anything:
- Given for `GA`, `rc2`+, or **patch** `rc1` -> job fails fast, error names which type forbids it.
- Missing for **minor** `rc1` / `alpha1` / `alpha2` -> job fails fast, error names which type requires it.
- Accepts either a bare SHA or a full GitHub commit URL (the URL prefix is stripped automatically).

## Reference: exit codes (`release-rc.sh`)

Only the codes the script actually assigns via an explicit `exit N`. A few other failures (e.g. `git rev-parse`/`git merge-base` erroring on something unexpected) propagate whatever raw exit status *that* command returned, under `set -e` - not one of these.

| Code | Meaning |
|---|---|
| 2 | Usage error: missing `<version>`/`<rc#>`, or an unexpected extra positional argument |
| 3 | Bad `<version>` format; `<rc#>` doesn't match `rc<N>`; or minor-line `rc1` (use `setversion.sh`) |
| 4 | Previous RC tag not found |
| 5 | `<version>-<rc#>` tag already exists |
| 6 | `release-tag.sh` not found next to this script |
| 7 | One or more PRs still CONFLICT/missing - see the rescue branch and per-PR resume commands |
| 8 | No PR is labeled for this version at all |
| 9 | The labeled-PR fetch hit its safety cap - there may be more than were retrieved |
| 10 | A `rescue/<tag>` branch exists but isn't a descendant of the previous RC tag - refused rather than trusted |
| 11 | A `rescue/<tag>` branch (or its remote) already exists with different content than this run's candidate - refused rather than force-overwritten |
| 13 | A labeled, merged PR has no resolvable `mergeCommit` - refused rather than silently dropped from the set |
| 14 | The labeled PR set changed (a PR was labeled, unlabeled, or newly merged) since this run started - refused rather than tagging a stale snapshot; also raised if the same re-check right before tagging can't reach GitHub at all |
