package com.easyshell.server.ai.risk;

import com.easyshell.server.ai.config.AgenticConfigService;
import com.easyshell.server.ai.model.vo.CommandRisk;
import com.easyshell.server.ai.model.vo.RiskAssessment;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.regex.Pattern;

@Slf4j
@Service
public class CommandRiskEngine {

    private final AgenticConfigService configService;
    private RiskBuiltinProperties builtinProperties = new RiskBuiltinProperties();
    private volatile CachedBuiltins cachedBuiltins;

    private record RiskRules(Set<String> banned, Set<String> high, Set<String> low, Set<String> lowCompound,
                             List<String> customHigh, List<String> customLow, List<String> customLowCompound,
                             Map<String, Pattern> wordPatterns) { }
    private record RulesKey(RiskBuiltinProperties builtin, Set<String> banned,
                            List<String> customHigh, List<String> customLow, List<String> customLowCompound) { }
    private volatile RiskRules cachedRules;
    private volatile RulesKey cachedRulesKey;

    private record CachedBuiltins(RiskBuiltinProperties source, Set<String> banned, Set<String> high,
                                  Set<String> low, Set<String> lowCompound) { }

    private static final Pattern WGET_PIPE_SHELL = Pattern.compile("(?is).*wget .*\\|.*sh.*");
    private static final Pattern CURL_PIPE_SHELL = Pattern.compile("(?is).*curl .*\\|.*sh.*");
    private static final Pattern WGET_TO_SHELL = Pattern.compile("(?is).*wget\\s+\\S+\\s*\\|\\s*sh.*");
    private static final Pattern CURL_TO_SHELL = Pattern.compile("(?is).*curl\\s+\\S+\\s*\\|\\s*sh.*");

    @org.springframework.beans.factory.annotation.Autowired
    public CommandRiskEngine(AgenticConfigService configService) {
        this.configService = configService;
    }

    public CommandRiskEngine(AgenticConfigService configService, RiskBuiltinProperties builtinProperties) {
        this.configService = configService;
        this.builtinProperties = builtinProperties == null ? new RiskBuiltinProperties() : builtinProperties;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setBuiltinProperties(RiskBuiltinProperties builtinProperties) {
        if (builtinProperties != null) {
            this.builtinProperties = builtinProperties;
            this.cachedBuiltins = null;
        }
    }

    private static final Set<String> FALLBACK_LOW_COMMANDS = Set.of(
            "ls", "pwd", "tree", "find", "cat", "head", "tail", "less", "more",
            "wc", "diff", "uname", "hostname", "whoami", "id", "uptime", "date",
            "ps", "top", "htop", "free", "df", "du", "ifconfig", "ip", "netstat",
            "ss", "ping", "dig", "nslookup", "grep", "awk", "sed", "sort",
            "echo", "env", "printenv"
    );

    private static final Set<String> FALLBACK_LOW_COMPOUND_COMMANDS = Set.of(
            "docker ps", "docker images", "docker logs", "docker inspect", "docker stats",
            "systemctl status", "systemctl is-active",
            "journalctl -u",
            "kubectl get", "kubectl describe", "kubectl logs",
            "git status", "git log", "git diff",
            "apt list", "yum list", "pip list", "npm list"
    );

    private static final Set<String> FALLBACK_HIGH_COMMANDS = Set.of(
            "reboot", "shutdown", "poweroff", "halt", "mkfs", "mkfs.ext2", "mkfs.ext3",
            "mkfs.ext4", "mkfs.xfs", "mkswap", "fdisk", "parted", "dd",
            "useradd", "userdel", "usermod", "passwd", "chmod", "chown",
            "iptables", "firewall-cmd", "ufw", "modprobe",
            "systemctl start", "systemctl stop", "systemctl restart",
            "apt install", "apt remove", "yum install", "yum remove", "pip install",
            "docker rm", "docker rmi", "docker stop", "docker run", "crontab"
    );

    private static final Set<String> FALLBACK_BANNED_PATTERNS = Set.of(
            "rm -rf /", "rm -rf /*",
            ":(){ :|:& };:",
            "echo > /proc/", "> /etc/passwd", "> /etc/shadow",
            "/dev/zero",
            "nc -e", "bash -i >& /dev/tcp",
            "xmrig", "minerd",
            "chmod 4755", "chmod u+s"
    );

    private static final Set<String> RISK_MODIFIERS_CURL = Set.of("-X", "--request", "-d", "--data", "--upload-file");

    /**
     * Options that let find delete, execute, or write files. Direct commands and
     * {@link #isReadOnlySimpleCommand} must share this list. Previously the direct
     * check covered sed, curl, and wget modifiers but not find, so it could mark
     * the same find operation LOW outside a shell and HIGH inside one (MF-1).
     */
    private static final Set<String> FIND_WRITE_FLAGS =
            Set.of("-delete", "-exec", "-execdir", "-fprint", "-fprintf", "-ok", "-okdir");

    /** Match whole option tokens so --help and filenames containing "deleted" are not mistaken for -delete. */
    private static final Pattern FIND_WRITE_FLAG_PATTERN = Pattern.compile(
            "(?<![\\w-])(-delete|-exec|-execdir|-fprint|-fprintf|-ok|-okdir)(?![\\w-])");

    /**
     * Shell interpreters eligible for the read-only {@code -c} classification.
     * General-purpose runtimes such as Python, Perl, and Node execute code whose
     * side effects cannot be classified with a shell command allowlist, so they stay HIGH.
     */
    private static final Set<String> SHELL_INTERPRETERS = Set.of("bash", "sh", "zsh", "dash", "ksh");

    /**
     * Allowlist for read-only shell {@code -c} payloads. Split the payload at shell
     * separators and classify the invocation LOW only when every segment is allowlisted
     * and its arguments are read-only. Unknown commands, arguments, or parse failures
     * leave the invocation HIGH.
     */
    private static final Set<String> READONLY_INTERPRETER_COMMANDS = Set.of(
            // File and directory inspection
            "ls", "pwd", "cat", "head", "tail", "less", "more", "tree", "stat", "file",
            "find", "which", "command",
            // Read-only text processing
            "grep", "egrep", "fgrep", "sed", "awk", "gawk", "wc", "sort", "uniq", "cut", "tr", "diff",
            // System and process information
            "uname", "hostname", "uptime", "date", "id", "who", "w", "last", "nproc", "lscpu",
            "lsblk", "mount", "ps", "top", "free", "df", "du", "env", "printenv", "echo", "test", "[",
            // Network status
            "netstat", "ss", "ip", "ifconfig", "ping", "dig", "nslookup",
            // Services, containers, and scheduled tasks (allowlisted read-only subcommands)
            "systemctl", "journalctl", "docker", "kubectl", "crontab"
    );

    /** Redirection targets allowed for read-only classification; other write targets are hazardous. */
    private static final Set<String> SAFE_REDIRECT_TARGETS =
            Set.of("/dev/null", "/dev/stdout", "/dev/stderr", "/dev/tty");

    /**
     * Match a command at the start of a line or after a shell separator, so a command
     * name rule does not accidentally match a filename or argument.
     */
    private static final String CMD_POSITION = "(^|[\\n;&|(]\\s*)";

    /**
     * Any dangerous pattern rules out the read-only classification. Defer to
     * classifyCommand and retain manual review rather than allowing a potentially destructive operation.
     */
    private static final List<Pattern> DANGEROUS_PATTERNS = List.of(
            // Deletion, overwrites, and disk operations
            Pattern.compile(CMD_POSITION + "rm\\s+-\\w*[rf]", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "rm\\s+--(force|recursive)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "(shred|truncate|mkfs|mkswap|fdisk|parted|dd)\\b", Pattern.CASE_INSENSITIVE),
            // Download-and-execute and piping into a shell or interpreter
            Pattern.compile("\\|\\s*(sudo\\s+)?(ba|z|da|a)?sh\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\|\\s*(python\\d*|perl|ruby|node|php|lua|Rscript)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\|\\s*sudo\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\b(curl|wget)\\b[^\\n]{0,300}\\|\\s*(ba|z|da|a)?sh\\b", Pattern.CASE_INSENSITIVE),
            // Encoded or obfuscated payloads and command substitution
            Pattern.compile("\\bbase64\\s+(-d|--decode)", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\b(xxd|od)\\s+-[a-z]*r", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\$\\(", Pattern.CASE_INSENSITIVE),
            Pattern.compile("`"),
            Pattern.compile("\\$\\{"),
            Pattern.compile(CMD_POSITION + "(eval|exec)\\b", Pattern.CASE_INSENSITIVE),
            // Permissions and ownership
            Pattern.compile(CMD_POSITION + "chmod\\s+(-\\S+\\s+)*0*777", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "chmod\\s+-[a-z]*R", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "chmod\\s+(-\\S+\\s+)*[2-7][0-7]{3}", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "chmod\\s+(-\\S+\\s+)*[ugoa]\\+s", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "chown\\s+-[a-z]*R", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "chattr\\b", Pattern.CASE_INSENSITIVE),
            // Users and authentication
            Pattern.compile(CMD_POSITION + "(useradd|usermod|userdel|passwd|chpasswd|gpasswd|visudo)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "(ssh-keygen|ssh-copy-id)\\b", Pattern.CASE_INSENSITIVE),
            // Service and system state
            Pattern.compile(CMD_POSITION + "systemctl\\s+(stop|disable|mask|restart|reload|kill|set-property|try-restart|preset)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "service\\s+\\S+\\s+(stop|restart|reload)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "(reboot|shutdown|poweroff|halt)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "init\\s+[06]\\b", Pattern.CASE_INSENSITIVE),
            // Process termination
            Pattern.compile(CMD_POSITION + "kill\\s+-\\w*(9|KILL|SIGKILL)", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "(killall|pkill)\\b", Pattern.CASE_INSENSITIVE),
            // Networking and firewall rules
            Pattern.compile(CMD_POSITION + "(iptables|nftables|nft|firewall-cmd|ufw)\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "(nc|ncat)\\s+-[a-z]*e", Pattern.CASE_INSENSITIVE),
            Pattern.compile("/dev/tcp/", Pattern.CASE_INSENSITIVE),
            // Scheduled tasks: allow listing with -l only.
            Pattern.compile(CMD_POSITION + "crontab\\s+-[a-z]*[re]", Pattern.CASE_INSENSITIVE),
            // Container and orchestration writes
            Pattern.compile(CMD_POSITION + "docker\\s+run\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "docker\\s+(-\\S+\\s+)*-(v|volume)\\s+/:", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "kubectl\\s+(delete|apply|exec|edit|patch|drain|cordon|scale|rollout|replace|create|label|annotate|taint|set)\\b", Pattern.CASE_INSENSITIVE),
            // Privilege escalation and history clearing
            Pattern.compile(CMD_POSITION + "sudo\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "su\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile(CMD_POSITION + "history\\s+-c", Pattern.CASE_INSENSITIVE),
            // Direct writes to block devices
            Pattern.compile(">\\s*/dev/(sd|hd|vd|nvme)", Pattern.CASE_INSENSITIVE)
    );

    public RiskAssessment assessScript(String scriptContent) {
        return assessScript(scriptContent, buildRules());
    }

    /** Evaluate a read projection against one policy snapshot. Actions still assess their own scripts. */
    public Map<String, RiskLevel> assessScriptLevels(Collection<String> scripts) {
        if (scripts.isEmpty()) return Map.of();
        RiskRules rules = buildRules();
        var levels = new HashMap<String, RiskLevel>();
        for (String script : scripts) {
            levels.computeIfAbsent(script, value -> assessScript(value, rules).getOverallRisk());
        }
        return levels;
    }

    private RiskAssessment assessScript(String scriptContent, RiskRules rules) {
        if (scriptContent == null || scriptContent.isBlank()) {
            return RiskAssessment.of(RiskLevel.LOW, Collections.emptyList());
        }

        List<String> bannedMatches = findBannedPatterns(scriptContent, rules);
        if (!bannedMatches.isEmpty()) {
            return RiskAssessment.banned(bannedMatches);
        }

        List<CommandRisk> commandRisks = new ArrayList<>();
        String[] lines = scriptContent.split("\n");

        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//")) {
                continue;
            }
            if (trimmed.startsWith("#!/")) {
                continue;
            }

            // Shell parses substitutions and redirections before executing any command.
            // Check the whole line before splitting so substitutions containing `;`/`|`
            // cannot be broken into misleading individually safe segments.
            if (containsWriteRedirection(trimmed) || containsExecutableSubstitution(trimmed)) {
                // Keep command text internal to assessment; only the level is exposed by
                // outbound risk VOs. This check does not create another risk gate.
                commandRisks.add(CommandRisk.builder().command(trimmed).level(RiskLevel.HIGH)
                        .reason("包含写重定向或命令替换").build());
                continue;
            }

            // Split at unquoted separators; a pattern such as "a|b" is a single argument.
            for (String segment : splitCommandSegments(trimmed)) {
                String cmd = segment.trim();
                if (cmd.isEmpty()) continue;

                RiskLevel level;
                String reason;
                if (isReadOnlyInterpreterCommand(cmd)) {
                    // Lower the risk only when every recursively parsed segment is allowlisted and read-only.
                    level = RiskLevel.LOW;
                    reason = "解释器 -c 载荷均为只读命令";
                } else {
                    level = classifyCommand(cmd, rules);
                    reason = buildReason(cmd, level);
                }
                commandRisks.add(CommandRisk.builder()
                        .command(cmd)
                        .level(level)
                        .reason(reason)
                        .build());
            }
        }

        if (commandRisks.isEmpty()) {
            return RiskAssessment.of(RiskLevel.LOW, commandRisks);
        }

        RiskLevel maxRisk = commandRisks.stream()
                .map(CommandRisk::getLevel)
                .max(Comparator.comparingInt(RiskLevel::getLevel))
                .orElse(RiskLevel.LOW);

        return RiskAssessment.of(maxRisk, commandRisks);
    }

    public RiskLevel classifyCommand(String command) {
        return classifyCommand(command, buildRules());
    }

    private RiskLevel classifyCommand(String command, RiskRules rules) {

        if (command == null || command.isBlank()) {
            return RiskLevel.LOW;
        }
        String trimmed = command.trim();

        for (String pattern : rules.banned()) {
            if (matchesPattern(trimmed, pattern, rules)) {
                return RiskLevel.BANNED;
            }
        }

        if (WGET_PIPE_SHELL.matcher(trimmed).matches() || CURL_PIPE_SHELL.matcher(trimmed).matches()) {
            return RiskLevel.BANNED;
        }

        // Apply the same write-redirection and substitution guard to bare commands as
        // to shell -c payloads. A read-only command name does not make its arguments safe.
        if (containsWriteRedirection(trimmed) || containsExecutableSubstitution(trimmed)) {
            return RiskLevel.HIGH;
        }

        // Obfuscation / interpreter execution: the classic way to smuggle a payload past a
        // keyword blacklist. Treat as high risk instead of silently trusting it.
        if (isObfuscated(trimmed)) {
            return RiskLevel.HIGH;
        }

        BuiltInRisk builtIn = classifyBuiltIn(trimmed);
        boolean customHigh = matchesCustomHigh(trimmed, rules);
        boolean customLow = matchesCustomLow(trimmed, rules);
        boolean customCompound = matchesCustomLowCompound(trimmed, rules);

        // Built-in BANNED, write redirection, substitution and obfuscation always win.
        if (builtIn.level() == RiskLevel.BANNED) return RiskLevel.BANNED;
        // A custom HIGH may tighten any command, including one that looks LOW to built-in rules.
        if (customHigh) return RiskLevel.HIGH;
        // Custom LOW/compound may only reclassify candidates with no explicit built-in risk.
        // This prevents a user-added LOW entry from silently disabling built-in HIGH/MEDIUM rules.
        if (builtIn.explicit() && builtIn.level() != RiskLevel.LOW) return builtIn.level();
        if (customLow || customCompound) return RiskLevel.LOW;
        return builtIn.level();
        }

    private record BuiltInRisk(RiskLevel level, boolean explicit) { }

    /**
     * Computes risk from the built-in rules only. Custom rules are applied by the caller so
     * that they can tighten, but never weaken, an explicit built-in judgement.
     */
    private BuiltInRisk classifyBuiltIn(String trimmed) {
        String baseCommand = extractBaseCommand(trimmed);

        // The managed collector uses only this fixed local-socket summary, not a Docker system prefix.
        if (trimmed.equals("docker --host unix:///var/run/docker.sock system df --format '{{.Type}}:{{.Reclaimable}}'")) {
            return new BuiltInRisk(RiskLevel.LOW, true);
        }

        // MF-1: Options that let find delete, execute, or write files cannot be classified LOW.
        // Use the same option list as the interpreter path in isReadOnlySimpleCommand.
        // Read-only options such as -print, -mtime, -newer, -iname, and -type are unaffected.
        if ("find".equals(baseCommand) && FIND_WRITE_FLAG_PATTERN.matcher(trimmed).find()) {
            return new BuiltInRisk(RiskLevel.MEDIUM, true);
        }

        for (String compound : builtinLowCompoundCommands()) {
            if (trimmed.equals(compound) || trimmed.startsWith(compound + " ")
                    || trimmed.startsWith(compound + "\t")) {
                return new BuiltInRisk(RiskLevel.LOW, true);
            }
        }

        if (builtinLowCommands().contains(baseCommand)) {
            if (hasRiskModifier(trimmed, baseCommand)) {
                return new BuiltInRisk(RiskLevel.MEDIUM, true);
            }
            return new BuiltInRisk(RiskLevel.LOW, true);
        }

        if ("kill".equals(baseCommand)) {
            if (trimmed.contains("-9") || trimmed.contains("-KILL") || trimmed.contains("SIGKILL")) {
                return new BuiltInRisk(RiskLevel.HIGH, true);
            }
            return new BuiltInRisk(RiskLevel.MEDIUM, true);
        }

        if ("rm".equals(baseCommand)) {
            return new BuiltInRisk(RiskLevel.MEDIUM, true);
        }

        if (builtinHighCommands().contains(baseCommand)) {
            return new BuiltInRisk(RiskLevel.HIGH, true);
        }

        for (String highCmd : builtinHighCommands()) {
            if (trimmed.startsWith(highCmd + " ") || trimmed.equals(highCmd)) {
                return new BuiltInRisk(RiskLevel.HIGH, true);
            }
        }

        if (isNetworkEgress(baseCommand)) {
            return new BuiltInRisk(isNetworkWriteOrExecute(trimmed) ? RiskLevel.HIGH : RiskLevel.MEDIUM, true);
        }

        // Unknown command: fail closed. Anything that is not explicitly recognised as
        // read-only requires human confirmation instead of being auto-executed. This is the
        // only MEDIUM that a custom LOW rule may lower.
        return new BuiltInRisk(RiskLevel.MEDIUM, false);
    }

    private boolean matchesCustomHigh(String command, RiskRules rules) {
        String base = extractBaseCommand(command);
        for (String high : rules.customHigh()) {
            String rule = high == null ? "" : high.trim();
            if (rule.isEmpty()) continue;
            if (base.equals(rule) || command.equals(rule) || command.startsWith(rule + " ")
                    || command.startsWith(rule + "\t")) return true;
        }
        return false;
    }

    private boolean matchesCustomLow(String command, RiskRules rules) {
        String base = extractBaseCommand(command);
        for (String low : rules.customLow()) {
            String rule = low == null ? "" : low.trim();
            if (rule.isEmpty() || !base.equals(rule)) continue;
            // A read-only base command is still not LOW when a write/output modifier is present.
            return !hasRiskModifier(command, base);
        }
        return false;
    }

    /**
     * User-defined compound prefixes are intentionally narrower than built-in compounds:
     * a single-word rule only matches the exact command, and a multi-word prefix may extend
     * only with shell-inert tokens. A broad prefix must not turn arbitrary arguments into LOW.
     */
    private boolean matchesCustomLowCompound(String command, RiskRules rules) {
        for (String compound : rules.customLowCompound()) {
            String rule = compound == null ? "" : compound.trim();
            if (rule.isEmpty()) continue;
            if (command.equals(rule)) return true;
            if (!rule.contains(" ")) continue;
            if (!command.startsWith(rule + " ")) continue;
            String tail = command.substring(rule.length()).trim();
            if (tail.isEmpty()) return true;
            if (!tail.matches("[A-Za-z0-9_./:=@%+,-]+(?:\\s+[A-Za-z0-9_./:=@%+,-]+)*")) continue;
            return true;
        }
        return false;
    }

    private boolean isNetworkEgress(String baseCommand) {
        return "curl".equals(baseCommand) || "wget".equals(baseCommand)
                || "nc".equals(baseCommand) || "ncat".equals(baseCommand)
                || "telnet".equals(baseCommand) || "ssh".equals(baseCommand)
                || "scp".equals(baseCommand) || "ftp".equals(baseCommand);
    }

    private boolean isNetworkWriteOrExecute(String command) {
        String lower = command.toLowerCase();
        return lower.contains(" -d") || lower.contains("--data")
                || lower.contains("--upload-file") || lower.contains(" -t ")
                || lower.contains(" -f ") || lower.contains("--form")
                || lower.contains("| sh") || lower.contains("| bash")
                || lower.contains("|sh") || lower.contains("|bash")
                || lower.contains(" -o ") || lower.contains("--output-document");
    }

    /**
     * Detects interpreter execution and encoded payloads, which are the standard way to hide a
     * command from keyword matching ("python3 -c ...", "base64 -d ... | sh", "$IFS", escapes).
     */
    private boolean isObfuscated(String command) {
        String lower = command.toLowerCase();
        for (String marker : List.of(
                "python -c", "python3 -c", "python2 -c",
                "perl -e", "ruby -e", "node -e", "node --eval",
                "php -r", "lua -e", "Rscript -e")) {
            if (lower.contains(marker)) {
                return true;
            }
        }
        if (lower.matches(".*\\b(eval|exec|source)\\s+.*") && lower.contains("$")) {
            return true;
        }
        if (lower.contains("base64 -d") || lower.contains("base64 --decode")
                || lower.contains("base64 --dec") || lower.contains("openssl base64 -d")) {
            return true;
        }
        if (command.contains("$IFS") || command.contains("${IFS}")) {
            return true;
        }
        if (lower.contains("xxd -r") || lower.contains("xxd -p -r")) {
            return true;
        }
        // printf/echo with hex or octal escapes used to rebuild a command string
        if ((lower.startsWith("printf") || lower.startsWith("echo -e") || lower.startsWith("echo -ne"))
                && (command.contains("\\x") || command.contains("\\0"))) {
            return true;
        }
        if (lower.matches(".*\\b(bash|sh|zsh|dash)\\s+-c\\b.*")) {
            return true;
        }
        return false;
    }

    /**
     * Check whether a shell invoked with {@code -c} runs only read-only commands.
     * The shell must be allowlisted, the command must match no dangerous patterns,
     * and redirections can only go to approved targets. Each segment must be read-only,
     * including segments in nested shell invocations.
     */
    private boolean isReadOnlyInterpreterCommand(String command) {
        if (command == null || command.isBlank()) {
            return false;
        }
        if (containsDangerousPattern(command) || containsWriteRedirection(command)) {
            return false;
        }
        List<String> tokens = tokenizeCommand(command);
        if (tokens.size() < 3) {
            // Require an interpreter, the -c flag, and a payload.
            return false;
        }
        if (!SHELL_INTERPRETERS.contains(baseName(tokens.get(0)))) {
            return false;
        }
        int flagIndex = -1;
        for (int i = 1; i < tokens.size(); i++) {
            if ("-c".equals(tokens.get(i))) {
                flagIndex = i;
                break;
            }
            if (tokens.get(i).startsWith("-")) {
                // Allow leading flags such as -e and -l.
                continue;
            }
            // A positional argument before -c is not eligible for the read-only classification.
            return false;
        }
        if (flagIndex < 0 || flagIndex == tokens.size() - 1) {
            return false;
        }
        String payload = String.join(" ", tokens.subList(flagIndex + 1, tokens.size())).trim();
        if (payload.isEmpty()) {
            return false;
        }
        for (String segment : splitCommandSegments(payload)) {
            String inner = segment.trim();
            if (inner.isEmpty()) continue;
            // A dangerous pattern within the payload also disqualifies the invocation.
            if (containsDangerousPattern(inner)) {
                return false;
            }
            // A nested shell invocation must pass the same read-only check.
            if (isReadOnlyInterpreterCommand(inner)) continue;
            if (!isReadOnlySimpleCommand(inner)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Require an allowlisted simple command and reject write or destructive options.
     */
    private boolean isReadOnlySimpleCommand(String segment) {
        // A write redirection disqualifies this segment from read-only classification.
        if (containsWriteRedirection(segment)) {
            return false;
        }
        List<String> tokens = tokenizeCommand(segment);
        if (tokens.isEmpty()) {
            return false;
        }
        String base = baseName(tokens.get(0));
        if (!READONLY_INTERPRETER_COMMANDS.contains(base)) {
            return false;
        }
        List<String> args = tokens.subList(1, tokens.size());
        return switch (base) {
            case "find" -> !containsAnyToken(args, FIND_WRITE_FLAGS.toArray(String[]::new));
            case "sed" -> containsToken(args, "-n") && !containsInPlaceFlag(args);
            case "awk", "gawk" -> isReadOnlyAwkProgram(segment);
            case "sort" -> !containsAnyToken(args, "-o", "--output", "--compress-program")
                    && !args.stream().anyMatch(a -> a.startsWith("--output="));
            case "top" -> containsToken(args, "-b");
            case "mount" -> args.isEmpty();
            // hostname with an argument can change the system hostname, much like date -s can change the clock.
            case "hostname" -> args.isEmpty();
            case "crontab" -> isReadOnlyCrontab(args);
            case "systemctl" -> isReadOnlySubcommand(args, "status", "is-active", "is-enabled");
            case "docker" -> isReadOnlySubcommand(args,
                    "ps", "images", "stats", "logs", "inspect", "version", "info", "top");
            case "kubectl" -> isReadOnlySubcommand(args,
                    "get", "describe", "logs", "top", "version", "cluster-info", "explain",
                    "api-resources", "api-versions");
            case "journalctl" -> args.stream().noneMatch(a ->
                    a.startsWith("--vacuum") || "--rotate".equals(a) || "--flush".equals(a));
            case "date" -> !hasShortFlagLetter(args, 's') && !containsToken(args, "--set");
            case "ping" -> !hasShortFlagLetter(args, 'f');
            case "ip" -> !containsAnyToken(args, "set", "add", "del", "change", "replace", "flush");
            case "ifconfig" -> !containsAnyToken(args, "up", "down");
            case "env" -> args.isEmpty() || args.stream().allMatch(a -> a.startsWith("-"));
            case "command" -> !args.isEmpty() && ("-v".equals(args.get(0)) || "-V".equals(args.get(0)));
            default -> true;
        };
    }

    /** Reject awk programs that use system(), getline, or output to a file or pipe. */
    private boolean isReadOnlyAwkProgram(String segment) {
        String lower = segment.toLowerCase();
        return !lower.contains("system(") && !lower.contains("getline")
                && !lower.contains("|") && !lower.contains(">");
    }

    /** Allow crontab listing only, optionally for a specific user. */
    private boolean isReadOnlyCrontab(List<String> args) {
        if (args.isEmpty() || (!"-l".equals(args.get(0)) && !"--list".equals(args.get(0)))) {
            return false;
        }
        for (int i = 1; i < args.size(); i++) {
            if ("-u".equals(args.get(i)) || "--user".equals(args.get(i))) {
                i++;
            } else {
                return false;
            }
        }
        return true;
    }

    /** Skip leading options, then match the subcommand against the systemctl, Docker, or kubectl read-only allowlist. */
    private boolean isReadOnlySubcommand(List<String> args, String... allowed) {
        String subcommand = null;
        for (String arg : args) {
            if (!arg.startsWith("-")) {
                subcommand = arg;
                break;
            }
        }
        return subcommand != null && List.of(allowed).contains(subcommand);
    }

    private boolean containsToken(List<String> args, String token) {
        return args.contains(token);
    }

    private boolean containsAnyToken(List<String> args, String... tokens) {
        List<String> all = List.of(tokens);
        return args.stream().anyMatch(all::contains);
    }

    /** Check for the given letter in a short option, including grouped options. */
    private boolean hasShortFlagLetter(List<String> args, char letter) {
        return args.stream()
                .anyMatch(a -> a.startsWith("-") && !a.startsWith("--") && a.indexOf(letter) > 0);
    }

    /** Check for in-place sed options, with or without a backup suffix. */
    private boolean containsInPlaceFlag(List<String> args) {
        return args.stream().anyMatch(a ->
                "-i".equals(a) || a.matches("-i\\..*") || "--in-place".equals(a)
                        || a.startsWith("--in-place="));
    }

    private String baseName(String token) {
        String base = token;
        if (base.contains("/")) {
            base = base.substring(base.lastIndexOf('/') + 1);
        }
        return base;
    }

    /**
     * Split at unquoted shell separators, including newlines. Do not split inside
     * single or double quotes, or at characters escaped with a backslash outside quotes.
     */
    private List<String> splitCommandSegments(String command) {
        List<String> segments = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                current.append(c);
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                current.append(c);
                if (c == '"') {
                    inDouble = false;
                } else if (c == '\\' && i + 1 < command.length()) {
                    current.append(command.charAt(++i));
                }
                continue;
            }
            if (c == '\\' && i + 1 < command.length()) {
                // Treat escaped characters as literal text, even outside quotes.
                current.append(c).append(command.charAt(++i));
                continue;
            }
            if (c == '\'' || c == '"') {
                if (c == '\'') {
                    inSingle = true;
                } else {
                    inDouble = true;
                }
                current.append(c);
                continue;
            }
            if (c == '|' || c == ';' || c == '\n') {
                if (c == '|' && i + 1 < command.length() && command.charAt(i + 1) == '|') {
                    // Treat both characters of || as one separator.
                    segments.add(current.toString());
                    current.setLength(0);
                    i++;
                    continue;
                }
                segments.add(current.toString());
                current.setLength(0);
                continue;
            }
            if (c == '&' && i + 1 < command.length() && command.charAt(i + 1) == '&') {
                segments.add(current.toString());
                current.setLength(0);
                i++;
                continue;
            }
            current.append(c);
        }
        segments.add(current.toString());
        return segments;
    }

    /** Remove the enclosing quotes while preserving the spaces and separators they contain. */
    private List<String> tokenizeCommand(String command) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                } else {
                    current.append(c);
                }
                continue;
            }
            if (inDouble) {
                if (c == '"') {
                    inDouble = false;
                } else if (c == '\\' && i + 1 < command.length() && "\"\\$`".indexOf(command.charAt(i + 1)) >= 0) {
                    current.append(command.charAt(++i));
                } else {
                    current.append(c);
                }
                continue;
            }
            if (c == '\'') {
                inSingle = true;
            } else if (c == '"') {
                inDouble = true;
            } else if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    tokens.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /** A matching dangerous pattern rules out read-only classification. */
    private boolean containsDangerousPattern(String command) {
        for (Pattern pattern : DANGEROUS_PATTERNS) {
            if (pattern.matcher(command).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Detect write redirections outside quotes. File descriptor duplication and
     * redirection to approved special targets do not count as writes to files.
     */
    private boolean containsWriteRedirection(String command) {
        boolean inSingle = false;
        boolean inDouble = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (inSingle) {
                if (c == '\'') {
                    inSingle = false;
                }
                continue;
            }
            if (inDouble) {
                if (c == '\\' && i + 1 < command.length()) {
                    i++;
                } else if (c == '"') {
                    inDouble = false;
                }
                continue;
            }
            if (c == '\\' && i + 1 < command.length()) {
                i++;
                continue;
            }
            if (c == '\'') {
                inSingle = true;
                continue;
            }
            if (c == '"') {
                inDouble = true;
                continue;
            }
            if (c != '>') {
                continue;
            }
            if (i + 1 < command.length() && command.charAt(i + 1) == '&') {
                // Only numeric descriptor duplication or close is safe. Bash also
                // accepts >&filename, which opens and truncates a file.
                int j = i + 2;
                while (j < command.length() && Character.isWhitespace(command.charAt(j))) j++;
                int start = j;
                while (j < command.length() && Character.isDigit(command.charAt(j))) j++;
                if (j == start && j < command.length() && command.charAt(j) == '-') j++;
                if (j == start || (j < command.length() && !Character.isWhitespace(command.charAt(j))
                        && ";|&".indexOf(command.charAt(j)) < 0)) return true;
                i = j - 1;
                continue;
            }
            if (i + 1 < command.length() && command.charAt(i + 1) == '>') {
                i++;
            }
            int j = i + 1;
            while (j < command.length() && Character.isWhitespace(command.charAt(j))) {
                j++;
            }
            StringBuilder target = new StringBuilder();
            while (j < command.length() && !Character.isWhitespace(command.charAt(j))) {
                target.append(command.charAt(j++));
            }
            if (!SAFE_REDIRECT_TARGETS.contains(target.toString())) {
                return true;
            }
            i = j - 1;
        }
        return false;
    }

    /** Shell substitutions execute inside double quotes but are literal inside single quotes. */
    private boolean containsExecutableSubstitution(String command) {
        boolean single = false;
        boolean doubleQuoted = false;
        boolean escaped = false;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (escaped) { escaped = false; continue; }
            if (c == '\\' && !single) { escaped = true; continue; }
            if (c == '\'' && !doubleQuoted) { single = !single; continue; }
            if (c == '"' && !single) { doubleQuoted = !doubleQuoted; continue; }
            if (!single && (c == '`' || (c == '$' && i + 1 < command.length()
                    && command.charAt(i + 1) == '('))) return true;
        }
        return false;
    }

    private List<String> findBannedPatterns(String scriptContent, RiskRules rules) {
        List<String> matches = new ArrayList<>();
        String lower = scriptContent.toLowerCase();

        for (String pattern : rules.banned()) {
            if (matchesPatternInScript(lower, pattern.toLowerCase(), rules)) {
                matches.add(pattern);
            }
        }

        if (WGET_TO_SHELL.matcher(scriptContent).matches()) {
            matches.add("wget ... | sh");
        }
        if (CURL_TO_SHELL.matcher(scriptContent).matches()) {
            matches.add("curl ... | sh");
        }

        return matches;
    }

    private String extractBaseCommand(String command) {
        String cleaned = command.replaceAll("^(sudo\\s+)", "");
        String[] parts = cleaned.split("\\s+");
        if (parts.length == 0) return command;
        String base = parts[0];
        if (base.contains("/")) {
            base = base.substring(base.lastIndexOf('/') + 1);
        }
        return base;
    }

    private boolean hasRiskModifier(String command, String baseCommand) {
        if ("curl".equals(baseCommand) && containsAny(command, RISK_MODIFIERS_CURL)) {
            return true;
        }
        if ("wget".equals(baseCommand) && (command.contains("-O") || command.contains("--output-document"))) {
            return true;
        }
        // Apply the same read-only argument checks as isReadOnlySimpleCommand to direct commands.
        // Inspection commands can still alter files or system state with certain arguments.
        // The old direct check covered only sed, curl, and wget, so equivalent shell invocations
        // could receive different risk levels. MF-1 tracks find writes, and testing found the
        // print > file、sort -o、date -s、ping -f、ip set、ifconfig up、
        // same discrepancy in the other command-specific checks below.
        List<String> tokens = tokenizeCommand(command);
        List<String> args = tokens.size() > 1 ? tokens.subList(1, tokens.size()) : List.of();
        return switch (baseCommand) {
            case "sed" -> containsInPlaceFlag(args);
            // Use the same awk program check as the interpreter path.
            case "awk", "gawk" -> !isReadOnlyAwkProgram(command);
            case "sort" -> containsAnyToken(args, "-o", "--output", "--compress-program")
                    || args.stream().anyMatch(a -> a.startsWith("--output="));
            case "date" -> hasShortFlagLetter(args, 's') || containsToken(args, "--set");
            case "ping" -> hasShortFlagLetter(args, 'f');
            case "ip" -> containsAnyToken(args, "set", "add", "del", "change", "replace", "flush");
            case "ifconfig" -> containsAnyToken(args, "up", "down");
            case "env" -> args.stream().anyMatch(a -> !a.startsWith("-"));
            case "hostname" -> !args.isEmpty();
            default -> false;
        };
    }

    private boolean containsAny(String text, Set<String> tokens) {
        String[] parts = text.split("\\s+");
        for (String part : parts) {
            if (tokens.contains(part)) return true;
        }
        return false;
    }

    /**
     * Check if a single command line matches a banned pattern using word-boundary matching.
     * For short patterns (single word like "rm", "dd"), uses word-boundary regex to avoid
     * false positives (e.g., "rm" matching "format", "inform").
     * For multi-word patterns (like "rm -rf /", "nc -e"), uses substring matching since
     * they are specific enough to not cause false positives.
     */
    private boolean matchesPattern(String command, String pattern, RiskRules rules) {
        String lowerCmd = command.toLowerCase();
        String lowerPattern = pattern.toLowerCase();
        if (!pattern.contains(" ")) {
            // Single-word pattern: use word-boundary matching
            Pattern compiled = rules.wordPatterns().get(lowerPattern);
            if (compiled == null) {
                compiled = Pattern.compile("(?i)\\b" + Pattern.quote(lowerPattern) + "\\b");
            }
            return compiled.matcher(lowerCmd).find();
        }
        // Multi-word pattern: substring matching is safe (specific enough)
        return lowerCmd.contains(lowerPattern);
    }

    /**
     * Check if a full script (multi-line) contains a banned pattern.
     * Same word-boundary logic as matchesPattern but applied to the full script content.
     */
    private boolean matchesPatternInScript(String scriptLower, String patternLower, RiskRules rules) {
        if (!patternLower.contains(" ")) {
            // Single-word pattern: use word-boundary matching
            Pattern compiled = rules.wordPatterns().get(patternLower);
            if (compiled == null) {
                compiled = Pattern.compile("\\b" + Pattern.quote(patternLower) + "\\b");
            }
            return compiled.matcher(scriptLower).find();
        }
        // Multi-word pattern: substring matching
        return scriptLower.contains(patternLower);
    }

    private String buildReason(String command, RiskLevel level) {
        String base = extractBaseCommand(command);
        return switch (level) {
            case LOW -> "只读/信息采集命令";
            case MEDIUM -> "修改类命令，需人工确认: " + base;
            case HIGH -> "高危系统命令: " + base;
            case BANNED -> "封禁命令";
        };
    }

    private CachedBuiltins builtins() {
        CachedBuiltins cached = cachedBuiltins;
        if (cached != null && cached.source() == builtinProperties) return cached;
        CachedBuiltins built = new CachedBuiltins(builtinProperties,
                builtinConfigured(builtinProperties.getBannedCommands()) ? Set.copyOf(clean(builtinProperties.getBannedCommands())) : FALLBACK_BANNED_PATTERNS,
                builtinConfigured(builtinProperties.getHighCommands()) ? Set.copyOf(clean(builtinProperties.getHighCommands())) : FALLBACK_HIGH_COMMANDS,
                builtinConfigured(builtinProperties.getLowCommands()) ? Set.copyOf(clean(builtinProperties.getLowCommands())) : FALLBACK_LOW_COMMANDS,
                builtinConfigured(builtinProperties.getLowCompoundCommands()) ? Set.copyOf(clean(builtinProperties.getLowCompoundCommands())) : FALLBACK_LOW_COMPOUND_COMMANDS);
        cachedBuiltins = built;
        return built;
    }

    private Set<String> builtinBannedPatterns() { return builtins().banned(); }

    private Set<String> builtinHighCommands() { return builtins().high(); }

    private Set<String> builtinLowCommands() { return builtins().low(); }

    private Set<String> builtinLowCompoundCommands() { return builtins().lowCompound(); }

    private boolean builtinConfigured(List<String> values) {
        return values != null && values.stream().anyMatch(value -> value != null && !value.isBlank());
    }

    private List<String> clean(List<String> values) {
        return values == null ? List.of() : values.stream().filter(value -> value != null && !value.isBlank()).map(String::trim).toList();
    }

    public boolean builtinFromDeployment() { return builtinProperties.configured(); }

    private RiskRules buildRules() {
        RiskBuiltinProperties builtin = builtinProperties;
        Set<String> bannedConfig = configService.getStringSet("ai.risk.banned-commands", Collections.emptySet());
        List<String> customHigh = List.copyOf(configService.getStringList("ai.risk.high-commands", Collections.emptyList()));
        List<String> customLow = List.copyOf(configService.getStringList("ai.risk.low-commands", Collections.emptyList()));
        List<String> customLowCompound = List.copyOf(configService.getStringList("ai.risk.low-compound-commands", Collections.emptyList()));
        RulesKey key = new RulesKey(builtin, bannedConfig, customHigh, customLow, customLowCompound);
        RiskRules cached = cachedRules;
        if (cached != null && key.equals(cachedRulesKey)) return cached;
        Set<String> banned = new LinkedHashSet<>(builtinBannedPatterns());
        banned.addAll(bannedConfig);
        Set<String> high = new LinkedHashSet<>(builtinHighCommands());
        high.addAll(customHigh);
        Set<String> low = new LinkedHashSet<>(builtinLowCommands());
        low.addAll(customLow);
        Set<String> lowCompound = new LinkedHashSet<>(builtinLowCompoundCommands());
        lowCompound.addAll(customLowCompound);
        Map<String, Pattern> wordPatterns = new HashMap<>();
        for (String pattern : banned) {
            if (pattern != null && !pattern.contains(" ")) {
                String lower = pattern.toLowerCase(java.util.Locale.ROOT);
                wordPatterns.put(lower, Pattern.compile("(?i)\\b" + Pattern.quote(lower) + "\\b"));
            }
        }
        RiskRules built = new RiskRules(Set.copyOf(banned), Set.copyOf(high), Set.copyOf(low),
                Set.copyOf(lowCompound), customHigh, customLow, customLowCompound, Map.copyOf(wordPatterns));
        cachedRules = built;
        cachedRulesKey = key;
        return built;
    }

    private Set<String> getAllBannedPatterns() { return buildRules().banned(); }

    private Set<String> getAllLowCommands() { return buildRules().low(); }

    private Set<String> getAllLowCompoundCommands() { return buildRules().lowCompound(); }

    private Set<String> getAllHighCommands() { return buildRules().high(); }

    public Set<String> getEffectiveBannedPatterns() {
        return getAllBannedPatterns();
    }

    public Set<String> getEffectiveLowCommands() {
        return getAllLowCommands();
    }

    public Set<String> getEffectiveLowCompoundCommands() {
        return getAllLowCompoundCommands();
    }

    public Set<String> getEffectiveHighCommands() {
        return getAllHighCommands();
    }

    public Set<String> getDefaultBannedPatterns() {
        return builtinBannedPatterns();
    }

    public Set<String> getDefaultHighCommands() {
        return builtinHighCommands();
    }

    public Set<String> getDefaultLowCommands() {
        return builtinLowCommands();
    }

    public Set<String> getDefaultLowCompoundCommands() {
        return builtinLowCompoundCommands();
    }

    public List<String> getCustomBannedPatterns() {
        return configService.getStringList("ai.risk.banned-commands", Collections.emptyList());
    }

    public List<String> getCustomHighCommands() {
        return configService.getStringList("ai.risk.high-commands", Collections.emptyList());
    }

    public List<String> getCustomLowCommands() {
        return configService.getStringList("ai.risk.low-commands", Collections.emptyList());
    }

    public List<String> getCustomLowCompoundCommands() {
        return configService.getStringList("ai.risk.low-compound-commands", Collections.emptyList());
    }
}
