# How to use this kit with Claude Code

## One-time prerequisites

- **Java 21** (or 25), **Docker Desktop / Docker Engine** running, **Git**, **Node 20+** (for the dashboard/frontend), and a **GitHub** account.
- **Claude Code** installed and logged in.
- For deployment (later phase): a Linux server with at least 4 GB RAM (one server can host PayForge and ForgeAI) and a domain name (or a free DNS name such as DuckDNS).

## Setup (5 minutes)

1. Create an empty folder and a new empty **private** GitHub repository named `payforge`.
2. Copy everything from this kit into the folder: `CLAUDE.md` at the root, `docs/BUILD_PLAN.md`, and `docs/reference/` (the two PDFs are already included).
3. `git init`, add the GitHub remote, commit these files.
4. Open a terminal in the folder and run `claude`.
5. Paste the contents of `KICKOFF_PROMPT.md`.

## Working with it

- Claude Code stops after every phase with a summary, commands to try, and 5 questions. **Answer the questions yourself before saying "continue".** That's how you'll be able to defend the project in interviews.
- Read each `docs/learning/NN-*.md` it writes; these become your personal notes for the project.
- If a session gets long, start a fresh one with: *"Read CLAUDE.md, docs/BUILD_PLAN.md and docs/PROGRESS.md, then continue from the current phase."* (CLAUDE.md is loaded automatically each session.)
- Commit often; if something goes wrong you can always return to the last green commit.
