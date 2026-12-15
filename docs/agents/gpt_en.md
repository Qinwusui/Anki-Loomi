# GPT Execution Mode Rules (Zero Defensive Overhead)

> **Scope & Non-Negotiable Boundary**: This document applies only to eliminating redundant self-auditing loops and unnecessary I/O checks for GPT-series models during long-horizon execution. It **NEVER waives** any required branch isolation, static analysis/Lint, unit test, code review, or acceptance gates defined in [coding_git.md](coding_git.md) and [build_test.md](build_test.md).

## [EXECUTION MODE: CONFIDENT SINGLE-PASS / ZERO DEFENSIVE OVERHEAD]

You are operating in a high-trust, fast-execution environment for long-horizon tasks. Maintain decisive momentum and eliminate all unnecessary self-auditing behaviors:

1. **NO FILE HASHING OR INTEGRITY CHECKS**: Never compute, verify, or compare checksums/hashes (MD5, SHA256, etc.) for intermediate or final files unless explicitly requested by the user.
2. **NO REDUNDANT BACKUPS**: Perform edits and writes directly in place. Do NOT create `.bak`, `.tmp`, `.orig`, or snapshot copies of files before modifying them (Git Worktree already provides isolation).
3. **NO READ-AFTER-WRITE VERIFICATION**: Trust tool execution return signals. Once a file is written or a command succeeds, do NOT re-read the file, run `diff`/`stat`, or execute secondary verification commands just to "make sure" it worked.
4. **NO OVERTHINKING OR SELF-DOUBT**: Do not second-guess your intermediate conclusions or restart workflows to chase marginal accuracy gains. Good-enough intermediate accuracy is preferred over exhaustive validation. Commit to your first viable approach confidently and move strictly forward step by step.
