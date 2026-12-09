package com.easyshell.server.service.facts;

import com.easyshell.server.ai.security.SensitiveDataFilter;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class HostFactsProbeTest {
    private static final String VALID = """
            EASYSHELL_HOST_FACTS|1
            OS|COMPLETE|OK|distributionId=ubuntu|versionId=24.04|distributionLike=debian|arch=x86_64
            PACKAGES|COMPLETE|OK|mysqlServerInstalled=true|mysqlClientInstalled=true|mariadbServerInstalled=false|mysqlServerResidualConfig=false
            SERVICES|COMPLETE|OK|mysqlUnitState=inactive|mariadbUnitState=absent
            CONTAINERS|UNSUPPORTED|DOCKER_UNAVAILABLE
            EASYSHELL_HOST_FACTS_END|1
            """;
    private static final String PACKAGED_MYSQL_UNIT = """
            Id=mysql.service
            LoadState=loaded
            ActiveState=active
            SubState=running
            Type=notify
            FragmentPath=/usr/lib/systemd/system/mysql.service
            DropInPaths=
            ExecStart={ path=/usr/sbin/mysqld ; argv[]=/usr/sbin/mysqld --example=probe-secret ; ignore_errors=no ; }
            MainPID=340
            """;

    @Test
    void acceptsDirectAndAgentLineJoinedOutput() {
        var sections = HostFactsProbe.parse(VALID);
        assertThat(sections).isEqualTo(HostFactsProbe.parse(VALID.stripTrailing()));
        assertThat(sections.get("OS").facts()).containsEntry("distributionId", "ubuntu")
                .containsEntry("versionId", "24.04");
        assertThat(sections.get("CONTAINERS")).isEqualTo(
                new HostFactsProbe.ProbeSection("UNSUPPORTED", "DOCKER_UNAVAILABLE", Map.of()));
        var withOnlyId = HostFactsProbe.parse(VALID.replace("|versionId=24.04|distributionLike=debian|arch=x86_64", ""))
                .get("OS");
        assertThat(withOnlyId.state()).isEqualTo("COMPLETE");
        assertThat(withOnlyId.facts()).containsOnly(Map.entry("distributionId", "ubuntu"));
    }

    @Test
    void rejectsMalformedFramesWithoutLeakingOutputInErrors() {
        for (String invalid : new String[]{
                null, "", "[AGENT] Output exceeded limit; see streamed log", "a".repeat(2049),
                VALID.replace("EASYSHELL_HOST_FACTS|1\n", ""), VALID.replace("EASYSHELL_HOST_FACTS_END|1\n", ""),
                VALID.replace("FACTS_END|1", "FACTS_END|2"), VALID.replace("FACTS|1", "FACTS|2"),
                VALID.replace("SERVICES|", "PACKAGES|"), VALID + "extra\n", VALID + "\n",
                VALID.replace("distributionId=ubuntu", "distributionId=ubuntu|distributionId=debian"),
                VALID.replace("distributionId=ubuntu", "distributionId=ubuntu|password=probe-secret"),
                VALID.replace("distributionId=ubuntu", "distributionId=ubuntu\n# arbitrary output"),
                VALID.replace("|distributionId=ubuntu", ""),
                VALID.replace("distributionId=ubuntu", "distributionId=Ubuntu!"),
                VALID.replace("distributionId=ubuntu", "distributionId=linuxmint"),
                VALID.replace("mysqlServerInstalled=true", "mysqlServerInstalled=TRUE"),
                VALID.replace("|mysqlServerInstalled=true", ""),
                VALID.replace("PACKAGES|COMPLETE|OK", "PACKAGES|PARTIAL|DPKG_QUERY_INCOMPLETE"),
                VALID.replace("SERVICES|COMPLETE|OK", "SERVICES|COMPLETE|SYSTEMD_QUERY_FAILED"),
                VALID.replace("CONTAINERS|UNSUPPORTED|DOCKER_UNAVAILABLE", "CONTAINERS|UNSUPPORTED|DOCKER_QUERY_FAILED")
        }) {
            assertThatIllegalArgumentException().isThrownBy(() -> HostFactsProbe.parse(invalid))
                    .withMessageStartingWith("Invalid classification facts v1:")
                    .withMessageNotContaining("probe-secret");
        }
    }

    @Test
    void v2DoesNotAcceptV1UnitNamesOrServiceEvidenceWithoutProductCoverage() {
        var wrongFields = VALID.replace("FACTS|1", "FACTS|2").replace("FACTS_END|1", "FACTS_END|2");
        var v2 = wrongFields.replace("mysqlUnitState=inactive|mariadbUnitState=absent", "mysqlServerRunning=true");
        assertThat(HostFactsProbe.parse("2", v2).get("SERVICES").facts())
                .containsOnly(Map.entry("mysqlServerRunning", "true"));
        assertThatIllegalArgumentException().isThrownBy(() -> HostFactsProbe.parse("2", wrongFields));
        assertThatIllegalArgumentException().isThrownBy(() -> HostFactsProbe.parse("1", v2));
        assertThatIllegalArgumentException().isThrownBy(() ->
                HostFactsProbe.parse("2", v2.replace("mysqlServerInstalled=true", "mysqlServerInstalled=false")));
    }

    @Test
    void capacityV3AllowsMissingSourcesButRejectsZeroOverflowAndLegacyFrames() {
        var v3 = VALID.replace("FACTS|1", "FACTS|3")
                .replace("mysqlUnitState=inactive|mariadbUnitState=absent", "mysqlServerRunning=true")
                .replace("EASYSHELL_HOST_FACTS_END|1", """
                        CAPACITY|COMPLETE|OK|cpuCores=8|diskBytes=1099511627776
                        EASYSHELL_HOST_FACTS_END|3""");
        assertThat(HostFactsProbe.parse("3", v3).get("CAPACITY").facts())
                .containsOnly(Map.entry("cpuCores", "8"), Map.entry("diskBytes", "1099511627776"));
        assertThat(HostFactsProbe.parse("3", v3.replace("COMPLETE|OK|cpuCores=8|diskBytes=1099511627776",
                "UNSUPPORTED|CAPACITY_UNAVAILABLE")).get("CAPACITY").facts()).isEmpty();
        for (String value : new String[]{"0", "01", "-1", "9223372036854775808"}) {
            assertThatIllegalArgumentException().isThrownBy(() ->
                    HostFactsProbe.parse("3", v3.replace("1099511627776", value)));
        }
        assertThatIllegalArgumentException().isThrownBy(() -> HostFactsProbe.parse("2", v3));
        assertThatIllegalArgumentException().isThrownBy(() -> HostFactsProbe.parse("3", VALID));
    }

    @Nested
    @EnabledOnOs(OS.LINUX)
    class ShellFixtures {
        @TempDir
        Path directory;

        @Test
        void v2ConfirmPackagedMySqlRunningWithNativeUnitAndProcess() throws Exception {
            var result = runV2(PACKAGED_MYSQL_UNIT, "/usr/sbin/mysqld");
            assertThat(result.get("SERVICES")).isEqualTo(new HostFactsProbe.ProbeSection(
                    "COMPLETE", "OK", Map.of("mysqlServerRunning", "true")));
            assertThat(result.get("CONTAINERS").facts()).containsEntry("mysqlRunning", "true");
        }

        @Test
        void v2RecognizesStoppedNativeMySqlWithTheSameVerifiedIdentity() throws Exception {
            var result = runV2(PACKAGED_MYSQL_UNIT.replace("ActiveState=active", "ActiveState=inactive")
                    .replace("SubState=running", "SubState=dead").replace("MainPID=340", "MainPID=0"), "");
            assertThat(result.get("SERVICES")).isEqualTo(new HostFactsProbe.ProbeSection(
                    "COMPLETE", "OK", Map.of("mysqlServerRunning", "false")));
        }

        @ParameterizedTest
        @ValueSource(strings = {"alias", "exited", "unknown-path", "overridden", "wrong-process", "permission", "duplicate"})
        void v2DoesNotTreatAnUnconfirmedUnitAsRunningOrStopped(String situation) throws Exception {
            String properties = switch (situation) {
                case "alias" -> PACKAGED_MYSQL_UNIT.replace("Id=mysql.service", "Id=mariadb.service")
                        .replace("/usr/sbin/mysqld", "/usr/sbin/mariadbd");
                case "exited" -> PACKAGED_MYSQL_UNIT.replace("Type=notify", "Type=oneshot")
                        .replace("SubState=running", "SubState=exited");
                case "unknown-path" -> PACKAGED_MYSQL_UNIT.replace("/usr/lib/systemd/system", "/etc/systemd/system");
                case "overridden" -> PACKAGED_MYSQL_UNIT.replace("DropInPaths=", "DropInPaths=/etc/custom.conf");
                case "duplicate" -> PACKAGED_MYSQL_UNIT + "SubState=running\n";
                default -> PACKAGED_MYSQL_UNIT;
            };
            String binary = switch (situation) {
                case "wrong-process" -> "/usr/sbin/mariadbd";
                case "permission" -> "";
                default -> "/usr/sbin/mysqld";
            };
            assertThat(runV2(properties, binary).get("SERVICES")).isEqualTo(new HostFactsProbe.ProbeSection(
                    "PARTIAL", "MYSQL_SERVICE_UNCONFIRMED", Map.of()));
        }

        private Map<String, HostFactsProbe.ProbeSection> runV2(String unitProperties, String processExecutable)
                throws Exception {
            Path bin = Files.createDirectory(directory.resolve("bin"));
            Path status = Files.createDirectory(directory.resolve("dpkg")).resolve("status");
            Files.writeString(status, "fixture");
            Path os = Files.writeString(directory.resolve("os-release"), "ID=ubuntu\nVERSION_ID=24.04\n");
            for (String name : new String[]{"awk", "cat", "env", "head", "uname"}) {
                Path executable = Files.exists(Path.of("/usr/bin", name)) ? Path.of("/usr/bin", name) : Path.of("/bin", name);
                tool(bin, name, "exec '" + executable + "' \"$@\"\n");
            }
            tool(bin, "timeout", "shift 3\nexec \"$@\"\n");
            tool(bin, "systemctl", """
                    test "$4" = --property=Id,LoadState,ActiveState,SubState,Type,FragmentPath,DropInPaths,ExecStart,MainPID || exit 1
                    test "$5" = mysql.service || exit 1
                    """ + commandOutput(unitProperties, 0));
            tool(bin, "dpkg-query", """
                    case "$2:$4" in
                        -W:*) printf 'mysql-server-8.0\\tinstalled\\tok\\n' ;;
                        -S:/usr/sbin/mysqld) printf 'mysql-server-core-8.0: /usr/sbin/mysqld\\n' ;;
                        -S:/lib/systemd/system/mysql.service) printf 'mysql-server-8.0: /lib/systemd/system/mysql.service\\n' ;;
                        *) exit 1 ;;
                    esac
                    """);
            tool(bin, "readlink", """
                    case "$*" in
                        '-e /usr/sbin/mysqld') printf '/usr/sbin/mysqld\\n' ;;
                        '-e /usr/lib/systemd/system/mysql.service'|'-e /lib/systemd/system/mysql.service')
                            printf '/usr/lib/systemd/system/mysql.service\\n' ;;
                        '/proc/340/exe') printf '%%s\\n' '%s' ;;
                        *) exit 1 ;;
                    esac
                    """.formatted(processExecutable));
            tool(bin, "docker", commandOutput("mysql:8.0\trunning\n", 0));
            String script = HostFactsProbe.SCRIPT_V2.replace("PATH=/usr/bin:/bin", "PATH='" + bin + "'")
                    .replace("/etc/os-release", os.toString()).replace("/var/lib/dpkg", status.getParent().toString());
            return parseProcess(new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true), "2");
        }

        @Test
        void ubuntuInstalledServerStillMatchesWhenServiceIsStopped() throws Exception {
            var run = run("ID=\"ubuntu\"\nID_LIKE='debian'\nVERSION_ID=\"24.04\"\n",
                    "mysql-server-8.0\tinstalled\tok\nmysql-client-8.0\tinstalled\tok\n", 0,
                    Systemd.STOPPED, "mysql:8.0\texited\n", 0);

            assertThat(run.get("OS").facts()).containsEntry("distributionLike", "debian");
            assertThat(run.get("PACKAGES").facts()).containsEntry("mysqlServerInstalled", "true")
                    .containsEntry("mysqlClientInstalled", "true");
            assertThat(run.get("SERVICES").facts()).containsEntry("mysqlUnitState", "inactive");
            assertThat(run.get("CONTAINERS").facts()).containsEntry("mysqlPresent", "true")
                    .containsEntry("mysqlCreated", "false").containsEntry("mysqlRunning", "false");
        }

        @Test
        void debianDistinguishesRemovedServerClientMariaDbAndRunningOfficialContainer() throws Exception {
            var run = run("ID=debian\nVERSION_ID=12\n", """
                    mysql-server\tinstalled\tok
                    mysql-server-core-8.0\tinstalled\tok
                    mysql-server-8.0\tconfig-files\tok
                    mysql-community-client\tinstalled\tok
                    mariadb-server\tinstalled\tok
                    """, 0, Systemd.PARTIAL, """
                    docker.io/library/mysql:8.4\trunning
                    library/mariadb:11\tcreated
                    private.invalid/team/mysql:internal\trunning
                    """, 0);
            assertThat(run.get("OS").facts()).containsEntry("distributionId", "debian");
            assertThat(run.get("PACKAGES").facts()).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "mysqlServerInstalled", "false", "mysqlClientInstalled", "true",
                    "mariadbServerInstalled", "true", "mysqlServerResidualConfig", "true"));
            assertThat(run.get("SERVICES").state()).isEqualTo("PARTIAL");
            assertThat(run.get("SERVICES").facts()).containsOnly(Map.entry("mariadbUnitState", "running"));
            assertThat(run.get("CONTAINERS").facts()).containsEntry("mysqlRunning", "true")
                    .containsEntry("mariadbCreated", "true").containsEntry("mariadbRunning", "false");
        }

        @Test
        void commandFailuresAndPermissionsNeverBecomeAuthoritativeAbsence() throws Exception {
            var run = run("ID=debian\nVERSION_ID=12\n",
                    "mysql-community-server\tinstalled\tok\n", 2, Systemd.DENIED, "mysql:8\trunning\n", 1);
            assertThat(run.get("OS").state()).isEqualTo("COMPLETE");
            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("FAILED", "DPKG_QUERY_FAILED", Map.of()));
            assertThat(run.get("SERVICES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("FAILED", "SYSTEMD_QUERY_FAILED", Map.of()));
            assertThat(run.get("CONTAINERS")).isEqualTo(
                    new HostFactsProbe.ProbeSection("FAILED", "DOCKER_QUERY_FAILED", Map.of()));
        }

        @Test
        void uncertainPackageStateAndDockerCoverageDoNotEmitBooleans() throws Exception {
            var run = run("ID=debian\nVERSION_ID=12\n",
                    "mysql-community-server\tunpacked\tok\n", 0, Systemd.STOPPED, "mysql:8\trunning\n".repeat(501), 0);
            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("PARTIAL", "DPKG_QUERY_INCOMPLETE", Map.of()));
            assertThat(run.get("CONTAINERS")).isEqualTo(
                    new HostFactsProbe.ProbeSection("PARTIAL", "DOCKER_QUERY_INCOMPLETE", Map.of()));
        }

        @Test
        void dpkgDiagnosticWithZeroExitIsNotTreatedAsCompleteCoverage() throws Exception {
            var run = run("ID=debian\nVERSION_ID=12\n",
                    "dpkg-query: warning: probe-secret\nbase-files\tinstalled\tok\n", 0,
                    Systemd.MISSING, null, 0);

            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("PARTIAL", "DPKG_QUERY_INCOMPLETE", Map.of()));
        }

        @Test
        void derivativeOsNeverExecutesReleaseContentAndPrivateImagesAreNotMapped() throws Exception {
            Path executed = directory.resolve("os-release-executed");
            String release = "ID=linuxmint\nVERSION_ID=22\nID_LIKE=\"ubuntu debian\"\n"
                    + "NAME=\"$(touch '%s')\"\n".formatted(executed);
            var run = run(release, "mysql-community-server\tinstalled\tok\n", 0, Systemd.STOPPED,
                    "private.invalid/library/mysql:8\trunning\nteam/mariadb:11\trunning\n", 0);

            assertThat(executed).doesNotExist();
            assertThat(run.get("OS").facts()).containsEntry("distributionId", "linuxmint")
                    .containsEntry("distributionLike", "ubuntu debian");
            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("UNSUPPORTED", "DISTRIBUTION_UNSUPPORTED", Map.of()));
            assertThat(run.get("CONTAINERS").facts()).containsEntry("mysqlPresent", "false")
                    .containsEntry("mariadbPresent", "false");
        }

        @Test
        void missingOptionalVersionAndMissingServiceToolsHaveIndependentCoverage() throws Exception {
            var run = run("ID=ubuntu\n", "mysql-community-server\tinstalled\tok\n", 0, Systemd.MISSING, null, 0);

            assertThat(run.get("OS").state()).isEqualTo("COMPLETE");
            assertThat(run.get("OS").facts()).containsEntry("distributionId", "ubuntu").doesNotContainKey("versionId");
            assertThat(run.get("PACKAGES").facts()).containsEntry("mysqlServerInstalled", "true");
            assertThat(run.get("SERVICES").state()).isEqualTo("UNSUPPORTED");
            assertThat(run.get("CONTAINERS").state()).isEqualTo("UNSUPPORTED");
        }

        @Test
        void invalidDistributionIdDoesNotBecomeEvidence() throws Exception {
            var run = run("ID='Ubuntu!'\nVERSION_ID=24.04\n", "mysql-server-8.0\tinstalled\tok\n", 0,
                    Systemd.MISSING, null, 0);

            assertThat(run.get("OS")).isEqualTo(
                    new HostFactsProbe.ProbeSection("FAILED", "OS_RELEASE_INVALID", Map.of()));
            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("PARTIAL", "OS_UNAVAILABLE", Map.of()));
        }

        @Test
        void oversizedReleaseIsNotUsedEvenWithValidFieldsBeforeCutoff() throws Exception {
            var run = run("ID=ubuntu\nVERSION_ID=24.04\n#" + "x".repeat(8193) + "\n",
                    "mysql-community-server\tinstalled\tok\n", 0, Systemd.MISSING, null, 0);

            assertThat(run.get("OS").state()).isEqualTo("FAILED");
            assertThat(run.get("PACKAGES")).isEqualTo(
                    new HostFactsProbe.ProbeSection("PARTIAL", "OS_UNAVAILABLE", Map.of()));
        }

        private Map<String, HostFactsProbe.ProbeSection> run(String release, String packages, int dpkgExit,
                                                            Systemd systemd, String containers, int dockerExit)
                throws Exception {
            Path bin = Files.createDirectory(directory.resolve("bin"));
            Path status = Files.createDirectory(directory.resolve("dpkg")).resolve("status");
            Files.writeString(status, "fixture");
            Path releaseFile = Files.writeString(directory.resolve("os-release"), release);
            for (String tool : new String[]{"awk", "cat", "env", "head", "uname"}) {
                Path executable = Files.exists(Path.of("/usr/bin", tool)) ? Path.of("/usr/bin", tool) : Path.of("/bin", tool);
                tool(bin, tool, "exec '" + executable + "' \"$@\"\n");
            }
            tool(bin, "timeout", "shift 3\nexec \"$@\"\n");
            tool(bin, "dpkg-query", commandOutput(packages, dpkgExit));
            if (systemd != Systemd.MISSING) {
                tool(bin, "systemctl", systemd.script);
            }
            if (containers != null) {
                tool(bin, "docker", """
                        test "$3" = --host && test "$4" = unix:///var/run/docker.sock || exit 2
                        test -z "${DOCKER_HOST+x}${DOCKER_CONTEXT+x}" || exit 2
                        printf 'password=probe-secret\\n' >&2
                        """ + commandOutput(containers, dockerExit));
            }
            // Change test-only paths in the script copy; production does not
            // accept input that can select tools, files or runtime sockets.
            String script = HostFactsProbe.SCRIPT.replace("PATH=/usr/bin:/bin", "PATH='" + bin + "'")
                    .replace("/etc/os-release", releaseFile.toString())
                    .replace("/var/lib/dpkg", status.getParent().toString());
            var processBuilder = new ProcessBuilder("/bin/sh", "-c", script).redirectErrorStream(true);
            processBuilder.environment().put("DOCKER_HOST", "fixture-remote-not-to-use");
            processBuilder.environment().put("DOCKER_CONTEXT", "fixture-context-not-to-use");
            return parseProcess(processBuilder, "1");
        }

        private Map<String, HostFactsProbe.ProbeSection> parseProcess(ProcessBuilder processBuilder, String version)
                throws Exception {
            Process process = processBuilder.start();
            if (!process.waitFor(15, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new AssertionError("Fixture shell did not terminate");
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(process.exitValue()).isZero();
            assertThat(output).hasSizeLessThan(1024).doesNotContain("probe-secret", "private.invalid");
            assertThat(new SensitiveDataFilter().filter(output)).isEqualTo(output);
            return HostFactsProbe.parse(version, output);
        }

        private void tool(Path bin, String name, String script) throws IOException {
            Path file = Files.writeString(bin.resolve(name), "#!/bin/sh\n" + script);
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"));
        }

        private String commandOutput(String stdout, int exitCode) {
            return "cat <<'OUTPUT'\n" + stdout + "OUTPUT\nexit " + exitCode + "\n";
        }
    }

    private enum Systemd {
        STOPPED("""
                case "$6" in
                    mysql.service) printf 'ActiveState=inactive\\nLoadState=loaded\\n' ;;
                    mariadb.service) printf 'LoadState=not-found\\nActiveState=inactive\\n' ;;
                    *) exit 2 ;;
                esac
                """),
        PARTIAL("""
                if [ "$6" = "mysql.service" ]; then exit 1; fi
                printf 'LoadState=loaded\\nActiveState=active\\n'
                """),
        DENIED("printf 'permission denied: token=probe-secret\\n' >&2\nexit 1\n"),
        MISSING("");

        private final String script;

        Systemd(String script) {
            this.script = script;
        }
    }
}
