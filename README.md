<img src="assets/icon.svg" width="64" height="64" alt="">

# regit

Regit is a Java 25 library for cloning SHA-1 Git repositories, working with the index, creating and replaying commits, managing branches and linked worktrees, and synchronizing with remotes. The core has no runtime dependencies. Applications call its Java API directly.

Documentation: [regit.hoori.dev](https://regit.hoori.dev)

## Installation

```xml
<dependency>
  <groupId>dev.hoori.regit</groupId>
  <artifactId>regit</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

Snapshots are published to `https://central.sonatype.com/repository/maven-snapshots/`. Add this repository with snapshots enabled to use a `-SNAPSHOT` version.

## Build and verify

Run `mvn clean verify` with JDK 25 and Maven. The integration tests require a Git executable with `http-backend` and a loopback interface. They create temporary repositories, compare object IDs with native Git, exercise both sides of the working-tree/index boundary and exchange data with a native smart HTTP server.

Run `mvn -f pom-all.xml clean verify` to build both the core and the optional `dev.hoori.regit:regit-ssh` adapter. The SSH integration test uses `ssh`, `ssh-keygen` and a temporary loopback server with its own keys. It skips when `/usr/sbin/sshd` is unavailable.

### Local performance measurements

After building the core, run the standalone workload with JDK 25.

```sh
java --class-path target/classes benchmarks/Workflows.java 1000 250
```

The arguments set the number of untracked files outside the selected directories and the number of linear commits. The workload creates a temporary repository with two tracked files. It times repeated staging of the unchanged `src` and `docs` directories, full status, the first 50 log entries and the entire history. Each result is the median of 15 iterations after five warmups. Setup and cleanup are outside the timed sections. Compare builds on the same machine and filesystem. These warm-cache timings do not predict cold starts or performance on packed repositories.

## One branch per agent

```java
import dev.hoori.regit.Identity;
import dev.hoori.regit.Repository;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;

var main = Repository.init(Path.of("project"), "main");
var author = new Identity("Alix", "alix@example.org", OffsetDateTime.now());
Files.writeString(Path.of("project/README.md"), "First version\n");
main.stage("README.md");
main.commit("Start project\n", author);

var branch = main.createBranch("agent/docs");
var checkout = Path.of("docs-checkout");
var agent = main.addWorktree(checkout, branch);
Files.writeString(checkout.resolve("README.md"), "Updated version\n");
agent.stage("README.md");
var tip = agent.commit("Update documentation\n", author);

main.merge(branch, author, "Merge documentation\n");
main.removeWorktree(agent);
main.deleteBranch(branch);
```

`Repository.open(path)` reopens a worktree or bare repository. `branches()`, `branch()`, `head()`, `headCommit()` and `worktrees()` expose its current state. An unborn branch has an empty head. A linked checkout has its own HEAD, index and operation lock. Different agents can commit concurrently on separate branches. Branch deletion checks reachability from the current HEAD and checkout ownership.

Use `repo.getCommit(revision)` (or `repo.getCommit(branch)`) to inspect an individual `Commit` (`id`, `tree`, `parents`, `author`, `committer`, `message`, `subject()`, `body()`), resolving branches, tags (including annotated tags), abbreviated SHA-1 prefixes and `~`/`^` ancestry expressions. Use `repo.log()`, `repo.log(limit)`, `repo.log(branch, limit)`, `repo.log(commit, limit)`, `repo.log("v1..main")` or a fluent `Log` query (`from`/`include`/`exclude`/`range`/`symmetricRange` accepting `Branch`, `Commit` or revision strings, `author`/`committer` accepting `Identity`, regex or `Pattern`, `paths` accepting `Path` or strings, plus `order`, `limit`, `skip`, `reverse`, `firstParent`, `mergesOnly`/`noMerges`, `grep`, `since`/`until`, `all`/`branches`/`tags`) to traverse history in Git-compatible order across loose and packed objects, including bare repositories and detached HEADs.

A `Branch` identifies a local ref by repository and name. Obtain one from `createBranch(name)`, `currentBranch()`, `branch(name)` or `localBranches()`. All worktrees of the repository can use it. `merge(branch, ...)` follows that named ref, while `merge(agent, ...)` follows the branch currently checked out by the agent. Deleting and recreating a branch under the same name makes an existing handle refer to the recreated ref.

Use `repo.stage(Path.of("src"), Path.of("docs"))` to stage selected directories together. Discovery visits each selected subtree once, including when selections overlap. Tracked deletions come from the index. Regit can still recheck tracked files outside the selection when their cached file information is unreliable.

The string overload of `stage` takes exact repository-relative file names. Staging a missing tracked file records deletion. Commits consume the index and store the supplied message verbatim. Include the trailing newline for parity with an ordinary `git commit -m`. The author and committer carry explicit timestamps and numeric UTC offsets.

A single `repo.status()` reports changes ready to commit in `staged()`, local edits in `unstaged()`, new paths in `untracked()` and unmerged paths in `conflicts()`. A file edited after staging can occur in both change maps. Both `status.isClean()` and `repo.isClean()` count unresolved conflicts. An untracked nested repository or linked worktree appears as one directory ending in `/`. Recursive staging skips its contents and explicit staging of a file inside it fails.

Status and staging honor worktree-local `.gitignore` files from the root down to the file’s directory, the shared repository’s `info/exclude`, and the global excludes file (`core.excludesFile`, defaulting to `$XDG_CONFIG_HOME/git/ignore` or `~/.config/git/ignore`). A deeper rule can override a parent rule while the parent directory remains visible. Already indexed files remain eligible for staging, including deletions. If any new path passed to `stage(...)` is ignored, the call raises `IOException` before writing any blobs or updating the index. Rules are reread on each operation.

Use `repo.unstage("src/Main.java")` or `repo.unstageAll()` to reset index entries to HEAD while keeping edits on disk. `repo.restore("src/Main.java")` discards working edits using the index. `repo.restoreFrom(commit, Path.of("src/Main.java"))` uses a specific commit and leaves the index intact. These operations accept literal files and directories.

With a default author, `Commit applied = repo.cherryPick(topicCommit)` applies a single commit and preserves its author and message. `repo.revert(applied)` records the inverse change. Specify the one-based mainline parent for a merge commit, for example `repo.revert(mergeCommit, 1, author)`. Conflicts raise `MergeConflict` without pausing or moving HEAD.

## Stage a single change

For a tracked text file with unstaged edits, pass the file diff and the hunks you want to commit together. The file supplies the path and object IDs that identify the snapshot.

```java
DiffOptions options = DiffOptions.defaults().paths("src/Main.java");
FileDiff file = repo.diff(options).files().getFirst();
repo.stage(file, file.hunks().getFirst());
```

To undo a selection in the index, get a fresh file diff from `repo.diffStaged(options)` and pass it with the selected hunks to `repo.unstage(file, hunks)`. Both operations preserve the working file and reject stale diffs. See [partial staging](docs/content/docs/staging-and-commits.mdx#partial-staging).

## Synchronization and history

```java
var bare = Path.of("central.git");
Repository.initBare(bare, "main");
main.push(bare, "main");

var second = Repository.cloneFrom(bare, Path.of("second")).withAuthor(author);
second.pull(second.remote("origin"));
```

A clone requires a new or empty destination. It copies advertised branches and tags, configures `origin` and checks out the default branch with upstream tracking. Use `Repository.cloneFrom(url, destination, "release", fetchOptions)` to select another branch.

For HTTPS, pass `HttpCredentials.bearer(token)`, `HttpCredentials.basic(user, password)` or an endpoint-aware provider to `FetchOptions.defaults().credentials(...)` and `PushOptions.defaults().credentials(...)`. Credentials stay out of Git config. Supply them per operation and use a client with redirects disabled.

For SSH, pass an `SshTransport` to both options via `.ssh(transport)`. The optional adapter `dev.hoori.regit.ssh.OpenSsh.defaults()` uses the system SSH client, agent and known hosts in batch mode. It requires a trusted host key. Both `ssh://git@host/team/project.git` and `git@host:team/project.git` are supported.

For a configured remote, `repo.pull(repo.remote("origin"))` uses the upstream branch or the current branch name. If the server no longer advertises that branch, pull fails even if the old tracking ref still exists. After `repo.fetch("origin", FetchOptions.defaults().prune())`, a missing configured upstream reports `tracking.gone()` and formats as `[gone]`.

For HTTP(S), pass a `SmartHttpRemote` constructed with the repository URI and a `java.net.http.HttpClient` to the same push and pull methods. The caller owns client authentication and TLS configuration. The transport uses Git smart HTTP v0, validates the received pack and checks the server's ref-update status. Push requires a fast-forward by default. Pull fetches an explicitly named remote branch and merges into the current branch. An empty local branch can receive its initial history via pull.

`merge(source, committer, message)` fast-forwards when possible and otherwise writes a two-parent merge commit. `rebase(onto, committer)` replays a linear topic in oldest-first order, preserving original authors and messages. Both handle additions, deletions, executable bits and separated edits in UTF-8 text. By default an unresolved path raises `MergeConflict` before publishing any ref or changing the checkout. Use `MergeOptions.defaults().allowConflicts()` or `RebaseOptions.defaults().allowConflicts()` to pause with conflict markers and index stages. Pausing checks for untracked collisions before changing files. Aborting restores the affected paths while keeping unrelated unstaged edits. The default content strategy bounds its diff calculation to one million cells per side after trimming common lines.

Use `repo.blame("src/Main.java")` for the commit, author and original location of each line at HEAD. Pass a `CommitRef` as the first argument to inspect another revision. Regit records HEAD and branch updates in Git's reflog format. Use `repo.reflog()` for this worktree's HEAD or `repo.reflog(branch)` for a local or remote-tracking branch. See the [history examples](docs/content/docs/log-and-history.mdx).

## Host a bare repository

A bare repository stores shared objects and refs and has no working directory or staging area of its own. Use `Repository.initBare` once to provision it, then `Repository.open` on restart. `isBare()` identifies a bare handle. Each HTTP context maps directly to one repository handle.

```java
import com.sun.net.httpserver.HttpServer;
import dev.hoori.regit.GitHttpHandler;
import dev.hoori.regit.Repository;
import java.net.InetSocketAddress;
import java.nio.file.Path;

var central = Repository.initBare(Path.of("repos/team.git"), "main");
var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 8080), 0);
server.createContext("/team.git", central.httpHandler(GitHttpHandler.Access.READ_WRITE));
server.start();
```

From an existing checkout with a commit on `main`, populate the server and clone it with native Git:

```sh
git push http://127.0.0.1:8080/team.git main
git clone http://127.0.0.1:8080/team.git team-copy
```

The handler serves smart HTTP v0 ref advertisements, upload-pack for clone/fetch and receive-pack for push. A clone discovers the default branch from HEAD. Select `READ_ONLY` for a fetch-only context. `READ_WRITE` grants everyone admitted to that context permission to push. Applications exposing the service to other machines supply authentication and TLS via the JDK HTTP context/server or a reverse proxy. The application owns the executor, server lifetime and repository backups.

Push accepts one branch creation or fast-forward per request. Received objects are unpacked in a temporary database. The handler checks the expected old tip, linked-worktree ownership and the new commit graph before publishing the ref. A configured repository lifecycle receives a PUSH event for the destination branch. The server currently hosts SHA-1 branch refs. Tags, remote branch deletion, multi-ref pushes, shallow clones and SSH serving are outside its scope. Receive requests allow up to 256 MiB of decoded HTTP body, 100,000 pack records and 1 GiB of reconstructed object data per push.

## Extension points

`withLifecycle(hook)` and `withContentMerge(strategy)` return configured handles. New linked worktrees inherit these settings. A lifecycle event includes the operation, repository location and target. A policy can veto in `before` by throwing `IOException`. The `after` callback runs after successful completion and lock release. An exception from that callback reaches the caller after the operation has taken effect. Internal fetch and merge steps of a pull produce a single pull event.

A `ContentMerge` strategy receives the path and the base, current and incoming bytes for concurrent content edits. An application can, for example, merge a structured manifest by key and defer other files to `ContentMerge.text()`. It can also raise `MergeConflict`. The same policy applies during merge, pull and replay.

Internally, the repository facade coordinates object storage, tree/index codecs, graph traversal, worktree materialization and transport. Immutable object IDs allow directory-level pruning during transfer. Ordinary loose-file staging, checkout and filesystem transfer stream blob data. HTTP packs are spooled to disk, with individual objects and their deltas processed in memory. Packed-object lookup uses v2 index fan-out and binary search.

## Compatibility envelope

- Validated on Linux with case-sensitive paths, regular files, executable mode, UTF-8 names, repository format 0, SHA-1, index v2/v3, loose and packed refs, and pack v2/v3 with OFS and REF deltas. Pack records and reconstructed delta results have a 256 MiB input limit. Staging and committing also work on a detached HEAD.
- Staging takes literal file bytes. Attributes, clean/smudge filters, autocrlf, symlinks, submodules, sparse checkouts, partial/shallow clones and alternate object databases are outside the supported workflow. Use ordinary full repositories with trusted local metadata. Regit reads selected Git configuration and preserves internal tabs in config values as Git 2.53 does. Native hook scripts do not run.
- Merge uses a single merge base and path-based three-way comparison. Merge rename detection, recursive merge-base synthesis and merge-preserving rebase are outside this release.
- Named remotes support filesystem paths, smart HTTP(S) and SSH, with remote-tracking refs, upstream configuration, pruning and explicit force or force-with-lease options. Local ref updates and index writes use Git-style lock files and atomic file replacement. Concurrent operations that need the same lock can fail and be retried.
- Existing reflogs receive new entries. By default Regit creates HEAD and branch logs in working repositories. Set `core.logAllRefUpdates` to change this default, including in bare repositories. Stashes maintain their own log. Reflog expiration and tag logs are outside this version.
- Checkout checks the staged snapshot and the affected working files before replacing them. It attempts rollback on I/O failure. Publication across the index, working files and refs is a multi-file operation. Applications should reopen and inspect the repository following process termination, power loss or an ambiguous network response.

## Clean-room basis

The implementation was written from public Git format and protocol documentation. Native Git serves as a black-box interoperability oracle in the tests. The core contains no Git or JGit dependency and launches no processes. The optional OpenSSH adapter launches the local SSH client and requests the Git service on the remote host.

References include the [repository layout](https://git-scm.com/docs/gitrepository-layout), [loose object format](https://git-scm.com/docs/gitformat-loose), [index format](https://git-scm.com/docs/gitformat-index), [pack format](https://git-scm.com/docs/gitformat-pack), [pack protocol](https://git-scm.com/docs/gitprotocol-pack) and [HTTP protocol](https://git-scm.com/docs/gitprotocol-http).

Created in [T3 Code](https://t3.codes).

## License

[MIT](LICENSE) © Patrick Trautmann
