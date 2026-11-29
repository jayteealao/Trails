# Developing on Windows

## Who this is for

You build or run Trails on a Windows machine: the Android app in `android/`,
the Warg workers and Cloud Functions in `warg/`, or both. This page covers what
differs on Windows. The stack READMEs ([`android/README.md`](../../android/README.md),
[`warg/README.md`](../../warg/README.md)) cover everything else.

You need: Git for Windows (it ships Git Bash), PowerShell 7, JDK 21, the Android
SDK, [fnm](https://github.com/Schniz/fnm) for Node, and `fd` and `rg` on the
`PATH`.

## Pick the shell

Use **Git Bash** for the repo's shell scripts and for any command copied from a
README:

- `pnpm run deploy` in `warg/` runs `bash scripts/deploy.sh`, and the deploy
  harness is `scripts/deploy-harness/run.sh`. Both need a POSIX shell.
- The READMEs use POSIX syntax: `/dev/null`, forward slashes, `export NAME=value`
  and inline variables such as `FIREBASE_WEB_API_KEY=<key> node ...`.

Use **PowerShell 7** for Windows tools. Two names resolve to something else
there:

- `bash` is WSL's `C:\Windows\System32\bash.exe`, not Git Bash. Run the deploy
  from a Git Bash window, not from PowerShell.
- `find` is Windows `find.exe`, a text filter, not the Unix `find`.

When you run a README command in PowerShell, translate its syntax:

| Git Bash | PowerShell |
| --- | --- |
| `export NAME=value` | `$env:NAME = "value"` |
| `NAME=value node script.js` | `$env:NAME = "value"; node script.js` (there is no inline prefix) |
| `> /dev/null` | `> $null` |
| `./gradlew` | `.\gradlew.bat` |

## Build Android

From `android/`:

```sh
# Git Bash
./gradlew assembleDebug
```

```powershell
# PowerShell
.\gradlew.bat assembleDebug
```

Use JDK 21. The repo's `.gitattributes` keeps `gradlew.bat` with CRLF line
endings and every other text file, `gradlew` included, with LF. Do not convert
their line endings: `gradlew.bat` is a Windows batch file, and `gradlew` also
runs on the Linux CI runners and on Linux and macOS machines, which need LF.

## Run Warg with pnpm and cf

1. Set up fnm in your shell profile once, so it switches Node when you enter
   `warg/`:

   ```sh
   # Git Bash (~/.bashrc)
   eval "$(fnm env --use-on-cd --shell bash)"
   ```

   ```powershell
   # PowerShell ($PROFILE)
   fnm env --use-on-cd --shell powershell | Out-String | Invoke-Expression
   ```

2. In `warg/`, install the Node version of `.nvmrc` (24.22.2) and use it. The
   workspace and `cf` need Node `^22.23.0 || >=24.22.0`; an older Node fails.

   ```sh
   cd warg
   fnm install
   fnm use
   ```

3. Install the workspace. pnpm 10.28 comes from `packageManager` in
   `warg/package.json`:

   ```sh
   pnpm install
   ```

   `pnpm-workspace.yaml` already allows the build scripts of `esbuild` and
   `workerd`. If pnpm warns that it ignored a build script, run
   `pnpm approve-builds` and allow it.

4. `cf` and `firebase-tools` are workspace devDependencies. Run them through
   pnpm, with no global install:

   ```sh
   pnpm exec cf --version
   pnpm exec firebase --version
   ```

5. Start a worker:

   ```sh
   pnpm --filter @warg/gateway dev
   ```

   A worker with a Browser Rendering or Workers AI binding (for example the
   renderer or singlefile worker) always reaches Cloudflare for that binding.
   With no Cloudflare token set, start it from the worker folder with
   `pnpm exec cf dev --local`.

## Search with fd and rg

Use `fd <name> <dir>` for file names and `rg <pattern> <dir>` for contents,
instead of `find` and `grep`:

```sh
fd wrangler.jsonc warg/workers
rg -n "POST /begin" warg/workers/gateway/src
```

- Search from the narrowest folder you know. Never search from a drive root or
  from `/`: in Git Bash, `find /` walks `/proc`, `/dev` and every drive mount
  and does not finish.
- Both skip hidden and gitignored files. Add `-H -I` (fd) or
  `--hidden --no-ignore` (rg) to include them.

## Run the Android emulator

1. Before you boot an emulator, look for one that is already running and idle
   (`adb devices`), and reuse it.

2. List the virtual devices:

   ```sh
   android emulator list
   ```

3. Start the emulator binary of the SDK with software rendering.
   `android emulator start` has no GPU option, so call the binary directly:

   ```sh
   # Git Bash
   "$LOCALAPPDATA/Android/Sdk/emulator/emulator" -avd <name> -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot-load
   ```

   ```powershell
   # PowerShell
   & "$env:LOCALAPPDATA\Android\Sdk\emulator\emulator.exe" -avd <name> -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -no-snapshot-load
   ```

   Always pass `-gpu swiftshader_indirect`. Never use `-gpu host` or
   `-gpu auto` on this machine: the NVIDIA GPU driver has been crashing, and
   `auto` may pick the host GPU.

4. Find its serial with `adb devices`, then install and run the app with
   `android install` and `android run`.

5. When you are done, stop it, and check that no emulator process is left:

   ```sh
   android emulator stop <serial>
   ```

   ```powershell
   Get-Process qemu-system* -ErrorAction SilentlyContinue
   ```
