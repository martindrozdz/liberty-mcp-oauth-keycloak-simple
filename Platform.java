import java.io.IOException;
import java.io.OutputStream;
import java.lang.ProcessBuilder.Redirect;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OS-specific behaviour for Setup.java. One implementation is chosen once via {@link #detect()};
 * the shared setup flow in Setup.java contains no OS checks.
 */
public interface Platform {

    /** Checks prerequisites for the later steps and exits with a clear message if they are not met. */
    void preflight() throws Exception;

    /** True if the Root CA certificate is already trusted by the OS. */
    boolean isRootCaTrusted(Path ca) throws Exception;

    /** Adds the Root CA certificate to the OS trust store. */
    void trustRootCa(Path ca) throws Exception;

    /** Removes a previously trusted Root CA (matched by common name). Must not fail if absent. */
    void untrustRootCa(String commonName);

    /** Persistently sets NODE_EXTRA_CA_CERTS so Node.js apps (Bob) trust the Root CA. */
    void persistNodeExtraCaCerts(Path ca) throws Exception;

    /** True if the command is available on the PATH. */
    boolean findCommand(String name);

    /** Returns the command line to actually execute (e.g. wrapped for shell shims). */
    List<String> launch(List<String> cmd);

    /** Lines printed after "Setup complete!". */
    List<String> nextSteps();

    // ── Selection ─────────────────────────────────────────────────────────────

    static Platform detect() {
        String os = System.getProperty("os.name").toLowerCase();
        if (os.contains("mac") || os.contains("darwin")) return new MacOs();
        if (os.contains("windows")) return new Windows();
        if (os.contains("linux")) return new Linux();
        System.err.println("Unsupported operating system for Setup.java: " + System.getProperty("os.name"));
        System.exit(1);
        return null;
    }

    // ── Shared helper ─────────────────────────────────────────────────────────

    /**
     * Runs a command in the project root, streaming output to stdout/stderr.
     * If failFast is true, exits immediately on non-zero exit code.
     */
    static int run(List<String> cmd, boolean failFast) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(cmd)
                .directory(Path.of(".").toFile())
                .redirectOutput(Redirect.INHERIT)
                .redirectError(Redirect.INHERIT);
        int exit = pb.start().waitFor();
        if (failFast && exit != 0) {
            System.err.println("Command failed (exit " + exit + "): " + String.join(" ", cmd));
            System.exit(exit);
        }
        return exit;
    }

    // ── macOS ─────────────────────────────────────────────────────────────────

    final class MacOs implements Platform {

        private static final String SYSTEM_KEYCHAIN = "/Library/Keychains/System.keychain";

        @Override
        public void preflight() {
            // sudo prompts when needed; nothing to check up front.
        }

        /** True if the certificate's SHA-1 fingerprint is already present in the System keychain. */
        @Override
        public boolean isRootCaTrusted(Path ca) throws Exception {
            String fingerprint = getCertFingerprint(ca);
            Process findProc = new ProcessBuilder(
                    "security", "find-certificate", "-a", "-Z", SYSTEM_KEYCHAIN)
                    .redirectErrorStream(true).start();
            String keychainOutput = new String(findProc.getInputStream().readAllBytes());
            findProc.waitFor();
            String normFingerprint = fingerprint.replace(":", "").replace(" ", "").toUpperCase();
            return keychainOutput.toUpperCase().replaceAll("[:\\s]", "").contains(normFingerprint);
        }

        /** Imports the Root CA into the macOS System keychain with root trust. */
        @Override
        public void trustRootCa(Path ca) throws Exception {
            System.out.println("      Adding Root CA to System keychain (sudo required)...");
            run(List.of(
                    "sudo", "security", "add-trusted-cert",
                    "-d", "-r", "trustRoot", "-p", "ssl", "-p", "basic",
                    "-k", SYSTEM_KEYCHAIN,
                    ca.toString()), true);
            System.out.println("      Root CA imported. Restart Bob/browsers after setup completes.");
        }

        /** Deletes existing certificates matching commonName from the macOS System keychain. */
        @Override
        public void untrustRootCa(String commonName) {
            try {
                Process findProc = new ProcessBuilder(
                        "security", "find-certificate", "-c", commonName, SYSTEM_KEYCHAIN)
                        .redirectErrorStream(true).start();
                if (findProc.waitFor() == 0) {
                    System.out.println("      Removing existing '" + commonName + "' from System Keychain (sudo required)...");
                    run(List.of("sudo", "security", "delete-certificate",
                            "-c", commonName, SYSTEM_KEYCHAIN), false);
                }
            } catch (Exception ignored) {}
        }

        /** Sets NODE_EXTRA_CA_CERTS via launchctl for immediate trust in Node.js / Bob IDE. */
        @Override
        public void persistNodeExtraCaCerts(Path ca) throws Exception {
            String absoluteCrtPath = ca.toAbsolutePath().normalize().toString();
            run(List.of("launchctl", "setenv", "NODE_EXTRA_CA_CERTS", absoluteCrtPath), false);
            System.out.println("      NODE_EXTRA_CA_CERTS configured in launchctl (" + absoluteCrtPath + ")");
        }

        @Override
        public boolean findCommand(String name) {
            try {
                Process p = new ProcessBuilder("which", name).redirectErrorStream(true).start();
                p.getInputStream().transferTo(OutputStream.nullOutputStream());
                return p.waitFor() == 0;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public List<String> launch(List<String> cmd) {
            return cmd;
        }

        @Override
        public List<String> nextSteps() {
            return List.of(
                "1. Fully QUIT and relaunch Bob IDE (Cmd+Q) to apply NODE_EXTRA_CA_CERTS.",
                "2. In Bob MCP settings, click 'Reset Auth' / 'Re-authenticate' next to the server.",
                "3. Start Open Liberty in another terminal: './mvnw liberty:dev'");
        }

        /**
         * Extracts the SHA-1 fingerprint from a PEM certificate using keytool -printcert.
         * Returns a string like "AB:CD:EF:..." (uppercase, colon-separated).
         */
        private static String getCertFingerprint(Path crt) throws IOException, InterruptedException {
            String keytool = Path.of(System.getProperty("java.home"), "bin", "keytool").toString();
            Process proc = new ProcessBuilder(keytool, "-printcert", "-file", crt.toString())
                    .redirectErrorStream(true).start();
            String output = new String(proc.getInputStream().readAllBytes());
            proc.waitFor();
            // keytool output contains a line like: SHA1: AB:CD:EF:...
            for (String line : output.split("\n")) {
                if (line.trim().toUpperCase().startsWith("SHA1:")) {
                    return line.trim().substring(5).trim();
                }
            }
            throw new RuntimeException("Could not extract SHA-1 fingerprint from " + crt + "\nkeytool output:\n" + output);
        }
    }

    // ── Windows ───────────────────────────────────────────────────────────────

    final class Windows implements Platform {

        /** Commands that may be .cmd/.bat shims and therefore must be started through cmd.exe. */
        private static final Set<String> SHIM_COMMANDS =
                Set.of("jbang", "podman", "podman-compose", "docker", "docker-compose");

        private static final String CA_COMMON_NAME = "Local Open Liberty MCP Root CA";

        /** Requires an elevated terminal, because Import-Certificate writes to the machine Root store. */
        @Override
        public void preflight() throws Exception {
            // "net session" succeeds only when elevated.
            Process p = new ProcessBuilder("net", "session").redirectErrorStream(true).start();
            p.getInputStream().transferTo(OutputStream.nullOutputStream());
            if (p.waitFor() != 0) {
                System.err.println("Run this from an Administrator terminal");
                System.exit(1);
            }
        }

        /**
         * Always false: re-importing a certificate that is already in the Root store is harmless,
         * so no separate read-only check is needed.
         */
        @Override
        public boolean isRootCaTrusted(Path ca) {
            return false;
        }

        /** Imports the Root CA into the machine Root store with Import-Certificate (needs Administrator). */
        @Override
        public void trustRootCa(Path ca) throws Exception {
            System.out.println("      Adding Root CA to the Windows Root store (Import-Certificate)...");
            run(powershell(importScript(ca)), true);
            System.out.println("      Root CA imported. Restart Bob/browsers after setup completes.");
        }

        /**
         * Removes our Root CA (exact subject "CN=Local Open Liberty MCP Root CA") from the machine Root store.
         * Other common names (e.g. "localhost") are a no-op. Never fails; nothing matching is a no-op.
         */
        @Override
        public void untrustRootCa(String commonName) {
            if (!CA_COMMON_NAME.equals(commonName)) return;
            try {
                Process p = new ProcessBuilder(powershell(removeScript(commonName)))
                        .redirectErrorStream(true).start();
                String out = new String(p.getInputStream().readAllBytes()).trim();
                String last = out.substring(out.lastIndexOf('\n') + 1).trim();
                if (p.waitFor() == 0 && last.matches("\\d+") && Integer.parseInt(last) > 0) {
                    System.out.println("      Removed existing '" + commonName + "' from the Windows Root store");
                }
            } catch (Exception ignored) {}
        }

        /** Sets NODE_EXTRA_CA_CERTS as a persistent user-level variable with setx (never launchctl). */
        @Override
        public void persistNodeExtraCaCerts(Path ca) throws Exception {
            String absoluteCrtPath = ca.toAbsolutePath().normalize().toString();
            run(List.of("setx", "NODE_EXTRA_CA_CERTS", absoluteCrtPath), false);
            System.out.println("      NODE_EXTRA_CA_CERTS set for the current user (" + absoluteCrtPath + ")");
            System.out.println("      It only reaches processes started from now on; fully quit and relaunch Bob.");
        }

        @Override
        public boolean findCommand(String name) {
            try {
                Process p = new ProcessBuilder("where", name).redirectErrorStream(true).start();
                p.getInputStream().transferTo(OutputStream.nullOutputStream());
                return p.waitFor() == 0;
            } catch (Exception e) {
                return false;
            }
        }

        /** Wraps only shim-prone commands in "cmd /c"; keytool, certutil and setx are real executables. */
        @Override
        public List<String> launch(List<String> cmd) {
            String name = cmd.get(0).toLowerCase().replaceFirst("\\.(exe|cmd|bat)$", "");
            if (!SHIM_COMMANDS.contains(name)) return cmd;
            List<String> wrapped = new ArrayList<>();
            wrapped.add("cmd");
            wrapped.add("/c");
            wrapped.addAll(cmd);
            return wrapped;
        }

        @Override
        public List<String> nextSteps() {
            return List.of(
                "1. Fully QUIT and relaunch Bob IDE to apply NODE_EXTRA_CA_CERTS (open a new terminal too).",
                "2. In Bob MCP settings, click 'Reset Auth' / 'Re-authenticate' next to the server.",
                "3. Start Open Liberty in another terminal: 'mvnw.cmd liberty:dev'");
        }

        // ── PowerShell command construction (package-private so it can be checked off Windows) ─────

        /** Single-quoted PowerShell string literal; embedded single quotes are doubled. */
        static String psQuote(String s) {
            return "'" + s.replace("'", "''") + "'";
        }

        static String importScript(Path ca) {
            return "$ErrorActionPreference = 'Stop'; Import-Certificate -FilePath "
                    + psQuote(ca.toAbsolutePath().normalize().toString())
                    + " -CertStoreLocation Cert:\\LocalMachine\\Root";
        }

        /** Removes certs whose Subject is exactly CN=commonName; prints the number found (0 = no-op). */
        static String removeScript(String commonName) {
            return "$ErrorActionPreference = 'Stop'; "
                    + "$c = @(Get-ChildItem Cert:\\LocalMachine\\Root | Where-Object { $_.Subject -eq "
                    + psQuote("CN=" + commonName) + " }); "
                    + "$c | Remove-Item; Write-Output $c.Count";
        }

        /** powershell.exe is a real executable, so it is launched directly (never through cmd /c). */
        static List<String> powershell(String script) {
            String systemRoot = System.getenv("SYSTEMROOT");
            Path exe = systemRoot == null ? null
                    : Path.of(systemRoot, "System32", "WindowsPowerShell", "v1.0", "powershell.exe");
            return List.of(exe != null && Files.isRegularFile(exe) ? exe.toString() : "powershell",
                    "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-Command", script);
        }
    }

    // ── Linux ─────────────────────────────────────────────────────────────────

    final class Linux implements Platform {

        /** Distro families we know how to add a trust anchor for. */
        enum Family {
            DEBIAN("/usr/local/share/ca-certificates", List.of("sudo", "update-ca-certificates"),
                    List.of("sudo", "update-ca-certificates", "--fresh")),
            RHEL("/etc/pki/ca-trust/source/anchors", List.of("sudo", "update-ca-trust"),
                    List.of("sudo", "update-ca-trust"));

            final String anchorDir;
            final List<String> refresh;
            final List<String> refreshAfterRemove;

            Family(String anchorDir, List<String> refresh, List<String> refreshAfterRemove) {
                this.anchorDir = anchorDir;
                this.refresh = refresh;
                this.refreshAfterRemove = refreshAfterRemove;
            }
        }

        private static final String ANCHOR_NAME = "local-open-liberty-mcp-root-ca.crt";
        private static final String CA_COMMON_NAME = "Local Open Liberty MCP Root CA";
        private static final String ENV_D_FILE = "60-open-liberty-mcp.conf";
        private static final String PROFILE_BEGIN = "# >>> liberty-mcp NODE_EXTRA_CA_CERTS >>>";
        private static final String PROFILE_END = "# <<< liberty-mcp NODE_EXTRA_CA_CERTS <<<";

        private Family family;

        /** Detects the distro family and confirms sudo exists, before anything is changed. */
        @Override
        public void preflight() throws Exception {
            family = detectFamily();
            if (family == null) {
                System.err.println("Unsupported Linux distribution (only Debian/Ubuntu and Fedora/RHEL families are supported).");
                System.err.println("Trust ca.crt manually, then set NODE_EXTRA_CA_CERTS to its absolute path.");
                System.exit(1);
            }
            if (!findCommand("sudo")) {
                System.err.println("'sudo' was not found on the PATH; it is needed to add the Root CA to the system trust store.");
                System.exit(1);
            }
        }

        /** Read-only check: our anchor file exists and has the same content as ca.crt. */
        @Override
        public boolean isRootCaTrusted(Path ca) throws Exception {
            Path anchor = anchorPath();
            return Files.isRegularFile(anchor)
                    && Arrays.equals(Files.readAllBytes(anchor), Files.readAllBytes(ca));
        }

        /** Copies the Root CA into the distro's anchor directory and refreshes the store (idempotent). */
        @Override
        public void trustRootCa(Path ca) throws Exception {
            System.out.println("      Adding Root CA to the system trust store (sudo required)...");
            run(List.of("sudo", "cp", ca.toAbsolutePath().normalize().toString(), anchorPath().toString()), true);
            run(family().refresh, true);
            System.out.println("      Root CA imported. Restart Bob/browsers after setup completes.");
        }

        /** Removes our anchor file and refreshes the store. Other common names (e.g. "localhost") are a no-op. */
        @Override
        public void untrustRootCa(String commonName) {
            if (!CA_COMMON_NAME.equals(commonName)) return;
            try {
                if (Files.exists(anchorPath())) {
                    System.out.println("      Removing existing '" + commonName + "' from the system trust store (sudo required)...");
                    run(List.of("sudo", "rm", "-f", anchorPath().toString()), false);
                    run(family().refreshAfterRemove, false);
                }
            } catch (Exception ignored) {}
        }

        /** Persists NODE_EXTRA_CA_CERTS for the systemd user session (GUI apps like Bob) and login shells. */
        @Override
        public void persistNodeExtraCaCerts(Path ca) throws Exception {
            String absoluteCrtPath = ca.toAbsolutePath().normalize().toString();
            Path home = Path.of(System.getProperty("user.home"));
            writeEnvironmentD(home.resolve(".config/environment.d"), absoluteCrtPath);
            updateProfile(home.resolve(".profile"), absoluteCrtPath);
            System.out.println("      NODE_EXTRA_CA_CERTS persisted in ~/.config/environment.d/" + ENV_D_FILE
                    + " and ~/.profile (" + absoluteCrtPath + ")");
            System.out.println("      It only applies to new login sessions; log out and back in before relaunching Bob.");
        }

        @Override
        public boolean findCommand(String name) {
            try {
                Process p = new ProcessBuilder("sh", "-c", "command -v \"$1\"", "sh", name)
                        .redirectErrorStream(true).start();
                p.getInputStream().transferTo(OutputStream.nullOutputStream());
                return p.waitFor() == 0;
            } catch (Exception e) {
                return false;
            }
        }

        @Override
        public List<String> launch(List<String> cmd) {
            return cmd;
        }

        @Override
        public List<String> nextSteps() {
            return List.of(
                "1. Log out and back in (or reboot) so NODE_EXTRA_CA_CERTS applies, then relaunch Bob IDE.",
                "2. In Bob MCP settings, click 'Reset Auth' / 'Re-authenticate' next to the server.",
                "3. Start Open Liberty in another terminal: './mvnw liberty:dev'",
                "Note: Firefox uses its own certificate store and will not see the system Root CA.");
        }

        // ── Helpers (the static ones are package-private so they can be checked without sudo) ─────

        private Family family() throws IOException {
            if (family == null) family = detectFamily();
            if (family == null) throw new IllegalStateException("Unsupported Linux distribution");
            return family;
        }

        private Path anchorPath() throws IOException {
            return Path.of(family().anchorDir, ANCHOR_NAME);
        }

        private static Family detectFamily() throws IOException {
            Path osRelease = Files.exists(Path.of("/etc/os-release"))
                    ? Path.of("/etc/os-release") : Path.of("/usr/lib/os-release");
            return Files.exists(osRelease) ? parseFamily(Files.readString(osRelease)) : null;
        }

        /** Maps os-release content to a supported family using ID and ID_LIKE; null if unsupported. */
        static Family parseFamily(String osRelease) {
            List<String> ids = new ArrayList<>();
            for (String line : osRelease.split("\n")) {
                line = line.trim();
                if (line.startsWith("ID=") || line.startsWith("ID_LIKE=")) {
                    String value = line.substring(line.indexOf('=') + 1).trim().replaceAll("^[\"']|[\"']$", "");
                    ids.addAll(Arrays.asList(value.toLowerCase().split("\\s+")));
                }
            }
            if (ids.stream().anyMatch(Set.of("debian", "ubuntu")::contains)) return Family.DEBIAN;
            if (ids.stream().anyMatch(Set.of("fedora", "rhel", "centos", "rocky", "almalinux")::contains)) return Family.RHEL;
            return null;
        }

        /** Writes a dedicated environment.d file (KEY=value), overwriting any previous version. */
        static void writeEnvironmentD(Path dir, String caPath) throws IOException {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(ENV_D_FILE), "NODE_EXTRA_CA_CERTS=" + caPath + "\n");
        }

        /** Inserts or replaces the marked NODE_EXTRA_CA_CERTS block in a profile file (never appends twice). */
        static void updateProfile(Path profile, String caPath) throws IOException {
            String block = PROFILE_BEGIN + "\n"
                    + "export NODE_EXTRA_CA_CERTS='" + caPath.replace("'", "'\\''") + "'\n"
                    + PROFILE_END + "\n";
            String content = Files.exists(profile) ? Files.readString(profile) : "";
            Matcher m = Pattern.compile(Pattern.quote(PROFILE_BEGIN) + ".*?" + Pattern.quote(PROFILE_END) + "\n?",
                    Pattern.DOTALL).matcher(content);
            if (m.find()) {
                content = m.replaceFirst(Matcher.quoteReplacement(block));
            } else {
                if (!content.isEmpty() && !content.endsWith("\n")) content += "\n";
                content += block;
            }
            Files.writeString(profile, content);
        }
    }
}
