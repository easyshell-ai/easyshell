# EasyShell Skill

This [Agent Skill](https://agentskills.io/specification) guides assistants
through platform checks, host inventory, cluster rules, monitoring, script
tasks, workflow and inspection results, durable chat recovery, and knowledge
lookup. Install the Skill files and configure EasyShell MCP separately.

## Install the Skill manually

From the project where your assistant will run, copy the **whole**
[`easyshell-skill`](https://github.com/easyshell-ai/easyshell/tree/main/easyshell-skill)
directory into your client's skills directory under the name `easyshell`.
Keep `resources/` next to `SKILL.md`, so the relative links work.

| Client | Project-relative location | Verification |
|---|---|---|
| [OpenCode V2](https://opencode.ai/docs/skills/) | `.opencode/skills/easyshell/SKILL.md` | Loaded with OpenCode CLI 2.4.3 |
| [Claude Code](https://code.claude.com/docs/en/skills#where-skills-live) | `.claude/skills/easyshell/SKILL.md` | Checked against client documentation |
| [Cursor Agents Window](https://cursor.com/docs/context/skills#skill-directories) | `.cursor/skills/easyshell/SKILL.md` | Checked against client documentation |
| [GitHub Copilot in VS Code](https://code.visualstudio.com/docs/agents/reference/agent-skills-reference#_skill-locations) | `.github/skills/easyshell/SKILL.md` | Checked against client documentation |

For example, in an OpenCode project with a separate EasyShell checkout:

```bash
mkdir -p .opencode/skills
cp -R /path/to/easyshell-checkout/easyshell-skill .opencode/skills/easyshell
```

The copy example assumes this is a fresh installation. When updating, replace
the files in the existing `easyshell` directory so the new files do not end up
in a nested directory. In OpenCode V2, mention `@easyshell` to load the Skill.
For Claude Code and Copilot in VS Code, use `/easyshell`; in Cursor's Agents
Window, type `/` and select the skill.

Use the manual copy to install the Skill. The public `mdskills`
catalog returned “Skill not found” for `easyshell` when checked; the tested CLI
also installs only a single Markdown file, while this Skill needs `resources/`.

## Connect to EasyShell

Follow the [deployment and MCP setup guide](resources/deployment-guide.md) for
first-time setup and the OpenCode V2 stdio configuration. The
[tool catalog](resources/tool-catalog.md) matches the accompanying
`@easyshell/mcp-server` **2.0.0** build and tarball for the released
EasyShell Server **2.0.7**. The public npm `latest` tag resolved to
**1.1.0** when checked. Consult `tools/list` even on MCP 2.0.0:
earlier builds can report the same version with fewer tools.

See [SKILL.md](SKILL.md) for workflows or
[troubleshooting](resources/troubleshooting.md) for setup and connection checks.
