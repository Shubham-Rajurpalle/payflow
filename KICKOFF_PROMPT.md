# Paste this into Claude Code to start

You are building **PayForge** with me, phase by phase. I'm Shubham, a Java/Spring backend engineer; this is a learning and portfolio project, so I must understand everything you build.

Before writing any code:

1. Read `CLAUDE.md` (the project rules) and `docs/BUILD_PLAN.md` (the phases and acceptance criteria). Skim `docs/reference/PayForge_Guide.pdf` and `docs/reference/PayForge_Code_Companion.pdf` for the original design and code. They're the baseline, but the "Known issues to fix" in CLAUDE.md override them.
2. Check my environment: Java version, Docker running, Maven wrapper possible, Node (for the frontend), git remote. Tell me anything missing and how to install it.
3. Look up the **current GA versions** of Spring Boot 4.x and the other key dependencies, and tell me which you'll use.
4. Give me a short plan for **Phase 0** only, then build it.

Working rules:

- Work **one phase at a time**. Within a phase, work in small steps and commit after each green `./mvnw verify`.
- At the end of each phase, **stop** and give me:
  1. what you built and how a request flows through it
  2. the exact commands to run and try it
  3. the learning note you wrote (`docs/learning/NN-*.md`)
  4. **5 questions to test my understanding**

  Then wait for me to say "continue".
- If something in the plan is wrong, outdated or unclear, say so and propose a fix instead of silently changing it.
- Ask me before: spending money, deploying, creating cloud resources, destructive commands, or changing an applied migration.
