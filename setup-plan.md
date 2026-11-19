# Plan: Make `Setup.java` work on Windows and Linux (and keep macOS working)

## Overview

**Goal:** `jbang Setup.java` must produce the same end state on macOS, Windows and Linux, with Podman as the container runtime:

- Local Root CA and `localhost.p12` generated and copied into place.
- Root CA trusted by the OS and by Node.js (Bob) via a persistent `NODE_EXTRA_CA_CERTS`.
- Keycloak running in Podman and configured by `SetupLocalKeycloak.java`.
- `src/main/liberty/config/server.env` written.
- `jbang VerifyMcp.java` passes against a running Liberty.

**Approach:** Replace the macOS-only code in `Setup.java` with a small `Platform` abstraction instead of scattering `if (IS_WINDOWS)` / `if (mac)` branches through the helpers.

- `Platform` is an interface with three implementations: `MacOs`, `Windows`, `Linux`. One implementation is chosen once in `main` from `os.name`.
- The shared flow (certificate generation with `keytool`, copying keystores, starting Keycloak, calling `SetupLocalKeycloak.java`) stays in `Setup.java` and contains no OS checks.
- `SetupLocalKeycloak.java` needs no changes: it is pure Java HTTP with a trust-all `SSLContext`, so it is OS-independent.

**Decisions (agreed with the user):**
- Container runtime: **Podman** on all OSes (same as the reference in the OpenLiberty issue).
- Windows: require an **elevated terminal** and fail fast with a clear message if not elevated.
- Linux: target the **Debian/Ubuntu** and **Fedora/RHEL** families, use **`sudo`** for the trust-store step, and persist `NODE_EXTRA_CA_CERTS` in **`~/.config/environment.d/`** plus **`~/.profile`**.
- Testing uses `VerifyMcp.java` plus manual trust checks (see sub-task 5).

**Non-goals:**
- `get-token.sh` (bash-only helper, not part of setup).
- Other Linux families (Arch, SUSE, Alpine). They get a clear "unsupported distribution" message.
- Docker Desktop support.
- Console encoding of the `—` characters printed by `Setup.java`.

## Design: the `Platform` abstraction

Responsibilities, each with a single purpose:

| Method | Purpose |
|--------|---------|
| `preflight()` | Check prerequisites and fail fast |
| `isRootCaTrusted(ca)` | Is the Root CA already trusted? |
| `trustRootCa(ca)` | Add the Root CA to the OS trust store |
| `untrustRootCa(cn)` | Remove an old Root CA (`--clean`) |
| `persistNodeExtraCaCerts(ca)` | Persistently set `NODE_EXTRA_CA_CERTS` |
| `findCommand(name)` | Replaces `which` / `where` |
| `launch(cmd)` | Wraps shim-prone commands (`cmd /c` on Windows) |
| `nextSteps()` | OS-specific closing message |

Per-OS behaviour:

- **macOS** (current behaviour moved unchanged):
  - `preflight`: nothing extra.
  - Trust: `security` and `sudo`, System keychain.
  - Node variable: `launchctl setenv`.
  - `findCommand`: `which`.
- **Windows:**
  - `preflight`: elevation check (`net session`).
  - Trust: PowerShell `Import-Certificate -FilePath <ca.crt> -CertStoreLocation Cert:\LocalMachine\Root`; removal with `Get-ChildItem Cert:\LocalMachine\Root | Where-Object { $_.Subject -eq 'CN=...' } | Remove-Item`. `powershell.exe` is launched directly, never through `cmd /c`.
  - Node variable: `setx` (user level, persistent).
  - `findCommand`: `where`.
  - `launch`: wraps `jbang`, `podman`, `podman-compose` and `docker` in `cmd /c`. No `.bat` files are needed: `Setup.java` is a jbang script and the wrapping is handled in `Windows.launch()`.
- **Linux:**
  - `preflight`: confirm `sudo` is available.
  - Trust: copy the CA into the distro-specific anchor directory and refresh the store.
  - Node variable: managed block in `~/.config/environment.d/` and `~/.profile`.
  - `findCommand`: `which` / `command -v`.

**Where it lives:** I recommend a sibling file `Platform.java` pulled in with JBang's `//SOURCES` directive, because `Setup.java` is already about 390 lines and the OS code would roughly double it. Fallback if `//SOURCES` misbehaves: nested static classes inside `Setup.java`. Confirm `//SOURCES` works with `jbang Setup.java` before relying on it.

## Background: how the issue handled Windows

Source: https://github.com/OpenLiberty/open-liberty/issues/35062 (comments by IssacAX123 and Azquelt, manual Windows test reported as successful).

- The browser must trust the Liberty and Keycloak certs. The issue imports them into `Cert:\LocalMachine\Root` as Administrator.
- Node.js ignores the Windows certificate store. `NODE_EXTRA_CA_CERTS` must be set as a persistent user environment variable, and Bob must be fully restarted afterwards.
- Liberty trusts Keycloak through its own keystore, not the OS store. In this repo that is handled on every OS because `localhost.p12` contains the root CA. No per-OS change is needed.
- The issue used Podman from PowerShell.

## What breaks today (evidence from `Setup.java`)

1. `isCertInKeychain` runs the macOS-only `security` command with no OS guard, so step 5 throws on **Windows and Linux**.
2. `importCertIntoTrustStore` uses `sudo security add-trusted-cert` (macOS-only).
3. `configureNodeExtraCaCerts` returns early on non-Mac systems, so Windows and Linux never get the variable.
4. `commandExists` runs `which`, which does not exist on Windows. Step 6 would report "No compose command found".
5. `runJBang` and the compose and podman launches use `ProcessBuilder` directly. `.cmd` and `.bat` shims need `cmd.exe /c` on Windows.
6. `removeCertFromKeychain` does nothing on Windows and Linux, so re-runs leave stale roots.
7. The final instructions mention `Cmd+Q` and `./mvnw liberty:dev`.

## Research confidence

- **Confirmed by research:** `.cmd` / `.bat` files must be launched through `cmd.exe /c`.
- **Confirmed by the user's source** (documents per-OS trust commands for `localhost.crt`):
  - Windows: `Import-Certificate -FilePath .\localhost.crt -CertStoreLocation Cert:\LocalMachine\Root`. Our code uses the same cmdlet and store, with `ca.crt` (the root CA that signs the `localhost` cert) as the file.
  - Linux (Debian/Ubuntu): copy to `/usr/local/share/ca-certificates/` with a `.crt` extension, then `update-ca-certificates`. Matches `Platform.Linux`.
  - Linux (Fedora/RHEL): copy to `/etc/pki/ca-trust/source/anchors/`, then `update-ca-trust`. Matches `Platform.Linux`.
  - macOS: `sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain`. Matches `Platform.MacOs` (which adds `-p ssl -p basic`).
- **Not confirmed.** These come from prior knowledge and must be proven on real machines:
  - Windows: the `Remove-Item` removal syntax (`Get-ChildItem Cert:\LocalMachine\Root | Where-Object { $_.Subject -eq 'CN=...' } | Remove-Item`), the PowerShell exit code when `Import-Certificate` fails (the script sets `$ErrorActionPreference = 'Stop'` so it should be non-zero), `setx` behaviour, whether `jbang` is a `.cmd` shim or an `.exe`, and how Podman on Windows handles the `:Z,U` volume options.
  - Linux (both): `~/.config/environment.d/*.conf` (`KEY=value` lines) is read by the systemd user session at login, and `~/.profile` is read by login shells.
  - Linux GUI browsers may use their own NSS store instead of the system store (Firefox does). This affects the OAuth browser step, not the setup script itself.

---

## Sub-tasks

Each sub-task is independent and reviewable on its own. Do them in order.

### 1. Introduce `Platform` and move the macOS behaviour onto it

- **Intent:** Create the abstraction and prove it by moving the existing macOS code behind it with **no behaviour change**.
- **Expected Outcomes:**
  - `Platform` interface and `MacOs` implementation exist.
  - `main` picks the implementation once from `os.name` and calls the interface methods instead of the macOS-only helpers.
  - `isCertInKeychain`, `removeCertFromKeychain`, `importCertIntoTrustStore` and `configureNodeExtraCaCerts` no longer live in `Setup.java`.
  - On macOS, `jbang Setup.java` behaves exactly as before.
  - Unsupported OS names fail with a clear message.
- **Todo List:**
  - [x] Decide where `Platform` lives (`//SOURCES` sibling file preferred) and confirm `jbang Setup.java` picks it up. Done: `Platform.java` sits next to `Setup.java`, and `//SOURCES Platform.java` works (`jbang build Setup.java` succeeds).
  - [x] Define the interface (see "Design").
  - [x] Move the macOS helpers into `MacOs` unchanged.
  - [x] Replace the step 5 branching and the `--clean` calls in `main` with the interface calls.
  - [x] Compile-check on macOS and compare console output and end state with the previous version. Compile-check and read-only runtime checks of `MacOs` passed (detection, `findCommand`, `launch`, `isRootCaTrusted`, `nextSteps`). A full `jbang Setup.java` run on macOS was not done, because it recreates the Keycloak container and re-imports certificates (needs sudo).
- **Relevant Context:** `Setup.java` constants (`OS_NAME`, `WORK_DIR`), `main` steps 5 and `--clean`, and helpers `isCertInKeychain`, `removeCertFromKeychain`, `importCertIntoTrustStore`, `configureNodeExtraCaCerts`, `getCertFingerprint`.
- **Notes for the next sub-task:**
  - `Platform.java` now holds the `Platform` interface, `Platform.detect()` (non-macOS exits with "Unsupported operating system"), the shared `Platform.run(cmd, failFast)` helper and the nested `MacOs` class.
  - `Setup.runCommand` now calls `Platform.run(PLATFORM.launch(cmd), failFast)`, so every command passes through `launch`. `Setup.commandExists` calls `PLATFORM.findCommand`. Windows only needs to implement those two plus the trust, variable and `nextSteps` methods.
  - `Setup.java` no longer has `OS_NAME`, `WORK_DIR` or any macOS-only helper. The "already trusted" message is now OS-neutral ("Root CA already in OS trust store — skipping").
  - Add `Windows` and `Linux` as nested classes in `Platform.java` and extend `detect()`.
- **Status:** [x] done

### 2. Windows implementation

- **Intent:** Make setup work on Windows with Podman from an elevated terminal.
- **Expected Outcomes:**
  - Without elevation, setup prints a clear message ("Run this from an Administrator terminal") and exits non-zero **before** step 1 changes anything.
  - The Root CA is added to the machine `Root` store with PowerShell `Import-Certificate -FilePath <abs ca.crt> -CertStoreLocation Cert:\LocalMachine\Root` (re-importing an existing cert is harmless, so no pre-check is needed). `--clean` removes the old CA with `Get-ChildItem Cert:\LocalMachine\Root | Where-Object { $_.Subject -eq 'CN=Local Open Liberty MCP Root CA' } | Remove-Item`, does nothing if no certificate matches, and never aborts setup.
  - `NODE_EXTRA_CA_CERTS` is set as a **persistent user-level variable** (survives reboots) via `setx`, pointing to the absolute path of `ca.crt`. **`launchctl` is never run on Windows.**
  - The output states that the variable only reaches processes started **after** it was set. The current terminal and an already running Bob do not see it, and Bob must be fully quit and relaunched.
  - `findCommand` uses `where`. `jbang` and the compose / podman / docker commands run through `cmd /c`. `keytool`, `powershell` and `setx` are launched directly, because they are real executables and wrapping them would break argument quoting such as `-dname CN=Local Open Liberty MCP Root CA`. No `.bat` files are needed: cmd wrapping is handled in `Windows.launch()`.
  - The closing message says to quit and relaunch Bob and to run `mvnw.cmd liberty:dev`.
- **Todo List:**
  - [x] Implement `Windows` (preflight, trust, untrust, persist variable, find command, launch, next steps). Done as a nested class in `Platform.java`; `detect()` returns it for `os.name` containing "windows".
  - [x] Route `runJBang`, `startKeycloak` and `tailKeycloakLogs` through `launch` and `findCommand`. No `Setup.java` change was needed: all three already go through `runCommand` (which calls `PLATFORM.launch`) and `commandExists` (which calls `PLATFORM.findCommand`).
  - [x] Keep the compose candidate order (`podman-compose`, `podman compose`, `docker compose`, `docker-compose`). Unchanged.
  - [x] Print the value that `setx` set.
- **Relevant Context:** `Setup.java` `commandExists`, `runCommand`, `runJBang`, `startKeycloak`, `tailKeycloakLogs`. `mvnw.cmd` already exists in the repo root. Reference: issue HTTPS Steps 5 and 7.
- **Implementation notes / assumptions (all unverified on a real Windows host):**
  - `preflight` runs `net session` and treats a non-zero exit as "not elevated".
  - `isRootCaTrusted` always returns `false`, so `Import-Certificate` runs on every setup (re-import of an existing cert is harmless).
  - `trustRootCa` runs `powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -Command "$ErrorActionPreference = 'Stop'; Import-Certificate -FilePath '<abs ca.crt>' -CertStoreLocation Cert:\LocalMachine\Root"` with fail-fast. The path is single-quoted with embedded single quotes doubled. `powershell.exe` is taken from `%SYSTEMROOT%\System32\WindowsPowerShell\v1.0` if it exists, else plain `powershell`; it is not wrapped in `cmd /c`.
  - `untrustRootCa` acts only for "Local Open Liberty MCP Root CA" (the "localhost" call is a no-op, mirroring Linux). It runs a PowerShell script that removes certificates in `Cert:\LocalMachine\Root` whose Subject is exactly `CN=Local Open Liberty MCP Root CA`, prints the match count, and ignores any failure. Nothing matching is a no-op.
  - `persistNodeExtraCaCerts` runs `setx NODE_EXTRA_CA_CERTS <abs path>` (user scope). Assumption: no manual quoting is needed because `ProcessBuilder` quotes arguments with spaces.
  - `launch` wraps `jbang`, `podman`, `podman-compose`, `docker`, `docker-compose` in `cmd /c` (first element, case-insensitive, `.exe`/`.cmd`/`.bat` suffix ignored). Everything else, including `keytool`, `powershell` and `setx`, is launched directly. `Setup.java` passes the keytool path as `java.home\bin\keytool` without `.exe`; `CreateProcess` appends `.exe` itself, but confirm on Windows.
  - Verified on macOS only: `jbang build Setup.java` succeeds with no warnings, and a throwaway check (deleted) of the PowerShell command strings (quoting of a path with spaces and a single quote, exact-subject filter, flags), that `launch()` leaves `powershell` unwrapped and still wraps `jbang`, and that `untrustRootCa("localhost")` is a no-op.
- **Status:** [x] done

### 3. Linux implementation (Debian/Ubuntu and Fedora/RHEL)

- **Intent:** Make setup work on Linux, with `sudo` for the trust-store step.
- **Expected Outcomes:**
  - The distro family is detected from `/etc/os-release` (`ID` and `ID_LIKE`). Debian/Ubuntu and Fedora/RHEL are supported. Anything else stops with a clear "unsupported distribution, trust ca.crt manually" message.
  - `preflight` confirms `sudo` is available before anything changes.
  - Trust (Debian family): copy the CA into `/usr/local/share/ca-certificates/` with a `.crt` extension and run `update-ca-certificates`.
  - Trust (Fedora/RHEL family): copy the CA into `/etc/pki/ca-trust/source/anchors/` and run `update-ca-trust`.
  - `--clean` removes that file and refreshes the store.
  - Re-runs are idempotent: copying the same file twice leaves one trusted copy.
  - `NODE_EXTRA_CA_CERTS=<absolute path to ca.crt>` is persisted in `~/.config/environment.d/` (for the systemd user session and GUI apps such as Bob) **and** `~/.profile` (login shells). Both writes are idempotent: re-running updates the entry instead of appending duplicates.
  - The closing message says Bob must be relaunched from a **new login session** (log out and in) for the variable to apply, and that Firefox uses its own certificate store.
- **Todo List:**
  - [x] Implement `Linux` (distro detection, preflight, trust, untrust, persist variable, find command, next steps). Done as a nested class in `Platform.java`; `detect()` returns it for `os.name` containing "linux".
  - [x] Make the `environment.d` and `~/.profile` writes idempotent (replace a marked entry, do not append). Checked against a temp directory on macOS.
  - [ ] Verify the Debian/Ubuntu and Fedora/RHEL commands on real hosts or VMs. The commands match the user's documented source (see "Research confidence"), but they have not been run here. Left open on purpose: it is covered by sub-task 5.
- **Relevant Context:** `Setup.java` step 5. Podman volume options `:Z,U` in `docker-compose.yml` line 16 are valid on Linux.
- **Notes from sub-task 2:**
  - Add `Linux` as another nested class in `Platform.java` and extend `detect()` with an `os.contains("linux")` branch before the "Unsupported" fallthrough.
  - `Platform.run(cmd, failFast)` and `launch` are shared; Linux `launch` can return `cmd` unchanged. `findCommand` can reuse the `which` approach from `MacOs`.
  - `Setup.java` already calls `preflight()` first in `main`, before any file changes, so the `sudo` check fits there.
  - Use `Platform.Linux` (the concrete class type) in any throwaway check script, because the interface methods declare `throws Exception`.
- **Implementation notes / assumptions (all unverified on a real Linux host):**
  - Distro family: `/etc/os-release` (fallback `/usr/lib/os-release`), tokens of `ID` and `ID_LIKE` with quotes stripped. `debian`/`ubuntu` select the Debian family; `fedora`/`rhel`/`centos`/`rocky`/`almalinux` select the RHEL family. Anything else exits with "Unsupported Linux distribution ... Trust ca.crt manually" from `preflight`, before anything changes. `preflight` also exits if `sudo` is not on the PATH.
  - Trust anchor file name: `local-open-liberty-mcp-root-ca.crt` in `/usr/local/share/ca-certificates` (Debian, refresh `sudo update-ca-certificates`) or `/etc/pki/ca-trust/source/anchors` (RHEL, refresh `sudo update-ca-trust`). Copy uses `sudo cp`, with fail-fast on error.
  - `isRootCaTrusted` is a read-only check that the anchor file exists with the same bytes as `ca.crt`. It does not prove the store was refreshed.
  - `untrustRootCa` acts only for "Local Open Liberty MCP Root CA" (the "localhost" call is a no-op): `sudo rm -f <anchor>` then `sudo update-ca-certificates --fresh` (Debian) or `sudo update-ca-trust` (RHEL). Failures are ignored.
  - `persistNodeExtraCaCerts` writes `~/.config/environment.d/60-open-liberty-mcp.conf` (`NODE_EXTRA_CA_CERTS=<path>`, overwritten each run) and a marked block in `~/.profile` (`export NODE_EXTRA_CA_CERTS='<path>'`, replaced in place, never appended twice). The path is written unquoted in the `environment.d` file, so a path with special characters is untested there.
  - `findCommand` runs `sh -c 'command -v "$1"'`; `launch` returns the command unchanged.
  - Verified on macOS only: `jbang build Setup.java` succeeds with no warnings, and a throwaway script (deleted) passed checks of `os-release` parsing (Ubuntu, Debian, Linux Mint, Fedora, Rocky, Arch, empty), `environment.d` overwrite, and `~/.profile` create / idempotent / replace in place / preserve surrounding text / missing trailing newline (all in a temp directory, real `~` untouched), plus `findCommand`, `launch` and `nextSteps`.
  - Not verified: all `sudo cp`, `update-ca-certificates`, `update-ca-trust` and `rm` calls, whether the systemd user session picks up the `environment.d` file, and the Debian `--fresh` behaviour on clean-up.
- **Notes for sub-task 4:**
  - `Setup.java` header already mentions Linux and the step 5 comment says "macOS / Linux / Windows"; only the class Javadoc wording needs a check.
  - `Platform.java` has no dead code. In `Linux`, the section comment "Helpers (package-private ...)" also covers two `private` methods; tidy if desired.
  - `Setup.java` has no OS checks left outside `Platform.detect()`.
- **Status:** [x] done

### 4. Remove the old macOS-only code and OS-specific text from `Setup.java`

- **Intent:** Leave `Setup.java` with a single shared flow.
- **Expected Outcomes:**
  - No `OS_NAME` checks remain in `Setup.java` outside platform selection.
  - The header description and the step 5 comments in `Setup.java` match the real behaviour.
  - The closing message comes from `Platform.nextSteps()` on every OS.
- **Todo List:**
  - [x] Delete dead helpers after sub-tasks 1–3 are verified. Checked: no OS checks remain in `Setup.java` (grep for `os.name`, `OS_NAME`, mac, darwin, windows, linux, launchctl, `security `, sudo found only the header text), and no unused imports or variables exist in `Setup.java` or `Platform.java`. Nothing needed deleting. The stale reference to `docs/DOCUMENTATION.md` (the file does not exist) was removed from the "No compose command found" message.
  - [x] Update the `//DESCRIPTION` lines and the class comment. Both now list macOS, Windows (elevated terminal, Podman) and Linux (Debian/Ubuntu, Fedora/RHEL; sudo), point to `Platform.java`, and step 5 reads "Import Root CA into the OS trust store and persist NODE_EXTRA_CA_CERTS". The misleading "Helpers (package-private ...)" comment in `Platform.Linux` was reworded.
  - [x] Update the "Commands" section in `AGENTS.md` only if the commands change (they did not). Added one line under "Architecture" saying OS-specific logic lives in `Platform.java` and `Setup.java` must stay free of OS checks.
- **Relevant Context:** `Setup.java` header, class Javadoc and closing `System.out.println` block.
- **Status:** [x] done

### 5. Verification with `VerifyMcp.java` on each OS

- **Intent:** Prove the end-to-end flow works on real machines. No automated tests exist in this repo, and `VerifyMcp.java` is the agreed test.
- **Expected Outcomes:**
  - On each OS, `jbang Setup.java` runs through steps 1–7 and ends by tailing the Keycloak logs.
  - With Liberty started in a second terminal (`./mvnw liberty:dev` on macOS and Linux, `mvnw.cmd liberty:dev` on Windows), `jbang VerifyMcp.java` prints "All verification checks PASSED". It checks Keycloak authentication for `testadmin` and `testuser`, `createTask`, `listTasks` isolation, `updateTask` ACLs and `deleteTask` role enforcement.
  - The manual trust checks below pass as well, because `VerifyMcp.java` uses a trust-all `SSLContext` and does **not** test OS trust or Node trust.
- **Todo List:**
  - [x] **macOS:** compile-check, confirm unchanged output and end state, then run `VerifyMcp.java`. Done with `jbang Setup.java --no-clean` (steps 1–7 completed, Keycloak recreated and configured), `./mvnw liberty:dev`, and `jbang VerifyMcp.java` ("All verification checks PASSED"). Not exercised on macOS: the `sudo` paths (clean-mode `untrustRootCa` and `trustRootCa`), because `sudo` needs a password in this environment. The Root CA was already trusted, so the skip path ran.
  - [ ] **Windows (elevated terminal):** run `jbang Setup.java`.
    - Check the OS trust: `Get-ChildItem Cert:\LocalMachine\Root | Where-Object { $_.Subject -eq 'CN=Local Open Liberty MCP Root CA' }` shows one certificate (`certutil -store Root "Local Open Liberty MCP Root CA"` also works as a manual check).
    - Check the variable in a **new** terminal: `echo %NODE_EXTRA_CA_CERTS%` shows the path to `ca.crt`.
    - Start Liberty and run `jbang VerifyMcp.java`.
  - [ ] **Linux (Debian/Ubuntu and Fedora/RHEL):** run `jbang Setup.java`.
    - Check the OS trust: for example `openssl verify -CAfile ca.crt localhost.crt`-style checks against the system bundle, or `curl https://localhost:8443` without `-k`.
    - Check the variable in a **new login session**: `echo $NODE_EXTRA_CA_CERTS` shows the path to `ca.crt`.
    - Start Liberty and run `jbang VerifyMcp.java`.
  - [ ] On each OS, run `Setup.java` a second time (default clean mode) to confirm re-runs work and do not duplicate roots or environment entries.
  - [ ] Capture the full output of any failure and fix it. The unconfirmed items under "Research confidence" are the most likely sources.
- **Relevant Context:** `VerifyMcp.java` reads `OAUTH_CLIENT_SECRET` from `src/main/liberty/config/server.env`, uses Keycloak `https://localhost:8443` and MCP `https://localhost:9443/mcp`. It prints emoji and check marks that may look garbled in a legacy Windows console. That is cosmetic.
- **Status:** [ ] pending

### 6. Conditional: Podman volume options on Windows

- **Intent:** Only if the Windows test shows the Keycloak container cannot read the keystore, adjust the volume options.
- **Expected Outcomes:** Keycloak starts on Windows with the mounted `localhost.p12`, and macOS and Linux still work.
- **Todo List:**
  - [ ] Trigger: Keycloak fails to start or cannot read `/custom-keys/localhost.p12` on Windows.
  - [ ] Review the `:Z,U` options in `docker-compose.yml` for the Podman machine on Windows and change them only if they are the cause.
- **Relevant Context:** `docker-compose.yml` line 16 (`./src/main/keycloak:/custom-keys:Z,U`).
- **Status:** [ ] pending (do only if triggered)

---

## Open risks

- All Windows and Linux command syntax is unconfirmed until tested on real machines.
- The `//SOURCES` approach for `Platform.java` is unverified with this project's `jbang Setup.java` launch path.
- Linux persistence of `NODE_EXTRA_CA_CERTS` depends on the session type. `environment.d` needs a systemd user session and a fresh login, and `~/.profile` only affects login shells.
- Linux browsers (Firefox, and Chromium-based browsers using NSS) may not follow the system trust store, which can affect the OAuth browser step.
- Windows reporting `localhost` as `::1` first, while the container ports are bound to `127.0.0.1`, could affect connections. Not expected to matter, but check it if connections fail.
